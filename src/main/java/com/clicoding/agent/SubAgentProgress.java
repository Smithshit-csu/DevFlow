package com.clicoding.agent;

/**
 * 子 Agent 的进度出口 —— <b>让用户知道"它还在动"</b>（Day 13，第六轮审查 R6-P3-3）。
 *
 * <h3>为什么需要它</h3>
 *
 * <p>子 Agent 的输出是**不显示**的（见 {@code AgentSubAgentRunner.SubAgentListener}：
 * 并发时多股输出会交错成一团）。这个决定是对的，但它有一个直接的代价：
 * <b>从 {@code → task ...} 到 {@code ⤷ 子 Agent 已完成} 之间，终端完全静止。</b>
 *
 * <p>实测单个子 Agent 6 秒、两个并行 8 秒 —— 那还是"一次 glob 就能答完"的简单任务。
 * 真实场景里它要读十几个文件、跑七八轮，分钟级完全可能。**用户面对几分钟的
 * 静止画面，唯一的判断是"是不是卡死了"** —— 而他会做出的动作是 Ctrl+C。
 *
 * <h3>为什么是"每轮报一次"，而不是定时心跳</h3>
 *
 * <p>两种做法都能解决"静默"，但成本不同：
 *
 * <table border="1">
 *   <tr><th></th><th>定时心跳</th><th>每轮报告（本接口）</th></tr>
 *   <tr><td>额外线程</td><td>要起一个定时器</td><td><b>不需要</b></td></tr>
 *   <tr><td>生命周期</td><td>要保证异常路径下也能停掉</td><td>随循环自然结束</td></tr>
 *   <tr><td>信息含义</td><td>"N 秒过去了"</td><td><b>"又完成了一轮"</b></td></tr>
 * </table>
 *
 * <p>而且"一轮"恰好是模型思考一次的时间粒度 —— <b>它比秒数更能说明进展</b>：
 * "已经 3 轮了"和"已经 30 秒了"，前者才让人知道它真的在推进。
 *
 * <p>调用点就在 {@code AgentListener.onRoundEnd()}，那是循环天然的一个节拍，
 * 不需要新引入任何机制。
 *
 * <h3>为什么不做"原地刷新那一行"</h3>
 *
 * <p>更漂亮的做法是用 {@code \r} 在同一行上刷新（{@code ⠋ 运行中… 3 轮}）。
 * 不做的理由有三个，每一个都是真实的坑：
 * <ol>
 *   <li><b>多个子 Agent 并发时没有"那一行"可刷</b> —— 两条进度会互相覆盖，
 *       最后屏幕上只剩一个，而用户以为只跑了一个</li>
 *   <li>{@code \r} 在非终端环境下是垃圾字符 —— 输出重定向到文件时，
 *       整份日志会被回车符切得七零八落</li>
 *   <li>它要求 {@code Output} 知道"什么算一个可刷新的区域"，
 *       而那是个界面框架才该操心的事</li>
 * </ol>
 * 多打几行短文本的代价，比上面三条加起来小得多。
 *
 * <h3>什么时候报、什么时候不报</h3>
 *
 * <p>由调用方（{@code AgentSubAgentRunner.SubAgentListener}）决定，
 * 规则是"<b>从第二轮起，每轮结束报一次</b>"——
 * 一轮就答完的快路径完全不打扰，需要多轮的任务每一轮都有反馈。
 * 完整理由见那个方法的注释。
 */
@FunctionalInterface
public interface SubAgentProgress {

    /**
     * 报告一次进度。
     *
     * @param label         任务简述（来自 {@code task} 的 {@code description} 参数）。
     *                      多个子 Agent 并发时，它是对上号唯一的依据
     * @param rounds        已完成的轮数
     * @param toolCalls     累计工具调用次数
     * @param elapsedMillis 已耗时
     */
    void report(String label, int rounds, int toolCalls, long elapsedMillis);

    /**
     * 不报告。
     *
     * <p>单元测试、以及将来可能出现的"安静模式"都会用到它。
     * 用常量而不是每次 {@code new} 一个匿名类，理由和 {@code MessageSink.NONE} 一样 ——
     * 它会在每一轮结束时被引用。
     */
    SubAgentProgress NONE = (label, rounds, toolCalls, elapsedMillis) -> {
    };
}
