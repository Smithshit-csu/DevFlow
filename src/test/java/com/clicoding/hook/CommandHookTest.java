package com.clicoding.hook;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 外部命令 Hook 的测试 —— 会真的起进程，所以和 {@code BashToolTest} 一样
 * 每条都带 {@code @Timeout}、命令写法按平台分支。
 *
 * <p>测的是<b>跨进程协议</b>：退出码 0/2/其他各是什么含义、
 * stdin 里的 JSON 长什么样、超时会不会杀掉进程树。
 * 这层是 hook 系统里唯一和外部世界打交道的地方，协议错一处，
 * 用户写的每一个脚本都会按错误的方式被解读。
 */
class CommandHookTest {

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase().contains("win");

    @TempDir
    Path tempDir;

    private static HookDecision run(String command, HookContext context) {
        return run(command, context, CommandHook.DEFAULT_TIMEOUT_SECONDS);
    }

    private static HookDecision run(String command, HookContext context, int timeoutSeconds) {
        CommandHook hook = new CommandHook(context.event(), CommandHook.MATCH_ALL,
                command, timeoutSeconds, Path.of("."));
        return hook.run(context);
    }

    // ------------------------------------------------------------------
    // 退出码协议
    // ------------------------------------------------------------------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("退出码 0：放行，stdout 作为给用户看的附注")
    void exitZeroAllowsWithStdoutNote() {
        HookDecision d = run("echo formatted", HookContext.beforeTool("bash", Map.of()));

        assertTrue(d.allowed());
        assertFalse(d.fault());
        assertNotNull(d.note());
        assertTrue(d.note().contains("formatted"), d.note());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("退出码 2：拦截，stderr 作为拦截原因")
    void exitTwoBlocksWithStderrReason() {
        HookDecision d = run(IS_WINDOWS ? "echo forbidden 1>&2 & exit 2" : "echo forbidden >&2; exit 2",
                HookContext.beforeTool("bash", Map.of()));

        assertFalse(d.allowed());
        assertFalse(d.fault(), "明确的拒绝不是故障");
        assertTrue(d.reason().contains("forbidden"), d.reason());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("退出码 2 但 stderr 为空时，退而用 stdout 作原因；都空则给出通用文案")
    void exitTwoFallsBackToStdout() {
        HookDecision fromStdout = run(IS_WINDOWS ? "echo why & exit 2" : "echo why; exit 2",
                HookContext.beforeTool("bash", Map.of()));
        assertFalse(fromStdout.allowed());
        assertTrue(fromStdout.reason().contains("why"), fromStdout.reason());

        HookDecision none = run(IS_WINDOWS ? "exit 2" : "exit 2",
                HookContext.beforeTool("bash", Map.of()));
        assertFalse(none.allowed());
        assertTrue(none.reason().contains("未给出原因"), none.reason());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("其他退出码 = hook 自身故障（由 HookRunner 裁定失败方向）")
    void otherExitCodeIsFault() {
        HookDecision d = run(IS_WINDOWS ? "exit 3" : "exit 3", HookContext.beforeTool("bash", Map.of()));

        assertTrue(d.fault());
        assertTrue(d.allowed(), "fault 的占位值是放行，最终由 HookRunner 裁定");
        assertTrue(d.reason().contains("退出码 3"), d.reason());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("超时：杀掉进程树并报故障")
    void timeoutIsFault() {
        // Windows 的 timeout 命令行为怪（会等输入），用 ping 空转是惯用替代
        String sleepCommand = IS_WINDOWS ? "ping -n 30 127.0.0.1 >nul" : "sleep 30";
        HookDecision d = run(sleepCommand, HookContext.beforeTool("bash", Map.of()), 1);

        assertTrue(d.fault());
        assertTrue(d.reason().contains("超过"), d.reason());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("起不来的命令 = 故障，不是拦截")
    void unlaunchableCommandIsFault() {
        HookDecision d = run("definitely-not-a-real-command-xyz", HookContext.beforeTool("bash", Map.of()));

        assertTrue(d.fault(), "命令不存在是 hook 自己的问题，不是它说不行");
    }

    // ------------------------------------------------------------------
    // stdin 协议
    // ------------------------------------------------------------------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("stdin 收到一行 JSON，含事件名与工具名")
    void passesJsonContextViaStdin() throws Exception {
        // 让子进程把 stdin 原样吐回来：Windows 用 findstr 过滤会改内容，
        // certutil 解码又太绕，直接用 PowerShell 的话又引入新依赖 ——
        // 所以让 hook 自己写文件再读回来这条路在各平台都稳定：copy con 不行，
        // 这里用 shell 的重定向「把 stdin 落盘」。
        Path dump = tempDir.resolve("stdin.json");
        String command = IS_WINDOWS
                ? "more > \"" + dump + "\""
                : "cat > \"" + dump + "\"";
        CommandHook hook = new CommandHook(HookEvent.PRE_TOOL_USE, CommandHook.MATCH_ALL,
                command, CommandHook.DEFAULT_TIMEOUT_SECONDS, tempDir);

        HookDecision d = hook.run(HookContext.beforeTool("write_file",
                Map.of("path", "a.txt")));

        assertTrue(d.allowed(), String.valueOf(d.reason()));
        String json = java.nio.file.Files.readString(dump);
        assertTrue(json.contains("\"event\":\"PreToolUse\""), json);
        assertTrue(json.contains("\"tool_name\":\"write_file\""), json);
        assertTrue(json.contains("a.txt"), json);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("hook 不读 stdin 直接退出也不致命 —— 写不进去不能反过来卡死自己")
    void toleratesHookThatIgnoresStdin() {
        HookDecision d = run(IS_WINDOWS ? "echo hi" : "echo hi",
                HookContext.beforeTool("bash", Map.of()));

        assertTrue(d.allowed());
    }

    // ------------------------------------------------------------------
    // matcher
    // ------------------------------------------------------------------

    @Test
    @DisplayName("matcher 按工具名正则匹配；UserPromptSubmit 没有工具名，只有 * 能命中")
    void matcherBehavior() {
        CommandHook forWrite = new CommandHook(HookEvent.PRE_TOOL_USE, "write_file|edit_file",
                "echo x", CommandHook.DEFAULT_TIMEOUT_SECONDS, tempDir);
        assertTrue(forWrite.matches(HookContext.beforeTool("write_file", Map.of())));
        assertFalse(forWrite.matches(HookContext.beforeTool("bash", Map.of())));

        CommandHook star = new CommandHook(HookEvent.USER_PROMPT_SUBMIT, CommandHook.MATCH_ALL,
                "echo x", CommandHook.DEFAULT_TIMEOUT_SECONDS, tempDir);
        assertTrue(star.matches(HookContext.beforePrompt("你好")));

        // 具体工具名的 matcher 装在 USER_PROMPT_SUBMIT 上永远不会触发
        // （HookLoader 加载时会把这种配置报出来）
        CommandHook misconfigured = new CommandHook(HookEvent.USER_PROMPT_SUBMIT, "bash",
                "echo x", CommandHook.DEFAULT_TIMEOUT_SECONDS, tempDir);
        assertFalse(misconfigured.matches(HookContext.beforePrompt("你好")));
    }

    @Test
    @DisplayName("timeout 参数越界时收敛到合法范围，不抛异常")
    void clampsTimeout() {
        CommandHook huge = new CommandHook(HookEvent.PRE_TOOL_USE, CommandHook.MATCH_ALL,
                "echo x", 9999, tempDir);
        // 不抛、能跑就行 —— 上限值本身在 CommandHook.MAX_TIMEOUT_SECONDS
        assertNotNull(huge);

        CommandHook zero = new CommandHook(HookEvent.PRE_TOOL_USE, CommandHook.MATCH_ALL,
                "echo x", 0, tempDir);
        assertNotNull(zero);
    }

    @Test
    @DisplayName("空命令在构造期就被拒 —— 坏配置越早暴露越好")
    void rejectsBlankCommand() {
        try {
            new CommandHook(HookEvent.PRE_TOOL_USE, CommandHook.MATCH_ALL,
                    "  ", CommandHook.DEFAULT_TIMEOUT_SECONDS, tempDir);
            throw new AssertionError("应当抛出 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("command"));
        }
    }

    @Test
    @DisplayName("exitCode 0 但 stdout 为空时不带附注")
    void exitZeroWithoutStdoutHasNoNote() {
        HookDecision d = run(IS_WINDOWS ? "ver >nul" : "true", HookContext.beforeTool("bash", Map.of()));

        assertTrue(d.allowed());
        assertTrue(d.note() == null || d.note().isBlank());
        assertEquals(false, d.fault());
    }
}
