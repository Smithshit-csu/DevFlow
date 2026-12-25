package com.clicoding.cli.command;

import com.clicoding.cli.Repl;

/**
 * {@code /clear} —— 清空当前对话历史。
 *
 * <p>注意"清空"只是内存动作：transcript 是只追加的（Day 10），
 * 会写一条 {@code clear} 标记而<b>不删任何一行</b> ——
 * 损失是可追溯的，这是 Day 11 压缩那节就定下的原则。
 */
public final class ClearCommand implements Command {

    @Override
    public String name() {
        return "/clear";
    }

    @Override
    public String description() {
        return "清空当前对话历史";
    }

    @Override
    public void execute(String args, Repl repl) {
        repl.conversation().clear();
        repl.out().clearToolHistory();
        repl.out().success("对话历史已清空（记录文件里会追加一条清空标记，历史仍可追溯）");
    }
}
