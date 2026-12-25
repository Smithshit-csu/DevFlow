package com.clicoding.cli.command;

import com.clicoding.cli.Repl;

/**
 * {@code /tools} —— 查看已注册的工具。
 *
 * <p>和 {@code /help} 是同一类命令：<b>展示"我现在有什么能力"</b>。
 * 排查"模型为什么不干某件事"时，第一个要看的就是这里 ——
 * Day 13 的结论：Agent 的能力边界就是工具表。
 */
public final class ToolsCommand implements Command {

    @Override
    public String name() {
        return "/tools";
    }

    @Override
    public String description() {
        return "查看已注册的工具";
    }

    @Override
    public void execute(String args, Repl repl) {
        repl.out().tools(repl.tools().all());
    }
}
