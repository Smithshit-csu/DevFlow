package com.clicoding.cli.command;

import com.clicoding.cli.Repl;

/** 展开终端预览中收起的工具结果，不会再次调用工具或模型。 */
public final class DetailsCommand implements Command {
    @Override public String name() { return "/details"; }
    @Override public String usage() { return "/details [编号]"; }
    @Override public String description() { return "查看最近工具结果的完整内容（最近 20 项）"; }
    @Override public void execute(String args, Repl repl) { repl.out().toolDetails(args); }
}
