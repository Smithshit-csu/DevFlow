package com.clicoding.cli.command;

import com.clicoding.cli.Repl;

/**
 * {@code /resume [序号或id]} —— 恢复某个历史会话。
 *
 * <p>不带参数时会列出历史让用户挑（交互式），带参数则直接切换。
 * 交互与"先建新会话、成功了才关旧的"那套顺序都在 {@code Repl.handleResume} 里，
 * 本类只是入口 —— 理由见 {@link SessionsCommand}。
 */
public final class ResumeCommand implements Command {

    @Override
    public String name() {
        return "/resume";
    }

    @Override
    public String usage() {
        return "/resume [序号或id]";
    }

    @Override
    public String description() {
        return "恢复某个历史会话";
    }

    @Override
    public void execute(String args, Repl repl) {
        repl.handleResume(args);
    }
}
