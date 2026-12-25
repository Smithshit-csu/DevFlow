package com.clicoding.llm;

import java.util.List;

/**
 * 大模型服务提供方抽象。
 *
 * <p><b>这是整个项目最重要的架构决策之一。</b>
 *
 * <p>如果没有这层接口，Agent 循环里会直接写满某家厂商的 HTTP 细节，
 * 换模型就要改核心逻辑。有了它：
 * <pre>
 *   AgentLoop  ──依赖──▶  LlmProvider（接口）
 *                              ▲
 *                              │实现
 *              ┌───────────────┴───────────────┐
 *     OpenAiCompatibleProvider          (未来的) AnthropicProvider
 * </pre>
 *
 * <p>这就是<b>依赖倒置原则（DIP）</b>：高层模块（Agent 循环）不依赖低层模块（具体 HTTP 实现），
 * 两者都依赖抽象。好处是核心逻辑可以脱离网络做单元测试（塞一个假 Provider 即可）。
 *
 * <p>同时也是<b>适配器模式（Adapter Pattern）</b>：把各家不同的 HTTP 协议
 * 适配成统一的 Java 方法调用。
 *
 * <p><b>面试常问：接口和抽象类怎么选？</b>
 * 这里选接口，因为：① 一个类可以实现多个接口，但只能继承一个抽象类，
 * 接口给实现方留了更多余地；② 接口没有状态，天然适合定义"能力契约"；
 * ③ 未来如果用 sealed interface 还能配合模式匹配做穷尽性检查。
 */
public interface LlmProvider extends AutoCloseable {

    /**
     * 发起一次非流式对话补全，并声明本次可用的工具。
     *
     * <p><b>注意参数里的 {@code tools}</b>：模型并不是"天生知道"有哪些工具，
     * 而是每次请求时由我们告诉它的。所以工具集的改变（比如权限模式变化导致
     * 可用工具减少）会立刻反映到下一次请求里，不需要任何"重新加载"。
     *
     * @param messages 完整对话历史（协议无状态，必须全量传入）
     * @param tools    本次请求可用的工具清单；传空列表表示纯聊天
     * @return 模型的回复
     * @throws LlmException 网络故障、鉴权失败、限流等
     */
    ChatResponse chat(List<ChatMessage> messages, List<ToolDefinition> tools);

    /** 带独立回复上限的调用；旧 Provider 保持兼容，调用方仍须验证实际响应。 */
    default ChatResponse chat(List<ChatMessage> messages, List<ToolDefinition> tools, int maxTokens) {
        return chat(messages, tools);
    }

    /** 单次回复预留；0 表示旧适配器未声明，不能视作精确成本。 */
    default int maxOutputTokens() { return 0; }


    /**
     * 不带工具的对话补全。
     *
     * <p><b>这是接口演化的第二种手法</b>（第一种见下面 chatStream 的注释）：
     * 不改老方法的签名，而是<b>新增</b>一个能力更强的方法，
     * 把老方法降级为 default 委托。这样：
     * <ul>
     *   <li>老调用点一行不用改，且语义完全不变</li>
     *   <li>新功能通过新方法暴露，职责清晰，不会让所有调用方都被迫传一个空列表</li>
     * </ul>
     *
     * <p>对比"直接给老方法加参数"：那会让所有调用点都编译失败，
     * 而且对于不需要工具的场景，多传一个 {@code List.of()} 是纯粹的噪音。
     *
     * <p><b>面试可以延伸</b>：JDK 里 {@code List.of()} 与 {@code Arrays.asList()} 并存、
     * {@code String.repeat()} 而不是改 {@code String} 构造函数，都是同一思路 ——
     * <b>已发布的 API 是契约，只能加不能改</b>。
     */
    default ChatResponse chat(List<ChatMessage> messages) {
        return chat(messages, List.of());
    }

    /**
     * 发起一次流式对话补全：模型每生成一段文本就回调一次。
     *
     * <p><b>为什么方法带 default 实现？</b>
     * 这是接口演化的关键技巧。如果直接加抽象方法，
     * 所有已有实现类都会编译失败。而给一个"降级实现"——
     * 调用非流式接口，拿到完整结果后一次性回调 ——
     * 老的实现类不用改一行代码就能继续工作，只是没有流式效果。
     *
     * <p>这正是 JDK 8 引入 {@code default} 方法的初衷：
     * {@code Collection.stream()}、{@code Map.getOrDefault()} 都是这么加的，
     * 否则全世界的集合实现类都要重写。
     *
     * <p>子类可以覆盖它来提供真正的流式能力。
     *
     * @param messages 完整对话历史
     * @param tools    本次请求可用的工具清单
     * @param callback 每收到一段增量文本就调用一次
     * @return 聚合后的完整响应（等同于把所有增量拼起来）
     */
    default ChatResponse chatStream(List<ChatMessage> messages, List<ToolDefinition> tools,
                                    StreamCallback callback) {
        ChatResponse response = chat(messages, tools);
        // 注意：只回调文本。工具调用是结构化的分片数据，一次性给完整结果更安全 ——
        // 见 OpenAiCompatibleProvider 里对 tool_calls 分片的处理
        callback.onToken(response.contentOrEmpty());
        return response;
    }

    /** 不带工具的流式对话（便捷重载） */
    default ChatResponse chatStream(List<ChatMessage> messages, StreamCallback callback) {
        return chatStream(messages, List.of(), callback);
    }

    /** 提供方名称，用于日志与界面展示，如 "openai-compatible" */
    String providerName();

    /** 当前使用的模型名，用于日志与界面展示 */
    String modelName();

    /**
     * 释放底层资源（连接池等）。
     *
     * <p>{@link AutoCloseable} 的 close 声明了 throws Exception，
     * 这里用 default 方法收窄为不抛异常 —— 子类实现起来更轻松，
     * 也符合"关闭失败不应该影响主流程"的工程直觉。
     */
    @Override
    default void close() {
        // 默认无需释放资源
    }
}
