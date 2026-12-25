package com.clicoding.eval;

import com.clicoding.llm.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 离线流程回放模型，结果必须标记 scripted，不能充当真实模型能力评测。 */
public final class ScriptedProvider implements LlmProvider {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([a-zA-Z][a-zA-Z0-9_]{0,31})}");
    private final JsonNode script;
    private final boolean templates;
    private final Map<String, String> variables = new HashMap<>();
    private int index;
    public ScriptedProvider(JsonNode script) {
        this(script, false);
    }

    private ScriptedProvider(JsonNode script, boolean templates) {
        if (script == null || !script.isArray() || script.isEmpty()) throw new IllegalArgumentException("离线任务缺少 script");
        this.script = script;
        this.templates = templates;
    }

    /** 对照脚本可分别选择两条路径，旧清单继续使用通用 script。 */
    public static ScriptedProvider forTask(JsonNode task, boolean artifacts) {
        JsonNode variants = task.path("scripts");
        JsonNode script = variants.path(artifacts ? "artifacts-on" : "artifacts-off");
        return script.isMissingNode() ? new ScriptedProvider(task.path("script")) : new ScriptedProvider(script, true);
    }

    @Override public ChatResponse chat(List<ChatMessage> messages, List<ToolDefinition> tools) {
        if (index >= script.size()) throw new LlmException("离线响应脚本已用尽");
        JsonNode step = script.get(index++);
        if (step.has("expectToolContains")) {
            String expected = step.path("expectToolContains").asText();
            if (expected.isEmpty() || expected.length() > 1000 || messages.isEmpty() || messages.getLast().role() != Role.TOOL
                    || !messages.getLast().content().contains(expected)) throw new LlmException("上一条工具结果不符合回放预期");
        }
        if (templates) capture(step.path("capture"), messages);
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode call : step.path("toolCalls")) {
            JsonNode value = call.path("arguments");
            String arguments = value.isTextual() ? value.asText() : value.toString();
            calls.add(new ToolCall("replay_" + index + "_" + calls.size(), call.path("name").asText(),
                    templates ? substitute(arguments) : arguments));
        }
        return new ChatResponse(step.path("content").asText(""), calls.isEmpty() ? "stop" : "tool_calls", null, calls);
    }

    private void capture(JsonNode fields, List<ChatMessage> messages) {
        if (fields.isMissingNode()) return;
        if (!fields.isObject() || messages.isEmpty() || messages.getLast().role() != Role.TOOL) {
            throw new LlmException("离线脚本需要从上一条工具结果提取证据");
        }
        String content = messages.getLast().content();
        fields.fields().forEachRemaining(field -> {
            String key = field.getValue().asText();
            if (!key.matches("[a-zA-Z][a-zA-Z0-9_]{0,63}")) throw new LlmException("无效的证据字段名");
            // 只捕获有限的标识符、整数等简单值，避免把任意工具正文拼进 JSON 参数。
            Matcher matcher = Pattern.compile("(?<![\\w-])" + Pattern.quote(key)
                    + "=([A-Za-z0-9_.-]{1,128})(?![A-Za-z0-9_.-])").matcher(content);
            if (!matcher.find()) throw new LlmException("工具结果缺少证据字段 " + key);
            String value = matcher.group(1);
            while (matcher.find()) {
                if (!value.equals(matcher.group(1))) throw new LlmException("工具证据有歧义：" + key);
            }
            variables.put(field.getKey(), value);
        });
    }

    private String substitute(String arguments) {
        return PLACEHOLDER.matcher(arguments).replaceAll(match -> {
            String value = variables.get(match.group(1));
            if (value == null) throw new LlmException("离线脚本缺少变量 " + match.group(1));
            return Matcher.quoteReplacement(value);
        });
    }
    @Override public String modelName() { return "scripted-offline"; }
    public int remaining() { return script.size() - index; }
    @Override public String providerName() { return "scripted"; }
}
