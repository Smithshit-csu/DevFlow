package com.clicoding.cli.command;

import com.clicoding.cli.Repl;

/**
 * {@code /config} —— 查看当前配置（apiKey 已打码）。
 *
 * <p>实现委托给 {@code Repl.printConfig()}：它要顺带显示会话文件位置、
 * 上下文窗口、历史条数这些"只有 Repl 才知道此刻值"的东西。
 */
public final class ConfigCommand implements Command {

    @Override
    public String name() {
        return "/config";
    }

    @Override
    public String description() {
        return "查看当前配置";
    }

    @Override
    public void execute(String args, Repl repl) {
        repl.printConfig();
    }
}
