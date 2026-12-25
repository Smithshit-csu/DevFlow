package com.clicoding.tool;

import java.util.List;

/**
 * "跑一个子 Agent" 的能力 —— 由 {@code agent} 包实现（Day 13）。
 *
 * <p><b>这个接口为什么存在？因为它要打断一个包级别的循环依赖。</b>
 *
 * <p>子 Agent 天然是"一个 Agent 在另一个 Agent 里跑"，所以
 * {@code TaskTool}（在 {@code tool} 包）需要 {@code AgentLoop} 和
 * {@code Conversation}（在 {@code agent} 包）。但 {@code agent} 包本来就已经
 * 依赖 {@code tool} 包了（{@code AgentLoop} 用 {@code ToolRegistry}）——
 * 直接引用的话，两个包就首尾相接地绕成一个环。
 *
 * <pre>
 *   直接引用（循环）：               依赖倒置（无环）：
 *   agent ⇄ tool                    agent ──▶ tool（用 ToolRegistry）
 *                                          └─▶ tool（实现 SubAgentRunner）✅
 *                                   tool  ──▶ tool.SubAgentRunner（接口）✅
 * </pre>
 *
 * <p>手法和 {@code LlmProvider}、{@code AgentListener}、{@code MessageSink}、
 * {@code PermissionPrompter} 完全一样 —— <b>这个项目里每一条反向依赖，
 * 都是靠"接口定在低层、实现放在高层"打破的。</b>
 * 数一数会发现它出现了五次：这不是巧合，而是分层的常规成本。
 *
 * <p><b>由此带来的一个额外好处</b>：{@code TaskTool} 可以脱离真实的 Agent
 * 循环做单元测试 —— 塞一个假的 {@code SubAgentRunner} 进去，
 * 就能验证"参数校验、模式选择、报告拼装"这些它自己的职责，
 * 不需要网络、也不需要真的跑一遍循环。这和 Day 5 用假 Provider 测
 * {@code AgentLoop} 是同一个手法。
 */
public interface SubAgentRunner {

    /**
     * 跑一个子 Agent 并等它结束。
     *
     * <p><b>同步阻塞，不是后台任务。</b> 这个选择没什么可犹豫的：
     * 工具的语义就是"调用并等待结果"，异步会让 Agent 循环的状态机
     * 复杂一大截（模型得学会问"那个任务好了吗"），
     * 而它换来的那点并行度，{@link #run} 的调用方
     * （{@code ToolRunner}）已经用另一种方式拿到了 ——
     * 模型可以在一轮里发出多个 {@code task} 调用，它们会并发跑。
     */
    Report run(Request request);

    /**
     * 一次子 Agent 任务的规格。
     *
     * @param description 任务简述（3-5 个词），用于界面展示和记录文件命名
     * @param prompt      完整任务说明 —— <b>子 Agent 看不到主对话的历史</b>，
     *                    所以它必须自包含：该交代的背景、约束、期望的输出格式，
     *                    全都要写在这里
     * @param tools       交给子 Agent 的工具子集。<b>由调用方决定</b>，
     *                    因为这个选择同时决定了两件事：子 Agent 能干什么，
     *                    以及这次调用能不能被并发调度（全是只读工具才行）
     * @param maxRounds   子 Agent 自己的轮数上限
     */
    record Request(String description, String prompt, List<Tool> tools, int maxRounds) {
        public Request {
            tools = tools == null ? List.of() : List.copyOf(tools);
        }
    }

    /**
     * 子 Agent 的汇报。
     *
     * <p><b>为什么除了 text 还要带上这些元信息？</b>
     * 因为它们回答的是不同的问题：{@code text} 是"它得出了什么结论"（给模型），
     * 而 {@code rounds / toolCalls / elapsedMillis} 是"它干了多少活"（给人）。
     * 后者会被拼成一行附注交给界面 —— 用户看到子 Agent 花了 12 秒、
     * 跑了 5 轮，才能判断"这个结论值不值得信"，
     * 也才能在它明显跑偏时（比如 1 轮就下结论）起疑心。
     *
     * @param success        子 Agent 是否正常跑完
     * @param text           给主 Agent 看的报告正文；失败时是错误说明
     * @param rounds         实际用掉的轮数
     * @param toolCalls      一共执行了多少次工具调用
     * @param elapsedMillis  总耗时
     * @param recordLocation 旁路记录的位置（供用户事后翻看）；没有记录时为 null
     */
    record Report(
            boolean success,
            String text,
            int rounds,
            int toolCalls,
            long elapsedMillis,
            String recordLocation
    ) {

        /** 子 Agent 还没跑起来就失败了（模型调用出错、参数不合法……） */
        public static Report failure(String message, long elapsedMillis) {
            return failure(message, elapsedMillis, null);
        }

        /**
         * 失败，但<b>记录文件已经建出来了</b>。
         *
         * <p>为什么要单独一个重载：记录是在跑循环<b>之前</b>就开的，
         * 所以"模型调用失败"这类中途夭折的情况下，
         * <b>文件里已经有前面几轮的真实过程</b> —— 而那正是出问题时
         * 唯一能回答"它到底查了什么"的东西。
         *
         * <p>（第七轮审查发现：原先失败路径一律把 location 置成 null，
         * 于是<b>最需要翻记录的时刻恰好提示不到</b>。）
         */
        public static Report failure(String message, long elapsedMillis, String recordLocation) {
            return new Report(false, message, 0, 0, elapsedMillis, recordLocation);
        }

        /** 一行给人看的统计，展示层直接用 */
        public String summary() {
            return rounds + " 轮 · " + toolCalls + " 次工具调用 · "
                    + String.format("%.1fs", elapsedMillis / 1000.0);
        }
    }
}
