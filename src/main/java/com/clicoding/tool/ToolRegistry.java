package com.clicoding.tool;

import com.clicoding.hook.HookContext;
import com.clicoding.hook.HookDecision;
import com.clicoding.hook.HookRunner;
import com.clicoding.llm.ToolCall;
import com.clicoding.llm.ToolDefinition;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;


/**
 * 工具注册中心 —— 工具的登记处与调度台。
 *
 * <p>解决的问题：Agent 循环拿到一个"工具名 + JSON 参数"的调用请求后，
 * 需要找到对应的 {@link Tool} 实现并执行它。如果把这个逻辑散在循环里，
 * 就会变成一大串 {@code if ("read_file".equals(name)) ... else if ...}，
 * 每加一个工具都要改核心循环 —— 典型的开闭原则违反。
 *
 * <p>有了注册中心，加工具只需要在启动时 {@code register(new XxxTool())}，
 * <b>Agent 循环一行都不用改</b>。这是<b>注册表模式（Registry Pattern）</b>，
 * 也是策略模式的一种落地形式。
 *
 * <p><b>面试点：为什么不用反射扫描类路径自动发现工具？</b>
 * 看起来很美好（加个类就自动生效），但代价是：
 * <ul>
 *   <li><b>启动变慢</b>：扫描 classpath 要遍历 jar 包，工具多了很明显</li>
 *   <li><b>顺序不确定</b>：classpath 扫描出来的顺序是未定义的，
 *       而工具列表的顺序会影响 prompt 缓存的命中率（见 Day 12）</li>
 *   <li><b>隐式依赖</b>：代码里看不到"哪些工具被启用了"，
 *       排查问题时要去猜。显式注册虽然多写一行，但可读性强得多</li>
 *   <li>打包成 fat jar 后，扫描行为在各种环境下并不一致</li>
 * </ul>
 * <b>显式优于隐式</b>（Explicit is better than implicit）——
 * 这条来自 Python 之禅的原则，在框架设计里同样成立。
 */
public final class ToolRegistry {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 用 {@link LinkedHashMap} 而不是 HashMap：<b>保持注册顺序</b>。
     *
     * <p>顺序为什么重要？因为发给模型的 tools 列表是有序数组，
     * 而 prompt 缓存（Day 12）是<b>按前缀精确匹配</b>的 ——
     * 列表顺序一变，缓存全部失效，成本直接翻几倍。
     */
    private final Map<String, Tool> tools = new LinkedHashMap<>();

    /**
     * 权限管理器 —— <b>所有工具执行的唯一关卡</b>。
     *
     * <p>它挂在这里而不是界面上，是因为这是<b>执行路径的必经之处</b>。
     * 界面层的审批可以被任何新的调用方绕过（子 Agent、批处理、测试），
     * 而"安全机制一旦能被绕过就等于不存在"。
     */
    private final PermissionManager permissions;

    /**
     * hook 调度台（Day 14）—— 横切关注点的执行入口。
     *
     * <p>挂在这里而不是 {@code AgentLoop}，理由和权限一样：
     * {@code execute()} 是所有工具执行的<b>唯一必经之路</b>，
     * 挂在这里就没有调用方能绕过（子 Agent 的注册表同样要传它进来）。
     *
     * <p>没有配置 hook 时是 {@link HookRunner#NONE}（空跑器，返回放行）——
     * 调用方不需要 {@code if (hooks != null)}，"可选依赖"的标准做法。
     */
    private final HookRunner hookRunner;

    public ToolRegistry(PermissionManager permissions) {
        this(permissions, HookRunner.NONE);
    }

    public ToolRegistry(PermissionManager permissions, HookRunner hookRunner) {
        this.permissions = permissions;
        this.hookRunner = hookRunner == null ? HookRunner.NONE : hookRunner;
    }

    /**
     * 注册一个工具。
     *
     * <p>同名工具直接抛异常而不是覆盖：名字冲突说明有两个人实现了同一个功能，
     * 静默覆盖会让其中一个永远不被调用，而且没有任何提示 ——
     * 这类问题在运行时极难发现（"为什么我改的代码没生效？"）。
     * <b>启动时失败，好过运行时困惑。</b>
     */
    public void register(Tool tool) {
        String name = tool.name();
        if (tools.containsKey(name)) {
            throw new IllegalStateException(
                    "工具名冲突：" + name + "（已存在 " + tools.get(name).getClass().getSimpleName()
                            + "，又来了 " + tool.getClass().getSimpleName() + "）");
        }
        tools.put(name, tool);
    }

    public Optional<Tool> find(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    /** 能力受限视图仍共用权限与 Hook，避免角色筛选后丢掉执行关卡。 */
    public ToolRegistry subset(java.util.function.Predicate<Tool> filter) {
        ToolRegistry selected = new ToolRegistry(permissions, hookRunner);
        tools.values().stream().filter(filter).forEach(selected::register);
        return selected;
    }

    /**
     * 这次调用<b>能否与其他调用并发执行</b>（Day 13）。
     *
     * <p>判断依据是 {@link Tool#isReadOnly()} 的同一条线 —— 只读的工具
     * 不会改变系统状态，所以"先跑 A 再跑 B"和"同时跑 A 和 B"结果一样。
     * 写工具则不然（先写后读 ≠ 先读后写），只能串行。
     *
     * <p><b>这是 {@code isReadOnly()} 的第二个消费方。</b>
     * 第一个是权限系统（只读 + 未越界就放行）。两个消费方从同一个事实出发，
     * 得出的是两个不同维度的结论 —— 一个关于"要不要问用户"，
     * 一个关于"能不能同时干"。<b>同一个属性支撑两处决策，说明它切在了正确的位置上。</b>
     *
     * <p><b>返回 {@code false} 的三种情况</b>：
     * <ul>
     *   <li>工具确实有副作用 —— 必须串行</li>
     *   <li><b>参数说了算的工具这次有副作用</b> —— 比如 {@code task(mode=full)}。
     *       所以这里必须把参数交给 {@link Tool#isReadOnly(Map)}，
     *       而不是只看工具名</li>
     *   <li><b>工具名不存在、或参数解析不了</b> —— 模型臆造工具名、
     *       或者产出的 arguments 不是合法 JSON。这时也返回 false：
     *       让这个调用单独成批、走正常路径，从而拿到那句可读的错误。
     *       （<b>解析不了就当"有副作用"</b>，和项目其余地方的失败方向一致）</li>
     * </ul>
     *
     * <p><b>【第六轮审查 P1 就在这里】</b> 这个方法最初只写 {@code Tool::isReadOnly}
     * （无参版本），于是 {@code task(mode=full)} 被当成只读 ——
     * 两个 full 子 Agent 并发改同一个文件，静默丢改动。
     * <b>调度器需要知道的是"这次调用"，而不是"这个工具"</b>，
     * 而两者只在"参数会改变答案"的工具上分岔 —— 那恰好就是最危险的那个。
     *
     * <p><b>这个方法必须无副作用</b>：它在并发调度前被调用，此时还没有任何
     * 权限询问发生。查表和解析参数都是纯计算，满足这个要求。
     */
    public boolean isReadOnly(ToolCall call) {
        Optional<Tool> maybeTool = find(call.name());
        if (maybeTool.isEmpty()) {
            return false;
        }
        try {
            return maybeTool.get().isReadOnly(parseArguments(call.argumentsOrEmptyObject()));
        } catch (Exception e) {
            // 参数不是合法 JSON —— 待会儿 execute 里还会再解析一次并给出
            // 可读的错误。这里只需要一个保守的答案
            return false;
        }
    }

    /** 已注册的工具列表，保持注册顺序 */
    public Collection<Tool> all() {
        return List.copyOf(tools.values());
    }

    public int size() {
        return tools.size();
    }

    /**
     * 转成发给模型的工具说明列表。
     *
     * <p>每轮请求都要调用它 —— 因为协议是无状态的，工具定义必须随每次请求发送。
     * 这也是"工具越多，固定开销越大"的根源：10 个工具的描述可能有 2000 token，
     * 哪怕这轮根本用不上，也得每轮付这笔钱。
     */
    public List<ToolDefinition> definitions() {
        return tools.values().stream()
                .map(t -> new ToolDefinition(t.name(), t.description(), t.parameterSchema()))
                .toList();
    }

    /**
     * 执行一次工具调用 —— Agent 循环与工具之间的<b>唯一入口</b>。
     *
     * <p>这个方法承担了三件"横切"的事，所以工具实现类可以保持纯粹：
     * <ol>
     *   <li><b>查找</b>：工具不存在时返回可读的错误（模型可能编造了不存在的工具名）</li>
     *   <li><b>参数解析</b>：把 JSON 字符串解析成 Map，并容忍模型产出的非法 JSON</li>
     *   <li><b>异常兜底</b>：把实现类抛出的任何异常转成失败结果，保证循环不被打断</li>
     * </ol>
     */
    public ToolResult execute(ToolCall call) {
        try (var archive = com.clicoding.artifact.Artifacts.call(call.name(), call.id());
             var span = com.clicoding.trace.Trace.span("tool", Map.of("name", String.valueOf(call.name()), "callId", String.valueOf(call.id())))) {
            ToolResult result = executeInternal(call);
            span.finish(result.success() ? "ok" : "error", Map.of("outputChars", result.content().length(),
                    "elapsedMillis", result.elapsedMillis()));
            return result;
        }
    }

    private ToolResult executeInternal(ToolCall call) {
        if (Thread.currentThread().isInterrupted()) return ToolResult.error("未执行：任务已取消");
        long start = System.currentTimeMillis();

        Optional<Tool> maybeTool = find(call.name());
        if (maybeTool.isEmpty()) {
            // 模型臆造工具名是真实会发生的（尤其是上下文里出现过相似名字时）。
            // 不要抛异常，把可用工具名单告诉它，它通常下一次就能改对
            return ToolResult.error("不存在名为 " + call.name() + " 的工具。可用工具："
                    + String.join(", ", tools.keySet())).withElapsed(elapsed(start));
        }

        Map<String, Object> arguments;
        try {
            arguments = parseArguments(call.argumentsOrEmptyObject());
        } catch (Exception e) {
            // 模型产出的 arguments 偶尔不是合法 JSON（多余逗号、单引号、缺少引号…）。
            // 这是"模型的输出不可信"这一事实的具体体现，必须防御
            return ToolResult.error("参数不是合法的 JSON：" + call.argumentsOrEmptyObject()
                    + "\n请重新构造参数，确保是严格的 JSON 对象。").withElapsed(elapsed(start));
        }

        Tool tool = maybeTool.get();

        // 【PreToolUse hook】排在权限检查【之前】——
        // hook 是用户自己设的自动策略（比如"禁止动 .env"），它先挡住的话
        // 就不用再拿一个审批弹窗去打扰用户。代价是：被权限拒绝的调用也可能跑过
        // pre-hook —— 这个取舍是划算的，因为 pre-hook 自己是用户配的，
        // 跑一次它的成本远低于"让用户每次多确认一次"。
        //
        // 拦截原因回传给模型 —— 和权限拒绝同一条路：模型要知道"为什么不行"
        // 才会换思路，而不是原地重试
        HookDecision pre = hookRunner.run(HookContext.beforeTool(call.name(), arguments));
        if (!pre.allowed()) {
            return ToolResult.error("被 PreToolUse hook 拦截：" + pre.reason())
                    .withElapsed(elapsed(start));
        }

        // 【权限关卡】所有执行都必须经过这里 —— 见 permissions 字段的说明。
        // 注意它排在参数解析之后：权限提示里要显示"这次具体要干什么"，
        // 而那需要先知道参数
        //
        // 【异常兜底】权限检查本身也会出错 —— prompter 抛异常、describeAction 抛异常、
        // 路径解析遇到非法字符…… 它必须和工具执行一样被兜住：
        // 否则异常会一路冒到 Repl.chat（那里只 catch LlmException），
        // 结果是整个 REPL 崩溃退出、当前会话连同历史一起丢失。
        //
        // 失败方向取【拒绝】，与项目其余 fail-safe 一致 ——
        // "检查不了了"绝不等于"那就放行吧"
        PermissionDecision decision;
        try {
            String summary = tool.describeAction(arguments);
            List<String> paths = tool.targetPaths(arguments);
            // arguments 也要传 —— 有些工具"这次是否只读"取决于参数
            // （task 的 mode），只看工具名会让它被错误放行
            decision = permissions.request(tool, summary, paths, arguments);
        } catch (Exception e) {
            return ToolResult.error("权限检查过程出错，已阻止本次操作以免误放行："
                    + e.getClass().getSimpleName() + ": " + e.getMessage()
                    + "\n（这是程序缺陷，不是参数问题。请告知用户。）")
                    .withElapsed(elapsed(start));
        }

        if (!decision.allowed()) {
            // 拒绝原因会作为工具结果回传给模型 —— 这很关键，
            // 模型需要知道"为什么被拒"才能换个思路，而不是原地重试
            return ToolResult.error(decision.reasonOrEmpty()).withElapsed(elapsed(start));
        }

        try {
            return applyPostHook(call, arguments, tool.execute(arguments).withElapsed(elapsed(start)));
        } catch (Exception e) {
            // 【中断标志位必须恢复】（第七轮审查）
            //
            // 走到这里说明是"我们的 bug"或"外部中断"，而不是"可预期的失败"。
            // 依然不向上抛 —— 一次工具崩溃不该让整个会话终止，
            // 而且错误信息回传给模型后，它往往能绕开这个问题继续完成任务。
            //
            // 但 InterruptedException 有个额外的义务：**吞掉它而不恢复标志位，
            // 调用栈上层的取消逻辑就永远等不到信号** —— 这是 Java 并发的经典陷阱，
            // 项目里 OpenAI provider 和 ToolRunner 都特意恢复过，
            // 唯独这条链漏了（后果是 BashTool 被打断时不会去 killProcessTree，
            // 子进程会留在后台）。
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return applyPostHook(call, arguments, ToolResult.error("工具执行异常："
                    + e.getClass().getSimpleName() + ": " + e.getMessage())
                    .withElapsed(elapsed(start)));
        }
    }

    /**
     * PostToolUse hook 的挂接 —— <b>成败都触发</b>。
     *
     * <p>失败也触发是刻意的："跑完测试发现挂了"这类通知恰恰只在失败时才有意义。
     * 只在成功时触发的话，hook 看到的世界永远是歌舞升平的。
     *
     * <p><b>拦截的语义在这里和 PreToolUse 不同</b>：工具已经执行完了，
     * 副作用已经发生，"拦"是拦不回的。所以 PostToolUse 的 block 只做一件事 ——
     * 把原因<b>追加</b>到工具结果里让模型看见（比如"改完文件后跑格式化失败了"），
     * 让它决定要不要补救。工具本身的执行结果保留原样，
     * 不把成功改写成失败 —— 事实就是事实，hook 的意见是另一条信息。
     */
    private ToolResult applyPostHook(ToolCall call, Map<String, Object> arguments, ToolResult result) {
        if (Thread.currentThread().isInterrupted()) return result;
        HookDecision post = hookRunner.run(
                HookContext.afterTool(call.name(), arguments, result.content()));
        if (post.allowed()) {
            // 附注（hook 的 stdout）走 note 通道 —— 只给用户看，不进模型上下文
            return post.note() == null || post.note().isBlank()
                    ? result
                    : result.withNote(post.note().trim());
        }
        String merged = result.content()
                + "\n\n[PostToolUse hook 拦截] " + post.reason();
        return result.success()
                ? ToolResult.ok(merged).withElapsed(result.elapsedMillis())
                : ToolResult.error(merged).withElapsed(result.elapsedMillis());
    }

    /**
     * 解析参数 JSON。
     *
     * <p>用 {@code TypeReference} 保留泛型信息 —— 直接写 {@code Map.class}
     * 得到的是 {@code Map<String, Object>} 的擦除版本，Jackson 无法正确推断值类型。
     * <b>这是 Java 泛型擦除在实际使用中最常踩的坑之一。</b>
     */
    private static Map<String, Object> parseArguments(String json) throws Exception {
        if (json != null && json.length() > 262_144) throw new IllegalArgumentException("工具参数超过 256 KiB 字符额度");
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        // 有些模型会把参数包成 JSON 字符串再传一次（双重编码），这里容错一下
        String trimmed = json.trim();
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            trimmed = MAPPER.readValue(trimmed, String.class).trim();
        }
        Map<String, Object> parsed = MAPPER.readValue(trimmed, new TypeReference<Map<String, Object>>() {});
        if (parsed == null) throw new IllegalArgumentException("工具参数必须是 JSON 对象，不能是 null");
        return parsed;
    }

    private static long elapsed(long start) {
        return System.currentTimeMillis() - start;
    }
}
