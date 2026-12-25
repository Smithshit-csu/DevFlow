package com.clicoding.cli.command;

import com.clicoding.cli.Repl;

/**
 * {@code /context} —— 查看上下文占用情况（含结构体检）。
 *
 * <p>体检（{@code conversation.validate()}）的价值在于把<b>隐性问题显性化</b>：
 * 上下文被破坏的症状是"模型突然变笨"，而不是报错。
 */
public final class ContextCommand implements Command {

    @Override
    public String name() {
        return "/context";
    }

    @Override
    public String description() {
        return "查看上下文占用情况";
    }

    @Override
    public void execute(String args, Repl repl) {
        repl.out().context(repl.conversation(), repl.systemPrompt());
    }
}
