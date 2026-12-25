package com.clicoding.agent;

import com.clicoding.llm.ToolCall;
import com.clicoding.tool.ToolResult;

/**
 * Agent 循环的事件监听器。
 *
 * <p><b>为什么要有这层接口，而不是让 AgentLoop 直接调 {@code Output}？</b>
 *
 * <p>因为分层。<b>Agent 循环是纯逻辑，不该知道"终端长什么样"</b>。
 * 如果 AgentLoop 直接依赖 Output（在 cli 包里），就产生了
 * {@code agent → cli} 的反向依赖 —— 将来想做 Web 界面、想在测试里跑循环，
 * 都会被这层依赖卡住。
 *
 * <p>加上这个接口后，依赖方向变成：
 * <pre>
 *   Repl(实现监听器) ──▶ AgentLoop ──▶ AgentListener(接口)
 *        ▲                                    │
 *        └──────────── 回调 ───────────────────┘
 * </pre>
 * AgentLoop 只认接口，具体怎么展示是调用方的事。这就是<b>依赖倒置</b>
 * 在"输出"这个维度上的又一次应用 —— 和 {@code LlmProvider} 是同一个套路。
 *
 * <p><b>所有方法都有空实现，这是刻意的。</b>
 * 调用方通常只关心其中两三个事件，强制实现全部方法会写一堆空方法。
 * 这是<b>观察者模式</b>的标准做法，JDK 里 {@code MouseAdapter}、
 * {@code WindowAdapter} 就是同一个思路（用抽象类是因为 Java 8 之前没有 default 方法）。
 *
 * <p><b>面试延伸</b>：为什么用 default 方法而不是抽象适配器类？
 * 因为 Java 只能单继承 —— 用抽象类会占掉调用方唯一的继承位，
 * 而接口不占。这正是 JDK 8 引入 default 方法要解决的核心痛点之一。
 */
public interface AgentListener {

    /**
     * 一轮循环开始（即将调用模型）。
     *
     * @param round    当前轮次，从 1 开始
     * @param maxRounds 轮数上限，供界面展示 "3 / 10"
     */
    default void onRoundStart(int round, int maxRounds) {
    }

    /** 一轮循环结束（模型已响应、工具已执行完毕） */
    default void onRoundEnd() {
    }

    /**
     * 收到一段模型生成的文本增量。
     *
     * <p>注意：无论是流式还是非流式，走的都是这一个回调 ——
     * 非流式时一次性把完整内容送过来。这样监听方不需要为两种模式写两套逻辑。
     */
    default void onTextDelta(String delta) {
    }

    /** 即将执行一次工具调用 */
    default void onToolCall(ToolCall call) {
    }

    /** 工具执行完毕 */
    default void onToolResult(ToolResult result) {
    }

    /** 循环过程中的提示信息（接近预算上限、检测到重复调用等） */
    default void onWarning(String message) {
    }

    /**
     * 历史被压缩了（Day 11）。
     *
     * <p><b>压缩是有损操作，必须让用户知道它发生了。</b>
     * 否则他会困惑"模型怎么突然忘了刚才说的" —— 而这背后其实是历史被压掉了。
     * 用户有权知道"我的对话被动了、动了多少"。
     *
     * <p>注意它和 {@code onWarning} 的区别：warning 说的是"有事需要注意"，
     * 而这个是"我刚做了一件事"。分开是因为它们的语义不同 ——
     * 压缩是<b>正常运作</b>，不是异常情况，用警告的口气说它是不准确的。
     */
    default void onCompact(CompactResult result) {
    }
}
