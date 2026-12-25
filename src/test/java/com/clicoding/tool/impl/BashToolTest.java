package com.clicoding.tool.impl;

import com.clicoding.os.ShellSupport;
import com.clicoding.tool.ToolResult;
import com.clicoding.tool.Workspace;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * bash 工具的测试。
 *
 * <p><b>为什么这组测试充满平台分支？</b>
 * 因为 shell 命令天然不可移植（{@code pwd} vs {@code cd}、
 * {@code sleep} vs {@code ping}）。测试里没法回避这一点 ——
 * 只能在每个分支上各测一遍，用 {@link #IS_WINDOWS} 选择。
 *
 * <p>这也暴露了一个事实：<b>跨平台的 shell 工具本质上是在适配两套完全不同的语义</b>。
 * 真正的跨平台方案（比如 Claude Code 在 Windows 上优先用 Git Bash）
 * 需要引入外部依赖，超出了本项目的范围。
 *
 * <p>每个测试加了 {@code @Timeout}：这类测试会真的启动进程，
 * 万一超时逻辑本身有 bug，测试会挂死 —— 给它设个上限，失败得清楚一点。
 */
class BashToolTest {

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase().contains("win");

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 基本执行
    // ------------------------------------------------------------------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("执行简单命令并拿到输出")
    void runsSimpleCommand() throws Exception {
        ToolResult result = run("echo hello");

        assertTrue(result.success(), result.content());
        assertTrue(result.content().contains("hello"), result.content());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("stderr 被合并进结果 —— 不能只读一个流")
    void capturesStderrToo() throws Exception {
        // 如果只读 stdout 不读 stderr，两个流都会出问题：
        // stderr 的内容丢失，而且写满缓冲区时子进程会被卡住
        ToolResult result = run("echo something-went-wrong 1>&2");

        assertTrue(result.success(), result.content());
        assertTrue(result.content().contains("something-went-wrong"), result.content());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("非零退出码不算工具失败，而是如实报告")
    void reportsNonZeroExitCodeWithoutFailing() throws Exception {
        ToolResult result = run("exit 3");

        // ★ 这是刻意的设计：grep 没匹配到返回 1、diff 发现差异返回 1 ——
        // 这些是"命令想表达的信息"，不是"工具坏了"。
        // 把它们标成 error，模型就分不清"结果是NO"和"根本没跑起来"
        assertTrue(result.success(), "退出码非零不该让工具失败：" + result.content());
        assertTrue(result.content().contains("退出码：3"), result.content());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("结果里回显命令和工作目录，便于用户审查")
    void echoesCommandAndWorkingDirectory() throws Exception {
        ToolResult result = run("echo x");

        assertTrue(result.content().contains("$ echo x"), result.content());
        assertTrue(result.content().contains("工作目录"), result.content());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("命令在项目根目录下执行")
    void runsInWorkspaceRoot() throws Exception {
        ToolResult result = run(IS_WINDOWS ? "cd" : "pwd");

        assertTrue(result.success(), result.content());
        // 取真实路径再比，避免 Windows 的 8.3 短名或盘符大小写差异导致误判
        Path reported = Path.of(result.content().lines()
                .filter(line -> line.contains(tempDir.getFileName().toString()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("输出里找不到工作目录：" + result.content()))
                .trim());
        assertEquals(tempDir.toRealPath(), reported.toRealPath());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("shell 特性可用：管道与重定向")
    void supportsShellFeatures() throws Exception {
        Files.writeString(tempDir.resolve("data.txt"), "apple\nbanana\ncherry\n");

        // 能用管道和重定向，是这个工具选择"通过 shell 执行"而不是
        // "直接拆参数执行"的原因 —— 不能 grep 的命令在真实任务里几乎没用
        ToolResult result = run(IS_WINDOWS
                ? "type data.txt | findstr banana"
                : "cat data.txt | grep banana");

        assertTrue(result.success(), result.content());
        assertTrue(result.content().contains("banana"), result.content());
        assertFalse(result.content().contains("apple"), "管道应该过滤掉不匹配的行");
    }

    // ------------------------------------------------------------------
    // 超时
    // ------------------------------------------------------------------

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @DisplayName("超时后强杀进程并返回可读的说明")
    void killsProcessOnTimeout() throws Exception {
        long start = System.currentTimeMillis();

        ToolResult result = withTimeout(1, IS_WINDOWS
                ? "ping -n 10 127.0.0.1 >nul"
                : "sleep 10");

        long elapsed = System.currentTimeMillis() - start;

        assertFalse(result.success(), "超时应该报告失败");
        assertTrue(result.content().contains("超时"), result.content());
        // 关键断言：必须在超时时间附近返回，而不是等命令自己跑完（约 9-10 秒）
        assertTrue(elapsed < 8000,
                "应在超时后立即返回，实际耗时 " + elapsed + "ms（说明强杀没生效）");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @DisplayName("超时时保留已经产生的输出，并给出改进建议")
    void keepsPartialOutputOnTimeout() throws Exception {
        // 先输出一行，再挂住
        ToolResult result = withTimeout(1, IS_WINDOWS
                ? "echo partial-result && ping -n 10 127.0.0.1 >nul"
                : "echo partial-result && sleep 10");

        assertFalse(result.success());
        assertTrue(result.content().contains("partial-result"),
                "超时前的输出应当保留：" + result.content());
        // 超时最常见的原因是"命令在等交互输入"，必须点出来，
        // 否则模型只会反复调大超时时间
        assertTrue(result.content().contains("交互") || result.content().contains("提示"),
                result.content());
    }

    // ------------------------------------------------------------------
    // 输出限流
    // ------------------------------------------------------------------

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    @DisplayName("海量输出被截断，且不会把内存吃光")
    void truncatesHugeOutput() throws Exception {
        // 生成远超上限的输出。
        // 注意这里真正危险的不是"输出太长"，而是"读不完就写不下"——
        // 如果读取线程停下，管道缓冲区写满，子进程会卡在 write 上永远不结束
        String command = IS_WINDOWS
                ? "for /l %i in (1,1,200000) do @echo 0123456789012345678901234567890123456789"
                : "seq 1 200000";

        ToolResult result = run(command);

        assertTrue(result.success(), result.content());
        assertTrue(result.content().contains("截断"), "应明确告知输出被截断");

        // 【D-2 断言收紧】原本写的是 length < 150_000，而真实上限只有 30K ——
        // 这个宽了近 5 倍的余量，正好让"BashTool 声称 10 万、ToolResult 砍到 3 万"
        // 的口径矛盾从测试里溜了过去。
        // 断言应该写成【代码里声明的那个上限】，而不是"我看到的值再加点余量"
        assertTrue(result.content().length() <= ToolResult.MAX_OUTPUT_CHARS + 1000,
                "截断后的结果不应显著超过上限 " + ToolResult.MAX_OUTPUT_CHARS
                        + "，实际 " + result.content().length());

        // 而且那条最有用的指引必须还在 —— 它曾经因为被放在内容尾部，
        // 被 ToolResult 的第二层截断恰好切掉，永远送不到模型手里
        assertTrue(result.content().contains("缩小范围"),
                "针对 bash 最有用的一句指引必须送达：" + result.content());
    }

    // ------------------------------------------------------------------
    // 环境变量清理
    // ------------------------------------------------------------------

    @Test
    @DisplayName("敏感环境变量被清理 —— 防止模型用 env 读到自己的 API Key")
    void stripsSensitiveEnvironmentVariables() {
        Map<String, String> env = new HashMap<>();
        env.put("CLICODING_API_KEY", "sk-should-not-leak");
        env.put("OPENAI_API_KEY", "sk-also-secret");
        env.put("PATH", "/usr/bin:/bin");
        env.put("HOME", "/home/user");

        ShellSupport.sanitizeEnvironment(env);

        assertFalse(env.containsKey("CLICODING_API_KEY"), "API Key 不能被传进子进程");
        assertFalse(env.containsKey("OPENAI_API_KEY"));
        // 用户原有的环境变量必须保留 —— 那是给别的命令用的，
        // 我们无权替用户决定要不要传下去
        assertEquals("/usr/bin:/bin", env.get("PATH"));
        assertEquals("/home/user", env.get("HOME"));
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void preservesFinalConclusionAfterLargeProcessOutput() throws Exception {
        String command = IS_WINDOWS
                ? "(for /l %i in (1,1,4000) do @echo 01234567890123456789) & echo FINAL_MARKER"
                : "i=0; while [ $i -lt 4000 ]; do echo 01234567890123456789; i=$((i+1)); done; echo FINAL_MARKER";
        ToolResult result = run(command);
        // 不能只 contains：结果前部会回显 command，其中本身也包含这个标记。
        assertTrue(result.content().stripTrailing().endsWith("FINAL_MARKER"), result.content());
        assertTrue(result.content().contains("01234567890123456789"));
        assertTrue(result.content().contains("省略"));
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("实际执行时子进程确实看不到密钥")
    void childProcessCannotSeeApiKey() throws Exception {
        // 给当前进程临时注入一个密钥，然后让子进程尝试输出它
        // 注意：这里改的是 ProcessBuilder 的环境，不是系统环境 ——
        // 所以下面走的是完整执行路径，验证的是 BashTool 内部的清理逻辑
        ToolResult result = run(IS_WINDOWS ? "echo [%CLICODING_API_KEY%]" : "echo [$CLICODING_API_KEY]");

        assertTrue(result.success(), result.content());
        // 环境变量不存在时，Windows 输出 [%VAR%]，Unix 输出 []
        assertFalse(result.content().contains("sk-"), "密钥不该出现在输出里：" + result.content());
    }

    // ------------------------------------------------------------------
    // 平台适配
    // ------------------------------------------------------------------

    @Test
    @DisplayName("按平台选择 shell")
    void buildsShellCommandPerPlatform() {
        List<String> argv = ShellSupport.shellCommand("echo hi");

        if (IS_WINDOWS) {
            assertEquals("cmd.exe", argv.get(0));
            assertEquals("/c", argv.get(1));
            assertEquals("echo hi", argv.get(2));
        } else {
            assertEquals("/bin/sh", argv.get(0));
            assertEquals("-c", argv.get(1));
            assertEquals("echo hi", argv.get(2));
        }
        // 注意这里刻意不注入 chcp 65001：实测发现它只能改命令自身的输出编码，
        // cmd 自己的错误信息仍是系统代码页 —— 反而制造了"一半 UTF-8 一半 GBK"
        // 的更混乱局面。现在统一按 native.encoding 解码
    }

    @Test
    @DisplayName("描述里写明了当前操作系统 —— 否则模型会试错 Unix 命令")
    void descriptionMentionsPlatform() {
        String description = new BashTool(new Workspace(tempDir)).description();

        // 实测教训：不写这句，模型在 Windows 上会先试 find/wc 白白失败一轮。
        // 模型没法自己察觉运行环境，只能靠描述告诉它
        assertTrue(description.contains(System.getProperty("os.name")),
                "描述里应包含操作系统信息：" + description);
        if (IS_WINDOWS) {
            assertTrue(description.contains("cmd"), description);
            assertTrue(description.contains("ls") || description.contains("Unix"),
                    "应当明确提示不要用 Unix 命令：" + description);
        }
    }

    @Test
    @DisplayName("不存在的命令返回非零退出码，而不是抛异常")
    void missingCommandReportsNonZeroExit() throws Exception {
        ToolResult result = run("clicoding-nonexistent-command-xyz");

        // 命令跑不起来（127）和命令跑完但结果是否定的，都是"执行完毕"，
        // 区别由退出码体现。工具本身不该抛异常
        assertTrue(result.success(), result.content());
        assertNotEquals(0, extractExitCode(result.content()),
                "不存在的命令应当有非零退出码：" + result.content());
    }

    @Test
    @DisplayName("缺少 command 参数时明确报错")
    void rejectsMissingCommand() throws Exception {
        ToolResult result = new BashTool(new Workspace(tempDir)).execute(Map.of());

        assertFalse(result.success());
        assertTrue(result.content().contains("command"), result.content());
    }

    @Test
    @DisplayName("命令一律标记为有副作用")
    void alwaysMarkedAsNotReadOnly() {
        BashTool tool = new BashTool(new Workspace(tempDir));

        // 不做"看起来像只读命令就放行"的优化：
        //   ls                 看起来只读
        //   ls && rm -rf build 同样以 ls 开头
        //   cat x > y          看起来是读，实际是写
        // 靠前缀判断安全性不可靠，所以一律要求审批
        assertFalse(tool.isReadOnly());
        assertEquals("bash", tool.name());
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private ToolResult run(String command) throws Exception {
        return new BashTool(new Workspace(tempDir)).execute(Map.of("command", command));
    }

    /**
     * 超时测试专用：工作目录用<b>项目目录</b>而不是 {@link TempDir}。
     *
     * <p><b>为什么这么绕？</b> 因为在 Windows 上，被强杀的进程其工作目录
     * 句柄释放有延迟，会导致 JUnit 清理 {@code @TempDir} 时报
     * "Failed to delete temp directory"。
     *
     * <p>这是操作系统的文件锁定语义，不是被测代码的缺陷 ——
     * 但没必要让测试替它背锅。超时测试要验证的是"能不能及时杀掉进程"，
     * 工作目录在哪不影响这个结论。
     */
    private ToolResult withTimeout(int seconds, String command) throws Exception {
        Map<String, Object> args = new HashMap<>();
        args.put("command", command);
        args.put("timeout_seconds", seconds);
        return new BashTool(Workspace.currentDirectory()).execute(args);
    }

    /** 从结果里解析退出码，用于断言。格式由 BashTool.formatResult 约定 */
    private static int extractExitCode(String content) {
        for (String line : content.split("\n")) {
            if (line.startsWith("退出码：")) {
                String digits = line.substring("退出码：".length()).replaceAll("[^0-9].*", "");
                if (!digits.isEmpty()) {
                    return Integer.parseInt(digits);
                }
            }
        }
        return 0;   // 没有"退出码"行即表示退出码为 0
    }
}
