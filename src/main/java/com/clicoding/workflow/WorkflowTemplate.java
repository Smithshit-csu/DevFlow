package com.clicoding.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.clicoding.tool.Workspace;
import java.io.IOException;
import java.util.*;
import java.util.regex.*;

/** 模板在 JSON 树的字符串值上替换参数，命令插值只接收受限 token，避免结构或 Shell 注入。 */
public final class WorkflowTemplate {
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([A-Za-z][A-Za-z0-9_]{0,31})}");
    private WorkflowTemplate() {}
    /** 参数类型决定允许出现的位置；defaultValue 缺失表示调用方必须提供。 */
    public record Parameter(String type, String defaultValue) {}
    /** 模板与运行记录分离，实例化后得到普通不可变计划，后续恢复不再重新替换。 */
    public record Definition(String name, Map<String, Parameter> parameters, JsonNode plan) {}

    public static PlanSpec instantiate(String json, Map<String, String> supplied, Workspace workspace) throws IOException {
        if (json.length() > PlanValidator.MAX_JSON_BYTES || supplied.size() > 16) throw new IOException("模板或参数超出限额");
        Definition definition = PlanValidator.JSON.readValue(json, Definition.class);
        if (definition == null || definition.name() == null || definition.name().isBlank() || definition.name().length() > 120
                || definition.parameters() == null || definition.parameters().size() > 16 || definition.plan() == null || !definition.plan().isObject())
            throw new IOException("模板结构无效");
        Map<String, String> values = new HashMap<>();
        for (String name : supplied.keySet()) if (!definition.parameters().containsKey(name)) throw new IOException("未知模板参数：" + name);
        for (var entry : definition.parameters().entrySet()) {
            String name = entry.getKey(); Parameter parameter = entry.getValue();
            if (!name.matches("[A-Za-z][A-Za-z0-9_]{0,31}") || parameter == null || parameter.type() == null
                    || !Set.of("text", "path", "token").contains(parameter.type())) throw new IOException("参数声明无效：" + name);
            String value = supplied.containsKey(name) ? supplied.get(name) : parameter.defaultValue();
            if (value == null || value.isBlank() || value.length() > 1000 || value.chars().anyMatch(c -> c < 32 || c == 127))
                throw new IOException("参数缺失或无效：" + name);
            if (parameter.type().equals("token") && !value.matches("[A-Za-z0-9][A-Za-z0-9_./-]{0,127}"))
                throw new IOException("命令 token 只允许字母、数字、下划线、点、斜杠和连字符：" + name);
            if (parameter.type().equals("path")) PlanValidator.path(value, workspace);
            values.put(name, value);
        }
        JsonNode expanded = replace(definition.plan(), "", definition.parameters(), values);
        return PlanValidator.parse(PlanValidator.JSON.writeValueAsString(expanded), workspace);
    }

    private static JsonNode replace(JsonNode node, String field, Map<String, Parameter> definitions, Map<String, String> values) throws IOException {
        if (node.isObject()) {
            ObjectNode result = PlanValidator.JSON.createObjectNode();
            var fields = node.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                if (entry.getKey().contains("${")) throw new IOException("禁止替换 JSON 字段名");
                result.set(entry.getKey(), replace(entry.getValue(), entry.getKey(), definitions, values));
            }
            return result;
        }
        if (node.isArray()) {
            ArrayNode result = PlanValidator.JSON.createArrayNode();
            for (JsonNode value : node) result.add(replace(value, field, definitions, values));
            return result;
        }
        if (!node.isTextual()) return node;
        Matcher matcher = VARIABLE.matcher(node.textValue());
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            if (!values.containsKey(name)) throw new IOException("未声明模板参数：" + name);
            if (field.equals("command") && !definitions.get(name).type().equals("token"))
                throw new IOException("命令字段仅允许 token 类型参数：" + name);
            matcher.appendReplacement(result, Matcher.quoteReplacement(values.get(name)));
        }
        matcher.appendTail(result);
        if (result.indexOf("${") >= 0) throw new IOException("模板包含未解析或嵌套参数");
        return TextNode.valueOf(result.toString());
    }
}
