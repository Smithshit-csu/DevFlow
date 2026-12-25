package com.clicoding.trace;

import com.clicoding.llm.*;
import java.util.*;
import java.util.function.Supplier;
import java.util.function.ToLongBiFunction;

/** Provider 装饰器在同一轨迹中计量主模型、子 Agent 与摘要请求，不记录提示词正文。 */
public final class TracingProvider implements LlmProvider {
    private final LlmProvider delegate;
    private final ToLongBiFunction<List<ChatMessage>, List<ToolDefinition>> estimatePrompt;

    public TracingProvider(LlmProvider delegate) { this(delegate, null); }

    public TracingProvider(LlmProvider delegate,
                           ToLongBiFunction<List<ChatMessage>, List<ToolDefinition>> estimatePrompt) {
        this.delegate = delegate;
        this.estimatePrompt = estimatePrompt;
    }

    private ChatResponse call(String operation, List<ChatMessage> messages, List<ToolDefinition> tools,
                              Supplier<ChatResponse> action) {
        try (var span = Trace.span("llm", Map.of("model", modelName(), "operation", operation))) {
            Map<String,Object> values = new LinkedHashMap<>();
            if (estimatePrompt != null) {
                values.put("estimatedPromptTokens", estimatePrompt.applyAsLong(messages, tools));
                span.finish("error", values);
            }
            ChatResponse response = action.get();
            var usage = response.usage();
            boolean known = usage != null && !usage.equals(ChatResponse.Usage.EMPTY);
            values.put("usageKnown", known);
            if (known) { values.put("promptTokens", usage.promptTokens()); values.put("completionTokens", usage.completionTokens()); }
            values.put("finishReason", response.finishReason() == null ? "unknown" : response.finishReason());
            span.finish(response.isIncomplete() || response.isTruncated() ? "incomplete" : "ok", values);
            return response;
        }
    }
    @Override public ChatResponse chat(List<ChatMessage> m, List<ToolDefinition> t) { return call("chat", m, t, () -> delegate.chat(m,t)); }
    @Override public ChatResponse chat(List<ChatMessage> m, List<ToolDefinition> t, int max) { return call("bounded-chat", m, t, () -> delegate.chat(m,t,max)); }
    @Override public ChatResponse chatStream(List<ChatMessage> m, List<ToolDefinition> t, StreamCallback c) { return call("stream", m, t, () -> delegate.chatStream(m,t,c)); }
    @Override public int maxOutputTokens() { return delegate.maxOutputTokens(); }
    @Override public String modelName() { return delegate.modelName(); }
    @Override public String providerName() { return delegate.providerName(); }
    @Override public void close() { delegate.close(); }
}
