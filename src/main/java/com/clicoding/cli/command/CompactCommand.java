package com.clicoding.cli.command;

import com.clicoding.agent.CompactResult;
import com.clicoding.cli.Repl;

/**
 * {@code /compact} —— 手动压缩历史。
 *
 * <p><b>自动 vs 手动的分工</b>：自动的负责"不让程序挂掉"（保底，80% 时触发），
 * 手动的负责"按用户的节奏调整"（优化）。两者都需要 ——
 * 只有自动的话用户没法主动控制，只有手动的话他得时刻盯着占用率。
 *
 * <p>手动压缩走的是<b>同一个压缩器</b>（Main 注入的那个实例）——
 * 不会出现"手动用的是模型、自动用的是规则"这种莫名其妙的差异。
 */
public final class CompactCommand implements Command {

    @Override
    public String name() {
        return "/compact";
    }

    @Override
    public String description() {
        return "手动压缩历史（接近上限时会自动触发）";
    }

    @Override
    public void execute(String args, Repl repl) {
        CompactResult result = repl.conversation().compact(repl.compressor());
        if (!result.changed()) {
            repl.out().info("当前历史不需要压缩，或找不到安全的压缩切点");
            repl.out().info("（切点只能落在提问的边界上 —— 这是为了保证工具调用和它的结果不被拆开）");
            return;
        }
        repl.out().compact(result);
    }
}
