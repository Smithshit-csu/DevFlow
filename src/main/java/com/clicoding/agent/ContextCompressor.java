package com.clicoding.agent;

import com.clicoding.llm.ChatMessage;

import java.util.List;

/**
 * 上下文压缩器 —— 把一段过长的历史压成更短的形式。
 *
 * <p><b>为什么要有这层抽象？</b>
 *
 * <p>因为"怎么生成摘要"这件事有两种做法，各自的适用场景完全不同：
 *
 * <table border="1">
 *   <tr><th></th><th>{@link LlmCompressor}</th><th>{@link RuleBasedCompressor}</th></tr>
 *   <tr><td>摘要质量</td><td><b>高</b> —— 模型真的理解了内容</td><td>一般 —— 只记"发生了什么"</td></tr>
 *   <tr><td>代价</td><td>一次 API 调用（要花钱、要等）</td><td><b>零</b> —— 纯字符串处理</td></tr>
 *   <tr><td>可靠性</td><td>会失败（网络、限流、余额）</td><td><b>不会失败</b></td></tr>
 *   <tr><td>确定性</td><td>同样输入可能不同输出</td><td>同样输入必然同样输出</td></tr>
 * </table>
 *
 * <p>两种都需要，所以要把"用哪种"从调用方（{@code AgentLoop} / {@code Conversation}）
 * 里抽出来 —— <b>调用方只该关心"把历史压短"，不该关心"谁来写这段摘要"。</b>
 * 这就是依赖倒置在"压缩"这个维度上的又一次应用，
 * 和 {@code LlmProvider}、{@code AgentListener}、{@code MessageSink} 是同一个套路。
 *
 * <p>它带来的直接好处是<b>可配置</b>：处理不敏感内容、想要更好的摘要质量，
 * 就用模型版；想省钱、或者在离线环境里，就用规则版。
 * 而从 {@code AgentLoop} 的视角看，两者没有区别。
 *
 * <p><b>实现约定：compress 不应该抛异常。</b>
 * 它跑在"上下文已经快满了"这个最紧张的时刻，抛出去会把整个循环带崩。
 * 压不动就返回 {@link CompactResult#none}，出了问题就自己降级 ——
 * <b>把失败处理收在实现内部，而不是推给每一个调用方。</b>
 */
public interface ContextCompressor {

    /**
     * 压缩一段历史。
     *
     * @param messages   完整消息列表（含开头的 system）
     * @param keepBudget 保留区允许占用的 token 预算
     * @return 压缩结果；{@link CompactResult#changed()} 为 false 表示没压成
     */
    CompactResult compress(List<ChatMessage> messages, int keepBudget);

    /**
     * 这种方式的名字，用于界面展示与日志。
     *
     * <p>用户有权知道"这次的摘要是模型写的还是规则拼的" ——
     * 因为两者的质量差距很明显，而"为什么这次压缩后模型变笨了"
     * 是个合理的疑问。
     */
    String name();
}
