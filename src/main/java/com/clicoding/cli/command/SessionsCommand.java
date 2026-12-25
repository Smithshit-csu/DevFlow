package com.clicoding.cli.command;

import com.clicoding.cli.Repl;

/**
 * {@code /sessions} —— 列出本项目可恢复的历史会话；{@code --clean} 清理（Day 15）。
 *
 * <p>实现委托给 {@code Repl.listSessions()} / {@code Repl.cleanSessions()}：
 * 它要记住"刚才展示的那份列表"（{@code /resume <序号>} 的序号相对它才有意义）、
 * 排除当前会话、并且只有它知道"当前会话是哪一个"（清理时绝不能删掉正在写的文件）——
 * 这些是和会话生命周期绑在一起的状态，搬进命令对象只会多一层搬运。
 *
 * <p><b>命令对象的定位是"入口"（叫什么、带什么参数、从哪进），
 * 不是"把 Repl 的每个方法都复制一份"。</b>
 * 逻辑简单且只用到两三个访问器的命令（clear / tools / help）自己实现；
 * 深度耦合会话状态的（sessions / resume / config）从命令进来、走 Repl 已有的路。
 *
 * <p><b>清理走两步而不是交互式确认</b>：{@code --clean} 只预览，
 * {@code --clean --yes} 才真删。危险操作显式确认（呼应权限系统的"空回车 = 拒绝"），
 * 且命令不必去读终端输入 —— 命令对象保持无状态、可单测。
 */
public final class SessionsCommand implements Command {

    @Override
    public String name() {
        return "/sessions";
    }

    @Override
    public String description() {
        return "列出历史会话，--clean 清理（--clean --yes 确认删除）";
    }

    @Override
    public String usage() {
        return "/sessions [--clean [--yes]]";
    }

    @Override
    public void execute(String args, Repl repl) {
        String rest = args == null ? "" : args.trim();
        if (rest.isEmpty()) {
            repl.listSessions();
            return;
        }
        boolean clean = false;
        boolean yes = false;
        for (String token : rest.split("\\s+")) {
            switch (token) {
                case "--clean" -> clean = true;
                case "--yes" -> yes = true;
                default -> {
                    repl.out().warn("未知参数：" + token + "。用法：/sessions [--clean [--yes]]");
                    return;
                }
            }
        }
        if (!clean) {
            // 只写了 --yes 也走不到这（--yes 单独出现 = clean=false），但它防的是将来加参数时的漏网
            repl.out().warn("用法：/sessions [--clean [--yes]]");
            return;
        }
        repl.cleanSessions(yes);
    }
}
