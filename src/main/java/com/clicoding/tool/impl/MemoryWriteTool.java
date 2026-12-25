package com.clicoding.tool.impl;

import com.clicoding.memory.*;
import com.clicoding.tool.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;

/** 经权限和 Hook 保存或遗忘项目记忆，既有条目必须先读取修订号，不能静默覆盖。 */
public final class MemoryWriteTool implements Tool {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final MemoryService memory;
    public MemoryWriteTool(MemoryService memory) { this.memory = memory; }
    @Override public String name() { return "save_memory"; }
    @Override public String description() {
        return "保存可跨对话复用的项目事实、偏好、决策和踩坑。用户要求记住时使用；不要把未验证猜测或整段日志当成事实。"
                + "action=remember 新增，update 更新，forget 遗忘。更新/遗忘必须先用 search_memory.get 读取 revision。"
                + "content 最多 2000 字符；pinned=true 表示每次任务可优先参考，最多自动带入两个固定条目。";
    }
    @Override public Map<String, Object> parameterSchema() {
        Map<String, Object> base = JsonSchema.object().enumOf("action", "默认 remember", List.of("remember", "update", "forget"))
                .string("key", "稳定标识，例如 build.test，最多 64 字符", true)
                .enumOf("kind", "类型，默认 fact", List.of("preference", "fact", "decision", "pitfall"))
                .string("content", "记忆正文，不超过 2000 字符；remember 必填")
                .bool("pinned", "固定参考条目，默认 false").integer("revision", "update/forget 必须提供当前修订号").build();
        var schema = new LinkedHashMap<>(base);
        @SuppressWarnings("unchecked") var properties = new LinkedHashMap<>((Map<String, Object>) base.get("properties"));
        properties.put("tags", Map.of("type", "array", "items", Map.of("type", "string"), "maxItems", 8,
                "description", "检索标签，最多 8 个，每个不超过 32 字符"));
        schema.put("properties", properties);
        return schema;
    }
    @Override public String describeAction(Map<String, Object> args) {
        return "项目长时记忆 · " + JsonArgs.str(args, "action", "remember") + " · " + JsonArgs.str(args, "key", "")
                + (args.get("content") == null ? "" : "\n" + args.get("content"));
    }
    @Override public ToolResult execute(Map<String, Object> args) throws Exception {
        String action = JsonArgs.str(args, "action", "remember");
        Map<String, Object> payload = new LinkedHashMap<>(args); payload.remove("action");
        var input = MemoryService.input(payload);
        return switch (action) {
            case "remember" -> ToolResult.ok(JSON.writeValueAsString(memory.remember(input, "agent")));
            case "update" -> ToolResult.ok(JSON.writeValueAsString(memory.update(input, "agent")));
            case "forget" -> {
                if (input.revision() == null || input.revision() < 1) throw new IllegalArgumentException("forget 必须提供当前 revision");
                memory.forget(input.key(), input.revision());
                yield ToolResult.ok("已遗忘项目记忆：" + input.key() + "；既有聊天记录需另行清理。");
            }
            default -> throw new IllegalArgumentException("不支持的记忆写入动作");
        };
    }
}
