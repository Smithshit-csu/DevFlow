package com.clicoding.cli.command;

import com.clicoding.cli.Repl;

/**
 * {@code /help} —— 显示可用命令。
 *
 * <p><b>它是"命令模式"收益的第一个兑现点</b>：帮助内容不再硬编码在
 * {@code Output} 里，而是遍历注册表汇总 —— 注册了什么就显示什么，
 * 包括运行时才加进来的技能命令。<b>帮助页和真实能力结构上不可能再脱节。</b>
 */
public final class HelpCommand implements Command {

    private final CommandRegistry registry;

    public HelpCommand(CommandRegistry registry) {
        this.registry = registry;
    }

    @Override
    public String name() {
        return "/help";
    }

    @Override
    public String description() {
        return "显示本帮助";
    }

    @Override
    public void execute(String args, Repl repl) {
        repl.out().help(registry.helpLines());
    }
}
