package com.clicoding.cli.command;

import com.clicoding.cli.Repl;
import com.clicoding.memory.*;
import java.io.IOException;

/** 用户显式管理项目记忆，变更完成后清除当前参考层，下一轮按最新快照重新检索。 */
public final class MemoryCommand implements Command {
    private final MemoryService memory;
    public MemoryCommand(MemoryService memory) { this.memory = memory; }
    @Override public String name() { return "/memory"; }
    @Override public String description() { return "查看、检索、保存、更新和遗忘跨对话项目记忆"; }
    @Override public String usage() { return "/memory [status | list [偏移] | search <关键词> | get <key> | remember <JSON> | update <JSON> | forget <key>]"; }
    @Override public void execute(String args, Repl repl) {
        String[] parts = args.trim().split("\\s+", 2);
        String action = parts[0], value = parts.length == 2 ? parts[1] : "";
        try {
            if (action.isBlank() || action.equals("status")) {
                repl.out().info("长时记忆：" + (memory.enabled() ? "已启用 · 项目隔离" : "已关闭 · " + memory.disabledReason()));
                if (memory.enabled()) {
                    repl.out().info("条目数：" + memory.list().size() + " · 记录：" + memory.file());
                    repl.out().info("最近参考：" + memory.recalled());
                    if (memory.problem() != null) repl.out().warn(memory.problem());
                }
            } else if (action.equals("list")) {
                int offset = value.isBlank() ? 0 : Integer.parseInt(value);
                if (offset < 0 || offset > 500) throw new IllegalArgumentException("偏移必须为 0~500");
                var all = memory.list();
                for (var entry : all.stream().skip(offset).limit(20).toList())
                    repl.out().info(entry.key() + " · " + entry.kind() + " · r" + entry.revision() + (entry.pinned() ? " · 固定" : "") + " · " + entry.tags());
                repl.out().info("共 " + all.size() + " 条，本页最多 20 条；get 查看正文，list <偏移> 翻页");
            } else if (action.equals("get")) show(memory.get(value), repl);
            else if (action.equals("search")) {
                if (value.isBlank() || value.length() > 4096) throw new IllegalArgumentException("请输入不超过 4096 字符的关键词");
                var matches = memory.search(value, 10);
                if (matches.isEmpty()) repl.out().info("没有匹配的项目记忆");
                for (var match : matches) show(match.entry(), repl);
            } else if (action.equals("remember") || action.equals("update")) {
                var input = MemoryService.parse(value);
                var entry = action.equals("remember") ? memory.remember(input, "user") : memory.update(input, "user");
                repl.conversation().setReferenceContext("");
                repl.out().success("记忆已保存，下次相关任务及新对话会重新检索"); show(entry, repl);
            } else if (action.equals("forget")) {
                var entry = memory.get(value); memory.forget(value, entry.revision());
                repl.conversation().setReferenceContext("");
                repl.out().success("已遗忘：" + value + "。既有聊天及历史输出需另行清理；/clear 清空当前对话。");
            } else repl.out().warn("用法：" + usage());
        } catch (IOException | IllegalArgumentException e) { repl.out().error("记忆操作未完成：" + e.getMessage()); }
    }
    private static void show(MemoryEntry entry, Repl repl) {
        repl.out().info(entry.key() + " · " + entry.kind() + " · r" + entry.revision() + (entry.pinned() ? " · 固定" : ""));
        repl.out().reference(entry.content());
        repl.out().info("标签：" + entry.tags() + " · 来源：" + entry.source() + " / " + entry.sessionId() + " · 更新：" + entry.updatedAt());
    }
}
