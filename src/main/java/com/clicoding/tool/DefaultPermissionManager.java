package com.clicoding.tool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 默认的权限管理器：按模式决定放行、拒绝还是询问。
 *
 * <p><b>决策链的顺序不是随意的</b>：
 * <pre>
 *   ① 是只读操作、且不越界？  → 放行（不问模式，永远放行）
 *   ② AUTO 模式？             → 放行
 *   ③ READ_ONLY 模式？        → 拒绝
 *   ④ 本次会话已授权、且不越界？ → 放行
 *   ⑤ 否则                    → 询问用户
 * </pre>
 *
 * <h3>为什么需要"路径"这个维度</h3>
 *
 * <p>最初这个类只按"<b>工具</b>"粒度把关：只读工具一律放行。这留下了一个真实的绕过通道：
 * <pre>
 *   read_file("../secret.txt")   → 只读工具，直接放行，零询问  ❌
 *   bash("type ../secret.txt")   → 弹审批                    ✅
 * </pre>
 * 同一件事，换个工具名就绕过了审批。而能读到的文件包括
 * {@code ~/.clicoding/config.json}（里面就是 API Key）、{@code ~/.ssh/id_rsa}。
 *
 * <p>所以判断需要两个维度：<b>不只是"什么工具"，还有"动哪里"</b>。
 * 工具通过 {@link Tool#targetPaths} 如实上报自己要碰的路径，
 * 这里统一裁定。
 *
 * <h3>为什么"越界"不受会话授权豁免</h3>
 *
 * <p>第 ④ 条特意加了 {@code !outOfBounds} 的条件 —— 也就是说，
 * 即使你对某个工具选了"本次会话总是允许"，只要它这次要碰工作目录外的路径，
 * <b>仍然会问你</b>。
 *
 * <p>因为会话授权的语义是"我信任这个工具<b>在我的项目里</b>干活"，
 * 不包括"我信任它去读我的 SSH 私钥"。<b>这两件事的风险性质不同，
 * 不该用一次点击一起授权掉。</b>
 */
public final class DefaultPermissionManager implements PermissionManager {

    /**
     * 权限模式。
     *
     * <p><b>【为什么不是 final —— 运行期可切换】</b>
     * 用户通过 {@code /permissions <mode>} 在会话中切换模式，
     * 不必重启。volatile 保证 REPL 线程的写入对工具执行的虚拟线程立即可见
     * —— 和 {@link #prompter} 同一套理由。
     */
    private volatile PermissionMode mode;

    /**
     * 工作目录边界。
     *
     * <p><b>必填，不是可选的</b> —— 没有它就无法判断路径是否越界。
     * 如果做成"可以不传"，忘了传的时候就会退化成"所有路径都算安全"，
     * 又是一个静默失效。必填让这个错误在编译期就暴露。
     */
    private final Workspace workspace;

    /**
     * 询问器。
     *
     * <p><b>【为什么这里不是 final —— 晚绑定】</b>
     *
     * <p>因为存在一个循环：{@code Repl} 需要 {@code ToolRegistry}（用来显示 {@code /tools}），
     * 而 {@code ToolRegistry} 需要权限管理器，权限管理器又需要 {@code Repl}
     * 来提供交互式询问。<b>三者首尾相接。</b>
     *
     * <p>打破方式有两种：把 {@code Repl} 的终端资源拆出去做全量依赖注入
     * （构造器会有 7 个参数），或者这里留一个可后设的引用。
     * 选后者是因为它只影响一个字段，而且<b>失败方向是安全的</b> ——
     * 如果忘记设置，{@link #ask} 里会走到"没有询问器"的分支并<b>拒绝</b>操作，
     * 而不是静默放行。
     */
    private volatile PermissionPrompter prompter;

    /**
     * 本次会话内已被用户"总是允许"的工具名。
     *
     * <p>用并发集合而不是普通 {@code HashSet}：Day 13 会引入并行工具执行，
     * 那时多个线程可能同时读写它。
     *
     * <p>只存在内存里 —— 程序一退出就恢复默认。
     * <b>会话级授权是刻意的边界</b>：让用户可以在"我看明白它在干什么了"之后
     * 松手，同时保证这个松手不会变成永久的、被遗忘的配置。
     */
    private final Set<String> sessionAllowed = ConcurrentHashMap.newKeySet();

    /**
     * "询问用户"这把锁 —— <b>保证同一个时刻只有一个确认框</b>（第六轮审查 R6-P1-1）。
     *
     * <p><b>为什么必须串行？</b> 因为 Day 13 之后，一批只读调用会<b>并发</b>执行
     * （见 {@code ToolRunner}），而权限检查就发生在那些执行线程上。
     * 于是一批里若有多个调用需要审批，就会在多个线程上<b>同时</b>弹确认框：
     *
     * <pre>
     *   模型请求读 4 个项目外的文件
     *     → 4 个虚拟线程同时进入 ask()
     *     → 4 个 prompt 同时调用 Repl.prompt()
     *     → 4 个线程同时调 lineReader.readLine()   ❌
     * </pre>
     *
     * <p>而 JLine 的 {@code LineReader} <b>不是线程安全的</b>，
     * {@code Output} 也不是（它记着 {@code atLineStart} 状态）。后果是
     * 输入被另一个提示吃掉、输出交错成一团 —— 用户看到 4 个确认框糊在一起，
     * 分不清哪个对应哪次操作。<b>而"看清楚自己在批准什么"正是审批存在的意义。</b>
     *
     * <h3>为什么锁加在这里，而不是在 Repl 的 prompt() 里</h3>
     *
     * <p>因为<b>"用户同一时刻只能被问一个问题"是权限系统的语义约束，
     * 不是界面实现细节</b>。锁在 {@code Repl} 里的话，正确性就押在
     * "每个询问器的实现者都记得同步"上 —— 而将来加一个 GUI 询问器、
     * 一个测试用的假询问器，都得重新记得一次。
     *
     * <p>这和 Day 9 把权限检查挂在 {@code ToolRegistry}（所有执行的必经之路）
     * 而不是界面上，是同一条原则：<b>让正确性成为结构性的，而不是靠自觉。</b>
     *
     * <h3>用私有锁对象而不是 synchronized 方法</h3>
     *
     * <p>{@code synchronized} 方法锁的是 {@code this}，而 {@code this} 是公开的 ——
     * 外部任何一段 {@code synchronized (manager)} 都会和它产生意料之外的互斥。
     * 私有锁对象把互斥的范围收在类内部。
     */
    private final Object askLock = new Object();

    public DefaultPermissionManager(PermissionMode mode, Workspace workspace) {
        this(mode, workspace, null);
    }

    public DefaultPermissionManager(PermissionMode mode, Workspace workspace,
                                    PermissionPrompter prompter) {
        this.mode = mode == null ? PermissionMode.ASK : mode;
        this.workspace = workspace;
        this.prompter = prompter;
    }

    /**
     * 稍后注入询问器（见 {@link #prompter} 的说明）。
     *
     * <p>用 {@code volatile} 是因为它可能在主线程设置、在工具执行线程读取
     * （Day 13 引入并行工具后会真实发生）。
     */
    public void setPrompter(PermissionPrompter prompter) {
        this.prompter = prompter;
    }

    /**
     * 运行期切换权限模式（{@code /permissions <mode>} 的落点）。
     *
     * <p><b>为什么切换时要清空会话授权？</b> 因为授权的语境随模式变：
     * "我信任这个工具在我的项目里干活"是<b>在某个模式下</b>做出的判断。
     * {@code AUTO → ASK} 之后，旧授权会让用户以为"程序还会问我"——
     * 事实上它记得你上次说的"总是允许"。<b>被遗忘的授权比没有授权更危险。</b>
     *
     * <p><b>为什么先清再发？</b> {@code sessionAllowed.clear()} 在前、
     * {@code this.mode = newMode} 在后：中间窗口只会导致多问几次（安全侧）。
     * 反过来（先发后清）会有短暂时刻"新模式 + 旧授权"同时生效 ——
     * ASK 模式下旧授权绕过询问，正是我们要防的。
     *
     * <p><b>同值不操作</b>：没有"模式变了"就没有"授权语境变了"，
     * 不该顺手把用户的授权清掉。
     */
    public void setMode(PermissionMode newMode) {
        if (newMode == null) {
            // setter 不做静默兜底 —— null 是调用方的 bug，该在编译/测试期暴露
            throw new IllegalArgumentException("权限模式不能为 null");
        }
        if (newMode == this.mode) {
            return;
        }
        sessionAllowed.clear();
        this.mode = newMode;
    }

    @Override
    public PermissionDecision request(Tool tool, String actionSummary,
                                      List<String> targetPaths, Map<String, Object> arguments) {
        // 一次裁决只看一次模式快照 —— 若 ②③ 各读一遍字段，
        // 切换发生在两读之间时一次请求会用两个模式裁决出互相矛盾的结论
        PermissionMode current = this.mode;

        List<String> outside = outsidePaths(targetPaths);
        boolean outOfBounds = !outside.isEmpty();

        // 【必须用带参数的版本】有些工具"这次是否只读"取决于参数，
        // 最典型的是 task(mode=full) —— 它能指使子 Agent 去改文件。
        // 用无参版本会让它被当成只读操作放行，那是第六轮审查的 P1。
        //
        // 【构造期兜底】call 可能为 null（老调用方、测试替身），
        // 统一归一成空 Map —— 那样行为等价于旧的无参判断
        boolean readOnly = tool.isReadOnly(arguments == null ? Map.of() : arguments);

        // ① 只读操作 + 未越界 → 永远放行
        //
        // 这一条决定权限系统好不好用：Agent 干活的绝大部分动作是"看"，
        // 如果连读项目内的文件都要确认，用户会因为嫌烦而切到 auto 模式 ——
        // 一个让人嫌烦的安全机制，最终一定会被用户关掉。
        //
        // 但"越界"时这条不成立：读工作目录外的文件和"读项目里的文件"
        // 是两种不同性质的操作，前者可能读到凭据文件
        if (readOnly && !outOfBounds) {
            return PermissionDecision.allow();
        }

        // ② AUTO 模式：全部放行
        if (current == PermissionMode.AUTO) {
            return PermissionDecision.allow();
        }

        // ③ READ_ONLY 模式：越界访问也拒绝（不只是写操作）
        if (current == PermissionMode.READ_ONLY) {
            return PermissionDecision.deny(outOfBounds
                    ? "当前处于只读模式（--permission=read-only），"
                    + "不允许访问工作目录之外的路径：" + tool.name()
                    + "。如需读取项目外的文件，请让用户切换权限模式"
                    + "（/permissions auto，或重启时加 --permission=auto）。"
                    : "当前处于只读模式（--permission=read-only），"
                    + "不允许执行有副作用的操作：" + tool.name()
                    + "。如果需要修改文件，请让用户切换权限模式"
                    + "（/permissions auto，或重启时加 --permission=auto）。");
        }

        // ④ 会话内已授权 —— 但越界访问不适用，见类注释。
        //
        // 这一条是【无锁快路径】：绝大多数请求在这里就返回了，
        // 不会碰到下面那把锁
        if (!outOfBounds && sessionAllowed.contains(tool.name())) {
            return PermissionDecision.allow();
        }

        // ⑤ 询问用户 —— 唯一需要串行的路径
        return askSerially(tool, actionSummary, outside);
    }

    /**
     * 串行地询问用户 —— <b>同一时刻只允许一个确认框</b>。
     *
     * <p>锁的说明见 {@link #askLock}。这里只说<b>为什么锁内要重新检查一次授权</b>。
     *
     * <p>考虑两个并发的子 Agent 都要调 {@code write_file}：
     *
     * <pre>
     *   线程甲：进锁 → 问用户 → 用户按 a（本次会话总是允许）→ sessionAllowed += write_file
     *   线程乙：等锁 …… 拿到锁 → ？
     * </pre>
     *
     * <p>如果直接问，用户会在刚刚授权过之后<b>被同一个问题再问一次</b> ——
     * 这会让"总是允许"看起来像是没生效，用户只能再按一次 {@code a}。
     *
     * <p>所以在锁内重新走一遍第 ④ 条判断。<b>等锁的那段时间里世界可能变了</b>，
     * 而锁只保证互斥、不保证"进来时状态还和刚才一样" ——
     * 这是所有"先检查后执行"跨过临界区时都要问一遍的问题。
     */
    private PermissionDecision askSerially(Tool tool, String actionSummary, List<String> outside) {
        synchronized (askLock) {
            if (outside.isEmpty() && sessionAllowed.contains(tool.name())) {
                return PermissionDecision.allow();
            }
            return ask(tool, actionSummary, outside);
        }
    }

    /**
     * 找出这组路径里落在工作目录之外的。
     *
     * <p><b>返回具体路径而不是一个 boolean</b>（第六轮审查 R6-P2-1）：
     * 因为审批提示需要把它显示出来 —— 用户被问到"要不要允许"时，
     * <b>目标路径正是他做判断唯一需要的信息</b>。
     *
     * <p>之前这里只返回 true/false，于是越界读的提示长这样：
     * <pre>
     *   执行 read_file
     *   ⚠ 该操作涉及【工作目录之外】的路径
     * </pre>
     * 用户知道"它要读外面"，但不知道<b>读哪个文件</b> —— 而"读同级的另一个项目"
     * 和"读 ~/.ssh/id_rsa"是完全不同的两件事。加了一道审批却没说清楚批的是什么，
     * 这道审批就退化成了走过场。
     *
     * <p><b>解析失败时算作越界</b> —— 这是有意的保守选择：
     * 一个连路径都解析不了的输入（非法字符、空字节等），
     * 没有理由认为它是安全的。
     */
    private List<String> outsidePaths(List<String> targetPaths) {
        if (targetPaths == null || targetPaths.isEmpty()) {
            return List.of();
        }
        List<String> outside = new ArrayList<>();
        for (String raw : targetPaths) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            try {
                if (workspace.isOutside(workspace.resolve(raw))) {
                    outside.add(raw);
                }
            } catch (RuntimeException e) {
                // 解析不了 → 当成可疑。把原始字符串报出来 ——
                // "哪个路径让程序看不懂"本身就是排查线索
                outside.add(raw + "（无法解析）");
            }
        }
        return outside;
    }

    private PermissionDecision ask(Tool tool, String actionSummary, List<String> outside) {
        // 没有配置询问器却要求询问 —— 这是配置错误。
        // 【关键】失败方向必须是"拒绝"：宁可让功能不可用，
        // 也不能因为一个配置疏忽而静默放行危险操作
        if (prompter == null) {
            return PermissionDecision.deny(
                    "权限模式为 ask，但当前环境无法向用户确认（没有交互终端）。"
                            + "请改用 --permission=read-only 或 --permission=auto 明确表态。");
        }

        // 越界时在摘要末尾把【具体路径】列出来，而不只是说"涉及外部路径"。
        // 这句话是用户做判断的唯一依据，含糊等于没问
        String summary = outside.isEmpty()
                ? actionSummary
                : actionSummary + "\n\n⚠ 该操作涉及【工作目录之外】的路径：\n"
                + outside.stream().map(p -> "  " + p).collect(Collectors.joining("\n"));

        PermissionPrompter.Answer answer = prompter.prompt(tool, summary);
        if (answer == null) {
            answer = PermissionPrompter.Answer.DENY;
        }

        return switch (answer) {
            case ALLOW_ONCE -> PermissionDecision.allow();
            case ALLOW_SESSION -> {
                sessionAllowed.add(tool.name());
                yield PermissionDecision.allow();
            }
            case DENY -> PermissionDecision.deny(
                    "用户拒绝了这次 " + tool.name() + " 操作。"
                            + "请不要重复发起相同的调用，改用其他方式完成，或向用户说明你的意图。");
        };
    }

    /** 当前会话已授权的工具名（供界面展示） */
    public Set<String> sessionAllowedTools() {
        return Set.copyOf(sessionAllowed);
    }

    public PermissionMode mode() {
        return mode;
    }
}
