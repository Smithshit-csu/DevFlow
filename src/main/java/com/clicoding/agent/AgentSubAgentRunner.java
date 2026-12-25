package com.clicoding.agent;

import com.clicoding.hook.HookRunner;
import com.clicoding.llm.LlmProvider;
import com.clicoding.prompt.SubAgentPrompt;
import com.clicoding.tool.PermissionManager;
import com.clicoding.tool.SubAgentRunner;
import com.clicoding.tool.Tool;
import com.clicoding.tool.ToolRegistry;
import com.clicoding.tool.ToolResult;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 用真正的 Agent 循环跑一个子 Agent（Day 13）。
 *
 * <p>{@link SubAgentRunner} 的实现类 —— {@code TaskTool} 只认接口，
 * 所以这个类放在 {@code agent} 包（理由见接口的类注释）。
 *
 * <h3>上下文隔离：子 Agent 的价值所在，也是它的代价</h3>
 *
 * <p>子 Agent 拿到的是一个<b>全新的 {@link Conversation}</b>，
 * 里面只有一条 user 消息（主 Agent 写的任务说明）。它看不到主对话，
 * 主对话也看不到它的过程 —— 只有最后那份报告回去。
 *
 * <p><b>为什么要隔离？</b> 因为子 Agent 存在的理由就是"把大量探索挡在主线之外"。
 * 让它读二十个文件、翻十个目录，产出三段结论 —— 主上下文只增加那三段。
 * 如果它能看到主历史，那它的探索也会反过来进主历史，
 * 这个类就没有存在意义了。
 *
 * <p><b>代价是主 Agent 必须把话说清楚。</b> 隔离得越彻底，
 * 任务说明写得含糊的后果就越严重 —— 子 Agent 不会追问，
 * 它会按自己的理解做完，然后交回一份答非所问的报告。
 * 这个代价是值得的：<b>它把"沟通成本"从"每一轮都背着"变成"一次性写清楚"。</b>
 *
 * <h3>与主 Agent 共享的三样东西</h3>
 *
 * <p>不是所有东西都该隔离：
 * <ul>
 *   <li><b>权限管理器</b> —— 子 Agent 里的写操作照样要经过用户审批。
 *       隔离了它，子 Agent 就成了绕过权限的后门</li>
 *   <li><b>压缩器</b> —— 子 Agent 一样可能跑长，一样会撞上窗口</li>
 *   <li><b>模型与上下文窗口</b> —— 用同一份配置，避免"为什么子 Agent 变笨了"
 *       变成一个需要排查的问题</li>
 * </ul>
 */
public final class AgentSubAgentRunner implements SubAgentRunner {

    /**
     * 报告的长度上限。
     *
     * <p>报告要进主 Agent 的上下文，而它的详细程度是有边际递减的：
     * 一份 3000 字的报告已经足够说清"结论 + 依据 + 待办"，
     * 再长的部分多半是誊抄的文件内容 —— 那些东西主 Agent 需要时自己会去读。
     *
     * <p><b>截断时必须说明</b>（这条原则在项目里出现过很多次了：
     * 不说明的话，主 Agent 会以为这就是全部）。
     */
    private static final int MAX_REPORT_CHARS = 6000;

    private final LlmProvider provider;
    private final PermissionManager permissions;
    private final ContextCompressor compressor;
    private final Path workspace;
    private final int contextWindow;
    private final SubAgentRecorder recorder;

    /**
     * hook 调度台（Day 14）—— <b>必须和主 Agent 用同一个</b>。
     *
     * <p>不是可选项：{@code PreToolUse} 的 hook 是用户设的检查关卡
     * （比如"禁止改 .env"）。如果子 Agent 的工具注册表不带 hook，
     * 模型只要派一个子 Agent 就能绕过全部检查 —— <b>安全机制一旦能被绕过就等于不存在</b>，
     * 这和 Day 9 "权限管理器必须挂在 ToolRegistry 上"是同一条教训。
     *
     * <p>所以这里用构造器注入（忘了传就编译不过），而不是像 {@code progress} 那样留 setter ——
     * 晚绑定适合"暂时没有也安全"的依赖，hook 不属于那一类。
     */
    private final HookRunner hookRunner;

    /**
     * 进度出口（第六轮审查 R6-P3-3）。
     *
     * <p>为什么它和 {@link #recorder} 分开？因为两者的消费者完全不同：
     * <ul>
     *   <li>{@code recorder} 写给<b>事后</b>翻记录的人 —— 要完整</li>
     *   <li>{@code progress} 写给<b>此刻</b>盯屏幕的人 —— 要及时、要短</li>
     * </ul>
     * 混在一起会导致"为了记录完整而打出一屏字"或者"为了界面清爽而丢掉记录"，
     * 两种都不对。这和 {@code AgentListener} 与 {@code MessageSink} 的分工是同一条原则。
     *
     * <p><b>【为什么不是 final —— 晚绑定】</b> 因为 {@code Main} 里存在一个循环：
     * {@code Repl} 需要 {@code AgentLoop} → {@code AgentLoop} 需要 {@code ToolRegistry}
     * → {@code ToolRegistry} 里有 {@code TaskTool} → {@code TaskTool} 需要本类
     * → 而本类需要一个由 {@code Repl} 提供的出口。<b>首尾相接。</b>
     *
     * <p>手法和 {@link com.clicoding.tool.DefaultPermissionManager#setPrompter} 一致：
     * 留一个可后设的引用，由 {@code Main} 在 {@code Repl} 建好之后补上。
     * <b>失败方向同样是安全的</b> —— 忘了设置就退化成 {@link SubAgentProgress#NONE}
     * （不报进度），而不是崩在某个空引用上。
     *
     * <p>用 {@code volatile}：它可能在主线程设置、在子 Agent 的虚拟线程读取。
     */
    private volatile SubAgentProgress progress;
    private volatile java.util.function.Function<String, String> referenceSource = query -> "";
    public void setReferenceSource(java.util.function.Function<String, String> source) { this.referenceSource = source; }

    public AgentSubAgentRunner(LlmProvider provider, PermissionManager permissions,
                               ContextCompressor compressor, Path workspace,
                               int contextWindow, SubAgentRecorder recorder,
                               HookRunner hookRunner) {
        this(provider, permissions, compressor, workspace, contextWindow, recorder,
                hookRunner, SubAgentProgress.NONE);
    }

    public AgentSubAgentRunner(LlmProvider provider, PermissionManager permissions,
                               ContextCompressor compressor, Path workspace,
                               int contextWindow, SubAgentRecorder recorder,
                               HookRunner hookRunner, SubAgentProgress progress) {
        this.provider = provider;
        this.permissions = permissions;
        this.compressor = compressor;
        this.workspace = workspace;
        this.contextWindow = contextWindow;
        this.recorder = recorder == null ? SubAgentRecorder.NONE : recorder;
        this.hookRunner = hookRunner == null ? HookRunner.NONE : hookRunner;
        this.progress = progress == null ? SubAgentProgress.NONE : progress;
    }

    /**
     * 稍后注入进度出口（见 {@link #progress} 的说明）。
     *
     * <p>由 {@code Main} 在 {@code Repl} 构造完成之后调用。
     */
    public void setProgress(SubAgentProgress progress) {
        this.progress = progress == null ? SubAgentProgress.NONE : progress;
    }

    @Override
    public Report run(Request request) {
        long start = System.currentTimeMillis();

        // 【记录失败要能降级】open 拿不到记录（磁盘满、没有当前会话）时返回 null，
        // 子 Agent 照跑不误 —— 记录是锦上添花，不是跑任务的前提
        SubAgentRecorder.Recorder record = recorder.open(request.description());
        MessageSink sink = (record == null) ? MessageSink.NONE : record;

        try {
            Conversation conversation = new Conversation(
                    SubAgentPrompt.build(workspace, request.tools()), contextWindow, sink);
            conversation.addUser(request.prompt());

            SubAgentListener listener =
                    new SubAgentListener(request.description(), start, progress);
            AgentResult result = loopFor(request).run(conversation, listener);

            return new Report(
                    result.isCompleted(),
                    composeReport(result, listener),
                    result.rounds(),
                    listener.toolCalls,
                    System.currentTimeMillis() - start,
                    record == null ? null : record.location());

        } catch (Exception e) {
            // 子 Agent 失败不该让主任务失败 —— 它会变成一条失败的工具结果，
            // 主 Agent 看到之后可以自己去做、或者换个说法再派一次
            //
            // 【记录位置要带上】记录是在跑循环之前就开的，所以即使中途夭折，
            // 文件里也已经有了前面几轮的真实过程 —— 而那正是出问题时
            // 唯一能回答"它到底查了什么"的东西
            return Report.failure(
                    "子 Agent 执行失败：" + e.getClass().getSimpleName() + ": " + e.getMessage()
                            + "\n（这条任务没有完成。你可以自己做，或者把任务说明写得更具体一些再试。）",
                    System.currentTimeMillis() - start,
                    record == null ? null : record.location());
        } finally {
            // close 必须幂等 —— 正常路径走到这里，异常路径也走到这里
            if (record != null) {
                record.close("done");
            }
        }
    }

    /**
     * 造一个专属于子 Agent 的循环。
     *
     * <p><b>关键是那个新的 {@link ToolRegistry}</b>：它只装这次批准的工具子集，
     * 而 {@code TaskTool} 不在里面 —— <b>这就是"禁止递归"的实现</b>。
     *
     * <p>为什么不在子 Agent 的循环里判断"你还能不能再派子 Agent"？
     * 因为那样就得在每个可能派生的地方加一道检查，而漏掉任何一处都会导致
     * 无限递归（子 Agent 派子 Agent 派子 Agent……直到烧完额度或者栈溢出）。
     * <b>从工具集里拿掉它，递归就成了结构上不可能的事</b> ——
     * 模型看不到这个工具，就不会去调它。
     *
     * <p>这正是 Day 4 那句"Agent 的能力边界就是这个接口的实现类集合"的直接应用：
     * <b>想限制一个 Agent 能做什么，不要靠提示词去劝，要靠它手上的工具表。</b>
     */
    private AgentLoop loopFor(Request request) {
        // hook 必须传进来 —— 见 hookRunner 字段的说明：不传的话，
        // 模型派个子 Agent 就绕过了用户配的 PreToolUse 检查
        ToolRegistry registry = new ToolRegistry(permissions, hookRunner);
        for (Tool tool : request.tools()) {
            registry.register(tool);
        }
        // 流式对流式：子 Agent 的中间输出不给任何人看（过程在记录文件里），
        // 所以用非流式 —— 少一条随时可能出错的通路
        return new AgentLoop(provider, registry, false, request.maxRounds(), compressor, referenceSource);
    }

    /**
     * 把循环的结局拼成一份报告。
     *
     * <p><b>最关键的一条：没正常跑完必须写在报告里。</b>
     *
     * <p>因为主 Agent 看到的只有这段文字。如果子 Agent 在第 8 轮被
     * "检测到重复调用"拦停，而报告里只有它前 7 轮的发现，
     * 主 Agent 会理所当然地把它当成一份完整结论 ——
     * 然后基于一个<b>半截的探索</b>继续往下做。
     *
     * <p>这类"残缺被当成了完整"的失效模式在这个项目里出现过好几次
     * （截断的输出、丢失的摘要、被省略的历史）。处置方式每次都一样：
     * <b>把残缺说出来，让下游有机会自己决定要不要补救。</b>
     */
    private String composeReport(AgentResult result, SubAgentListener listener) {
        String text = result.isCompleted() ? result.textOrEmpty() : listener.lastModelText();

        StringBuilder sb = new StringBuilder();
        sb.append(text.isBlank() ? "（子 Agent 没有给出任何文字结论）" : text);

        if (!result.isCompleted()) {
            sb.append("\n\n[子 Agent 未正常结束：").append(describe(result.status())).append("]");
        }
        if (!listener.warnings.isEmpty()) {
            sb.append("\n\n[过程中的提示]");
            for (String warning : listener.warnings) {
                sb.append("\n- ").append(warning);
            }
        }
        return truncate(sb.toString());
    }

    /** 中止原因转成人话 —— 主 Agent 需要据此判断"这份报告可信到什么程度" */
    private static String describe(AgentResult.Status status) {
        return switch (status) {
            case EXECUTION_FAILED -> "执行失败";
            case INCOMPLETE -> "模型响应不完整，未执行该响应中的工具";
            case CANCELLED -> "任务已取消";
            case MAX_ROUNDS -> "达到轮数上限，任务可能没做完";
            case LOOP_DETECTED -> "检测到重复的工具调用，已主动停止";
            case CONTEXT_EXHAUSTED -> "上下文耗尽，已主动停止";
            case COMPLETED -> "正常完成";
        };
    }

    private static String truncate(String text) {
        if (text.length() <= MAX_REPORT_CHARS) {
            return text;
        }
        return "[" + text.length() + " 字符的报告已截断到 " + MAX_REPORT_CHARS
                + " 字符。如果需要被略去的部分，请让子 Agent 针对那一部分重新查一次]\n\n"
                + text.substring(0, MAX_REPORT_CHARS);
    }

    /**
     * 子 Agent 的事件监听器 —— 它<b>不输出任何东西</b>，只做统计。
     *
     * <p>子 Agent 的过程为什么不显示在终端上？两个理由：
     * <ol>
     *   <li>它的输出是给主 Agent 看的，"我来看看这个文件"这类话对用户是噪音</li>
     *   <li><b>并发安全</b>：多个子 Agent 同时跑时，各自的输出会交错成一团。
     *       只统计、不输出，就不存在这个问题</li>
     * </ol>
     * 想看过程的话，去 {@link SubAgentRecorder} 写出来的记录文件里翻 ——
     * 那里是完整的、按时间顺序的、不会和别人交错的。
     */
    private static final class SubAgentListener implements AgentListener {

        private final String label;
        private final long startedAt;
        private final SubAgentProgress progress;

        private final List<String> warnings = new ArrayList<>();
        private int toolCalls;

        /**
         * 自己数轮数，而不是用 {@code AgentResult.rounds()}。
         *
         * <p>因为进度要在<b>每一轮结束时</b>就报出去，而 {@code AgentResult}
         * 要等循环整个跑完才拿得到。<b>同一个事实在两个时间点被需要，
         * 早的那个必须自己数。</b>
         *
         * <p>（两个计数不会不一致：它们都由同一个 {@code onRoundEnd} 事件驱动。）
         */
        private int rounds;

        /** 模型说过的最后一句有内容的话 —— 见 {@link #onTextDelta} 的说明 */
        private String lastModelText;

        SubAgentListener(String label, long startedAt, SubAgentProgress progress) {
            this.label = label;
            this.startedAt = startedAt;
            this.progress = progress;
        }

        /**
         * 一轮跑完 —— 从第二轮起报一次进度（R6-P3-3）。
         *
         * <p><b>为什么跳过第一轮？</b> 因为第一轮结束时报进度没有任何信息量：
         * 此刻子 Agent 才刚证明"自己需要不止一轮"，用户也还停在
         * "我刚发出请求"的心理预期里。而在那之后，每一轮都是一个<b>真实的推进信号</b>。
         *
         * <p>换句话说，跳过第一轮自动实现了"短任务不打扰"：
         * <ul>
         *   <li>一轮就答完的子 Agent：<b>一行进度都不打</b>（那是最常见的快路径）</li>
         *   <li>跑三轮的：两行进度</li>
         *   <li>跑八轮的：七行进度 —— 而这正是一个需要它的任务</li>
         * </ul>
         *
         * <p><b>我最初的设计是"跑够 5 秒才报"</b>，理由是"用秒数更贴近
         * 用户开始焦虑的时刻"。改成数轮数的原因有两个：
         * ① 秒数需要一个魔数，而 5 秒和 8 秒同样说不清谁对；
         * ② 更要命的是它<b>没法快速测试</b> —— 验证"跑够 5 秒会报"
         * 就得让测试真的等 5 秒，而"第二轮起上报"用三轮的假子 Agent 就能验完。
         * <b>一个需要等 5 秒才能证明的规则，会在几个月后被人删掉。</b>
         *
         * <p>已知的边界：如果第一轮本身极慢（一轮里读进一个巨大的文件），
         * 那段时间仍然静默。这比"每一轮都可能静默"好得多，而彻底解决它
         * 需要定时器 —— 收益不抵复杂度。
         *
         * <p>这里<b>不做任何输出</b>，只是把数字交给出口。原因见
         * {@code SubAgentProgress} 的类注释：并发下多个子 Agent 会同时报，
         * 而"谁负责串行化输出"应该是界面层的事，不是这里的事。
         */
        @Override
        public void onRoundEnd() {
            rounds++;
            if (rounds > 1) {
                progress.report(label, rounds, toolCalls,
                        System.currentTimeMillis() - startedAt);
            }
        }

        @Override
        public void onToolResult(ToolResult result) {
            toolCalls++;
        }

        /**
         * 记下模型说过的最后一句有内容的话。
         *
         * <p><b>【为什么不能去翻历史】</b>（第七轮审查发现）
         *
         * <p>原先的写法是从 {@code Conversation} 末尾往回找最后一条有内容的
         * assistant 消息。看起来等价，其实<b>永远找错</b> ——
         * 因为 {@code AgentLoop} 在每一种非正常结束之前，都会先补一条
         * <b>合成的收尾消息</b>：
         *
         * <pre>
         *   MAX_ROUNDS        → conversation.addAssistant("[达到轮数上限] …")
         *   LOOP_DETECTED     → conversation.addAssistant("[循环已中断] …")
         *   CONTEXT_EXHAUSTED → conversation.addAssistant("[循环已中断] …")
         * </pre>
         *
         * <p>而"非正常结束"恰恰是唯一会用到这条兜底文本的场合。
         * 两个事实一叠加，结果是：<b>报告正文里只剩下那句停止通告，
         * 子 Agent 前几轮的真实发现一条都带不回来。</b>
         * 而报告里同时写着"未正常结束"—— 主 Agent 于是知道
         * "这份报告不完整"，却不知道任何<b>已经查到的</b>东西。
         *
         * <p>改用监听器自己记：{@code onTextDelta} 每次都能拿到模型这一轮
         * 说的话（非流式路径会把整段一次性送过来），取最后一段非空的即可。
         * <b>它绕开了"历史里混着程序生成的文本"这个问题，
         * 而不是去猜哪条是合成的。</b>
         */
        @Override
        public void onTextDelta(String delta) {
            if (delta != null && !delta.isBlank()) {
                lastModelText = delta;
            }
        }

        @Override
        public void onWarning(String message) {
            warnings.add(message);
        }

        String lastModelText() {
            return lastModelText == null ? "" : lastModelText;
        }
    }
}
