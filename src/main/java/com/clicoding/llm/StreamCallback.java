package com.clicoding.llm;

/**
 * 流式响应的增量回调。
 *
 * <p>模型生成回复时是一个 token 一个 token 往外吐的，
 * 这个接口就是"每吐出一个片段，通知你一次"的钩子。
 *
 * <p><b>为什么用回调而不是返回一个 Stream？</b>
 * 两种设计各有取舍：
 * <ul>
 *   <li><b>回调（本项目）</b>：实现简单，调用方无需处理流的生命周期；
 *       缺点是"推送"模型，调用方无法控制节奏（无法做背压）</li>
 *   <li><b>返回 {@code Stream<String>}</b>：调用方用 {@code for} 循环拉取，
 *       天然支持背压和短路（比如用户想中断就直接 break）；
 *       缺点是要正确关闭流，否则连接泄漏</li>
 * </ul>
 * Agent 场景下输出量不大且总要全部消费，回调更直接。
 * 如果将来要做"用户按 Esc 中断生成"，就该换成拉取模型 —— 那时再重构。
 *
 * <p>标注 {@link FunctionalInterface} 后可以用 Lambda 或方法引用传入：
 * <pre>{@code provider.chatStream(messages, out::assistantChunk)}</pre>
 *
 * <p>注意它只声明了一个抽象方法，将来要增加"工具调用增量"之类的回调时，
 * 应该加 {@code default} 方法而不是新抽象方法 —— 否则会破坏已有 Lambda 的兼容性。
 */
@FunctionalInterface
public interface StreamCallback {

    /**
     * 收到一段增量文本。
     *
     * @param delta 本次新增的文本片段。可能是一个字、一个词，甚至一个空串，
     *              <b>不要假设它的边界</b> —— 直接追加到输出即可
     */
    void onToken(String delta);
}
