package com.clicoding.llm;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * 对话补全请求体，对应 OpenAI 兼容协议的 {@code POST /chat/completions}。
 *
 * <p>注意 {@code @JsonProperty("max_tokens")}：
 * Java 命名规范是驼峰（maxTokens），协议要求是下划线（max_tokens），
 * 注解负责这两者之间的翻译。这样业务代码里不需要到处记协议字段名。
 *
 * @param model       模型名，如 deepseek-chat / gpt-4o-mini
 * @param messages    完整对话历史（无状态协议，每次全量发送）
 * @param maxTokens   本次回复的最大 token 数，防止模型话痨烧钱
 * @param temperature 采样温度，0~2，越低越确定
 * @param stream      是否流式返回
 * @param streamOptions 流式专属选项；非流式时必须为 null，靠 {@code @JsonInclude} 把它从 JSON 里去掉
 * @param tools       可用工具清单。为空时整个字段不出现在 JSON 里 ——
 *                    这是刻意的：不带工具的请求体更小，且部分服务端见到 tools 字段
 *                    会强制走某些代码路径，无谓地增加延迟
 */
public record ChatRequest(
        String model,
        List<ChatMessage> messages,
        @JsonProperty("max_tokens") int maxTokens,
        double temperature,
        boolean stream,
        @JsonProperty("stream_options")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        StreamOptions streamOptions,
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        List<ToolDefinition> tools
) {

    /**
     * 流式请求的附加选项。
     *
     * <p>默认情况下，流式响应<b>不会</b>返回 usage（token 用量）字段 ——
     * 因为用量要等整段生成完才知道，而流式的意义就是"不等"。
     * 显式打开 {@code include_usage} 后，服务端会在最后额外发一个
     * choices 为空、只带 usage 的数据块。
     */
    public record StreamOptions(@JsonProperty("include_usage") boolean includeUsage) {

        public static final StreamOptions INCLUDE_USAGE = new StreamOptions(true);
    }

    /**
     * 统一构造入口：自动决定要不要带 stream_options。
     *
     * <p>把"流式才需要 stream_options"这条规则收在工厂方法里，
     * 调用方就不用记这个协议细节了。
     */
    public static ChatRequest of(String model, List<ChatMessage> messages,
                                 int maxTokens, double temperature, boolean stream,
                                 List<ToolDefinition> tools) {
        return new ChatRequest(model, messages, maxTokens, temperature, stream,
                stream ? StreamOptions.INCLUDE_USAGE : null,
                (tools == null || tools.isEmpty()) ? null : List.copyOf(tools));
    }

    /** 不带工具的便捷重载（Day 1-3 的调用点无需改动） */
    public static ChatRequest of(String model, List<ChatMessage> messages,
                                 int maxTokens, double temperature, boolean stream) {
        return of(model, messages, maxTokens, temperature, stream, null);
    }
}
