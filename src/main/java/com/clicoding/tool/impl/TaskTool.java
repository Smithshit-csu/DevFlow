package com.clicoding.tool.impl;

import com.clicoding.tool.JsonArgs;
import com.clicoding.tool.JsonSchema;
import com.clicoding.tool.SubAgentRunner;
import com.clicoding.tool.Tool;
import com.clicoding.tool.ToolResult;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * task —— 把一个独立任务交给子 Agent，只收回它的结论（Day 13）。
 *
 * <p><b>这是本项目的第九个工具，也是唯一一个"调用另一个 Agent"的工具。</b>
 * 它不给 Agent 增加新的外部能力（不能读更多文件、不能跑更多命令），
 * 增加的是<b>组织能力</b>：把"读二十个文件然后归纳"这件事包成一个动作，
 * 中间过程不占主上下文。
 *
 * <h2>一、上下文隔离：它解决的是什么问题</h2>
 *
 * <p>假设用户问"这个项目的错误处理是怎么做的"。主 Agent 的直觉是
 * grep 一遍、读七八个文件、再总结 —— 这套动作会往上下文里塞几万 token，
 * 而那些细节在结论产出之后就<b>再也不会被用到</b>了。
 *
 * <p>交给子 Agent 做就不一样：它烧掉几万 token 在自己的上下文里，
 * 主 Agent 只收到一段五百字的归纳。<b>贵的那部分被隔离在主线之外。</b>
 *
 * <p>代价是主 Agent 必须把任务说清楚（子 Agent 看不到历史、不能追问）——
 * 这个代价换来的是"一次性写清楚"取代"每一轮都背着那几万 token"。
 *
 * <h2>二、isReadOnly 的答案取决于 mode —— 一次被纠正过的判断</h2>
 *
 * <p><b>【这里原来写着"返回 true，因为审批责任下沉"—— 那个判断是错的。】</b>
 * 第七轮审查发现：把 {@code task} 无差别地声明为只读，会让
 * {@code task(mode=full)} 被 {@code ToolRunner} 划进<b>并发批</b>，
 * 于是两个 full 子 Agent 同时"读→改→写"同一个文件，
 * 后写者的原子替换基于旧内容 —— <b>先写者那笔用户已批准的修改静默消失</b>，
 * 而两条工具结果都报成功。
 *
 * <p><b>错在哪</b>：当时把两个不同的问题混成了一个。
 * <ul>
 *   <li>"这次调用<b>会不会改东西</b>" —— 这是 {@code isReadOnly} 真正要回答的，
 *       而 {@code mode=full} 的答案是<b>会</b></li>
 *   <li>"这次调用<b>要不要问用户</b>" —— 这是权限层的<b>策略</b>，
 *       而它当时被"审批责任下沉"这个理由说服了</li>
 * </ul>
 * 用一个"有没有副作用"的属性，去表达一个"审批策略"的结论 ——
 * 而调度器正好在按前者解释它。**同一个布尔值被两个消费方按不同语义读，
 * 分歧迟早会以一次静默的数据丢失现身。**
 *
 * <p>现在两个问题各归各位：
 * <ul>
 *   <li>{@link #isReadOnly(Map)} —— 看 {@code mode} 如实回答"有没有副作用"。
 *       调度器据此决定能不能并发，权限层据此决定要不要问</li>
 *   <li>审批责任下沉<b>依然成立</b>：子 Agent 内部的每次写还是各自再走一遍权限系统。
 *       变的只是"启动它"这件事现在也要过一次审批 ——
 *       而那恰好是一个值得问的问题：<b>要不要让一个能改文件的自主 Agent 开始干活。</b></li>
 * </ul>
 *
 * <p>默认模式（{@code read-only}）的行为完全没变：免审批、可与别的只读调用并发。
 * 这和 {@code bash} 的选择仍然不同（它的 {@code isReadOnly()} 恒为 false），
 * 区别在于 <b>bash 的命令是字符串，权限层读不懂它要干什么</b>；
 * 而 {@code task} 的意图就在它的参数里，读得懂，所以不必一刀切。
 *
 * <h2>三、模式的默认值</h2>
 *
 * <p>{@code mode} 默认 {@code read-only}。安全的默认值应该是最保守的那个，
 * 而模型在绝大多数情况下也确实只是派子 Agent 去"看看"。
 * 需要改文件时要显式写出来 —— <b>让"要动文件"成为一次有意识的表达</b>。
 */
public final class TaskTool implements Tool {

    /** 只读模式：子 Agent 只拿得到只读工具 */
    public static final String MODE_READ_ONLY = "read-only";

    /** 全功能模式：子 Agent 拿到和主 Agent 一样的工具集（除了本工具） */
    public static final String MODE_FULL = "full";

    /**
     * 子 Agent 自己的轮数上限。
     *
     * <p>默认 20 轮，由 Main 注入独立配置；不再以固定 8 轮限制跨文件调查。
     *
     * <p>这个上限也保护了主 Agent 的预算：子 Agent 的 token 消耗
     * 同样记在用户的账上，只是不占主上下文。
     */
    private final int maxRounds;

    /** description 缺失时，用 prompt 的前若干字符兜底 */
    private static final int FALLBACK_LABEL_CHARS = 30;

    private final SubAgentRunner runner;

    /**
     * 当前注册的全部工具。
     *
     * <p><b>【为什么是晚绑定】</b> 因为存在一个先有鸡还是先有蛋的问题：
     * 这个工具需要"工具列表"才能挑出子集，而它自己就在那个列表里 ——
     * 组装的时候它还没有被注册进去。
     *
     * <p>手法和 {@code DefaultPermissionManager.setPrompter} 完全一样：
     * 留一个可后设的引用，由 {@code Main} 在注册完之后补上。
     * <b>失败方向是安全的</b> —— 忘了设置的话，取到的是空列表，
     * 子 Agent 会拿到"无可用工具"的明确错误，而不是某个隐蔽的异常。
     *
     * <p>用 {@code volatile} 是因为它可能在主线程设置、在工具执行线程读取
     * （{@link com.clicoding.agent.ToolRunner} 会并发跑只读工具）。
     */
    private volatile Supplier<Collection<Tool>> toolSource = List::of;

    public TaskTool(SubAgentRunner runner) {
        this(runner, 20);
    }
    public TaskTool(SubAgentRunner runner, int maxRounds) {
        if (maxRounds < 1 || maxRounds > 200) throw new IllegalArgumentException("子 Agent 轮数必须为 1~200");
        this.runner = runner;
        this.maxRounds = maxRounds;
    }

    /** 稍后注入工具来源（见 {@link #toolSource}）。由 {@code Main} 在注册完所有工具后调用 */
    public void setToolSource(Supplier<Collection<Tool>> source) {
        this.toolSource = (source == null) ? List::of : source;
    }

    @Override
    public String name() {
        return "task";
    }

    @Override
    public String description() {
        return """
                把一个独立的任务交给子 Agent 去做，只收回它的最终结论。
                子 Agent 的完整探索过程【不会进入你的上下文】—— 这是它最大的价值：
                让它去读十几个文件、翻遍目录，你只收到一段归纳。

                什么时候用（这些场景能省下大量上下文）：
                - 需要在大范围里搜索并汇总，比如"找出所有调用 X 的地方并归纳它们的模式"
                - 需要读很多文件才能回答，而你只关心结论、不关心过程
                - 几件互不相关的小事，可以在同一轮里发出多个 task 调用，它们会并行执行。
                  注意：full 模式的多个 task 会【依次】执行而不是并行 ——
                  并行改文件会互相覆盖，所以带写权限的任务必须排队

                什么时候不要用：
                - 只需要读一个已知文件 —— 直接 read_file，派子 Agent 更慢也更贵
                - 任务需要用户确认或补充信息 —— 子 Agent 无法与用户交互
                - 任务依赖我们前面聊过的细节 —— 子 Agent 看不到这段对话，
                  除非你把相关背景写进 prompt

                写 prompt 的要求（它是子 Agent 能看到的【全部】信息）：
                - 说清楚：要查什么、在哪个范围查、什么样的结果算完成
                - 如果你已经知道一些线索（文件名、函数名、之前的发现），写进去
                - 报告要它给什么，你就明确要什么（比如"列出文件路径和行号"）""";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return JsonSchema.object()
                .string("description", "任务的简短描述（3-5 个词），用于界面显示和记录命名", true)
                .string("prompt", "交给子 Agent 的完整任务说明。它看不到我们的对话，"
                        + "所以必须自包含：背景、要查什么、期望的输出格式都要写进去", true)
                .string("mode", "子 Agent 的权限模式：read-only（默认，只能查看）"
                        + "或 full（可以修改文件，每次修改仍会向用户确认）")
                .build();
    }

    /**
     * 不声明为只读 —— <b>因为答案取决于参数，而这里答不了</b>。
     *
     * <p>这个无参版本只在"没有具体调用"的场合被用到（比如 {@code /tools} 的染色），
     * 那时只能给一个<b>保守答案</b>：{@code task} 在 {@code mode=full} 时
     * 确实能改文件，所以它不属于"只读工具"。
     *
     * <p><b>真正决定行为的是下面那个带参数的版本</b> —— 权限判断和并发调度
     * 都走那一条路。
     */
    @Override
    public boolean isReadOnly() {
        return false;
    }

    /**
     * <b>这一次调用</b>是不是只读 —— 看 {@code mode} 参数。
     *
     * <p>这是第六轮审查那个 P1 的修复点。当时无参版本恒返回 {@code true}，
     * 于是两个 {@code mode=full} 的子 Agent 被当成只读调用<b>并发跑起来</b>，
     * 各自"读→改→写"同一个文件，后写覆盖先写、静默丢改动。
     *
     * <p>修法不是"在调度器里特判 task"，而是让这个问题能被正确回答：
     * <b>把参数交给工具自己判断</b>。调度器不需要知道 {@code task} 的存在，
     * 也不需要知道 {@code mode} 是什么 —— 它只问"这次调用只读吗"。
     *
     * <h3>这个返回值同时管三件事</h3>
     *
     * <ul>
     *   <li><b>并发调度</b>：只读才进并发批。{@code full} 的 task 单独成批、
     *       与前后调用保持顺序 —— 这正是 {@code ToolRunner} 承诺的
     *       "写操作不被并发"</li>
     *   <li><b>权限审批</b>：只读 + 未越界才免审批。{@code full} 的 task
     *       会先问一次"要不要启动一个能改文件的子 Agent"，
     *       而子 Agent 内部的每次写<b>照样各自再问一遍</b></li>
     *   <li><b>只读模式</b>：{@code --permission=read-only} 下，
     *       {@code task(mode=full)} 会被<b>当场拒绝</b>而不是启动之后
     *       让内部每个写操作逐个失败 —— 后者用户看到的是一堆莫名其妙的拒绝</li>
     * </ul>
     *
     * <p><b>注意默认模式（read-only）的行为完全没变</b>：
     * 它依然免审批、依然能和别的只读调用并发。
     * 变的只有 {@code mode=full} 这一条路径。
     */
    @Override
    public boolean isReadOnly(Map<String, Object> arguments) {
        return !MODE_FULL.equalsIgnoreCase(mode(arguments));
    }

    @Override
    public String describeAction(Map<String, Object> arguments) {
        String label = label(arguments);
        boolean full = MODE_FULL.equalsIgnoreCase(mode(arguments));
        return "启动子 Agent：" + label
                + "\n  模式：" + (full ? "full（可修改文件）" : "read-only（只能查看）");
    }

    @Override
    public ToolResult execute(Map<String, Object> arguments) throws Exception {
        String prompt = JsonArgs.str(arguments, "prompt");
        if (prompt == null || prompt.isBlank()) {
            // 参数问题要给出可操作的指引，而不只是"参数错误" ——
            // 模型看到"prompt 不能为空"和看到"任务说明不能为空，
            // 因为子 Agent 看不到我们的对话"这两种提示，改对的速度完全不同
            return ToolResult.error(
                    "prompt 不能为空。子 Agent 看不到我们当前的对话，"
                            + "所以你必须把任务完整地写在 prompt 里："
                            + "要查什么、在哪里查、期望什么样的结果。");
        }

        String mode = mode(arguments);
        boolean full = MODE_FULL.equalsIgnoreCase(mode);
        if (!full && !MODE_READ_ONLY.equalsIgnoreCase(mode)) {
            return ToolResult.error("不认识的 mode：" + mode
                    + "。可选值：" + MODE_READ_ONLY + "（默认，只能查看）、"
                    + MODE_FULL + "（可以修改文件）。");
        }

        List<Tool> subset = selectTools(full);
        if (subset.isEmpty()) {
            // 走到这里说明工具来源没接上（组装漏了 setToolSource）。
            // 明说这是程序问题 —— 否则模型会以为是自己参数写错了，
            // 然后徒劳地换个说法重试好几次
            return ToolResult.error("子 Agent 没有可用的工具。"
                    + "（这是程序装配问题，不是你的参数问题，请告知用户。）");
        }

        SubAgentRunner.Report report = runner.run(new SubAgentRunner.Request(
                label(arguments), prompt, subset, maxRounds));

        // 附注只给用户看，不进历史：模型要的是结论，
        // 而"跑了 5 轮 12 次工具调用"这类元信息对它没有价值，只会占 token
        //
        // 【失败时同样要给附注】第七轮审查修的：原先失败分支直接
        // `ToolResult.error(report.text())`，把记录位置丢了 ——
        // 而<b>失败恰恰是用户最想翻记录的时刻</b>。
        // "它跑了 3 轮之后崩了"配上"过程记录在哪里"才是一条完整的报告。
        if (!report.success()) {
            return ToolResult.error(report.text()).withNote(note(report, full));
        }
        return ToolResult.ok(report.text()).withNote(note(report, full));
    }

    /**
     * 挑出交给子 Agent 的工具子集。
     *
     * <p><b>两件事在这里被确定，而且都由这一个方法决定</b>：
     * <ol>
     *   <li><b>子 Agent 能干什么</b> —— 只读模式下它拿不到任何写工具，
     *       于是"不能改文件"这件事成了结构性的，而不是靠提示词劝阻的</li>
     *   <li><b>这次 task 调用能不能被并发调度</b> ——
     *       全是只读工具的子集意味着子 Agent 不会产生副作用，
     *       所以多个 task 可以同时跑（见 {@code ToolRunner}）</li>
     * </ol>
     *
     * <p><b>递归禁止</b>：结果里永远不含本工具。
     * 这不是"防一手"而是必需 —— 没有它，一个把自己拆成两半的子 Agent
     * 可以无限套娃下去，直到烧完额度或者耗尽内存。
     * 而且这个检查是<b>按名字</b>而不是按类型做的：
     * 将来如果有 {@code TaskTool} 的第二个变体，它也会被一起挡掉。
     */
    private List<Tool> selectTools(boolean full) {
        return toolSource.get().stream()
                .filter(tool -> !name().equals(tool.name()))
                .filter(tool -> full || tool.isReadOnly())
                .toList();
    }

    /**
     * 一行给用户看的统计。
     *
     * <p>它是用户判断"这份结论值不值得信"的依据 ——
     * 跑了 5 轮、12 次工具调用的结论，和 1 轮就下结论的，
     * 可信度显然不同。<b>把过程指标露出来，用户才有判断的抓手。</b>
     */
    private static String note(SubAgentRunner.Report report, boolean full) {
        StringBuilder sb = new StringBuilder();
        // 状态词要如实 —— 失败时报"已完成"会让人以为任务做完了
        sb.append(report.success() ? "子 Agent 已完成" : "子 Agent 未完成")
                .append("  ·  ").append(report.summary());
        if (full) {
            sb.append("  ·  full 模式");
        }
        if (report.recordLocation() != null) {
            sb.append("\n过程记录：").append(report.recordLocation());
        }
        return sb.toString();
    }

    /**
     * 任务简述。模型偶尔会漏掉这个参数 —— 用 prompt 的开头兜底，
     * 而不是报错：它是给界面看的标签，缺了它任务照样能跑，
     * <b>为一个展示用的字段让整次调用失败是本末倒置</b>。
     */
    private static String label(Map<String, Object> arguments) {
        return JsonArgs.str(arguments, "description", "").isBlank()
                ? firstLine(JsonArgs.str(arguments, "prompt", ""))
                : JsonArgs.str(arguments, "description");
    }

    private static String firstLine(String prompt) {
        String oneLine = prompt.replaceAll("\\s+", " ").strip();
        if (oneLine.isEmpty()) {
            return "(未命名任务)";
        }
        return oneLine.length() <= FALLBACK_LABEL_CHARS
                ? oneLine
                : oneLine.substring(0, FALLBACK_LABEL_CHARS) + "…";
    }

    private static String mode(Map<String, Object> arguments) {
        return JsonArgs.str(arguments, "mode", MODE_READ_ONLY);
    }
}
