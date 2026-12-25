package com.clicoding.cli.command;

import com.clicoding.cli.Repl;

import java.util.List;

/**
 * {@code /exit}（别名 {@code /quit}）—— 退出程序。
 *
 * <p><b>它只立一个标志位，不直接退出。</b>
 * {@code System.exit} 会跳过 try-with-resources 的逆序关闭 ——
 * 会话的 end 记录、终端模式恢复、HTTP 连接池释放全都会丢。
 * 让主循环自然 break 才走得完 {@code saveSession("exit")} 那条收尾路径。
 *
 * <p>用户敲 {@code exit}（不带斜杠）也算退出 —— 那是 shell 肌肉记忆，
 * 在 {@code Repl} 的主循环里单独识别，不占用命令名空间。
 */
public final class ExitCommand implements Command {

    @Override
    public String name() {
        return "/exit";
    }

    @Override
    public List<String> aliases() {
        return List.of("/quit");
    }

    @Override
    public String description() {
        return "退出程序（同 Ctrl+D）";
    }

    @Override
    public void execute(String args, Repl repl) {
        repl.requestExit();
    }
}
