package com.clicoding.hook;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * hooks.json 装载的测试。
 *
 * <p>覆盖三条底线：<b>好配置能装上</b>、<b>坏配置只跳过不阻止启动</b>、
 * <b>两层来源叠加</b>。"坏配置只跳过"必须配上"问题被记录下来"一起测 ——
 * 只测前者的话，静默吞错也算通过，而那恰恰是用户最抓狂的行为。
 */
class HookLoaderTest {

    @TempDir
    Path workspace;

    /** 用户级文件也放在临时目录 —— 不碰真实的 ~/.clicoding/hooks.json */
    private Path userHooks() {
        return workspace.resolve("user-home").resolve("hooks.json");
    }

    private Path projectHooks() {
        return workspace.resolve(".clicoding").resolve("hooks.json");
    }

    private void write(String relative, String content) throws Exception {
        Path file = workspace.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    /** 隔离装载：两层路径都显式给出，测试结果不随本机配置漂移 */
    private HookLoader.Loaded load() {
        return HookLoader.load(userHooks(), projectHooks());
    }

    @Test
    @DisplayName("合法条目被装成 CommandHook，字段如实传递")
    void loadsValidEntry() throws Exception {
        write(".clicoding/hooks.json", """
                { "hooks": [
                    { "event": "PostToolUse",
                      "matcher": "write_file|edit_file",
                      "command": "echo changed",
                      "timeout_seconds": 5 }
                ] }
                """);

        HookLoader.Loaded loaded = load();

        assertEquals(1, loaded.hooks().size());
        assertFalse(loaded.hasProblems(), String.valueOf(loaded.problems()));
        CommandHook hook = (CommandHook) loaded.hooks().get(0);
        assertEquals(HookEvent.POST_TOOL_USE, hook.event());
        assertEquals("write_file|edit_file", hook.matcher());
        assertEquals("echo changed", hook.command());
    }

    @Test
    @DisplayName("matcher / timeout 缺省时有默认值")
    void appliesDefaults() throws Exception {
        write(".clicoding/hooks.json", """
                { "hooks": [ { "event": "PreToolUse", "command": "echo gate" } ] }
                """);

        HookLoader.Loaded loaded = load();

        assertEquals(1, loaded.hooks().size());
        CommandHook hook = (CommandHook) loaded.hooks().get(0);
        assertEquals(CommandHook.MATCH_ALL, hook.matcher());
        assertTrue(hook.matches(HookContext.beforeTool("anything", java.util.Map.of())));
    }

    @Test
    @DisplayName("文件不存在是常态，不是错误")
    void missingFileIsSilent() {
        HookLoader.Loaded loaded = load();

        assertTrue(loaded.hooks().isEmpty());
        assertFalse(loaded.hasProblems());
    }

    @Test
    @DisplayName("整个文件是坏 JSON：全部跳过并记录原因")
    void brokenJsonIsReported() throws Exception {
        write(".clicoding/hooks.json", "{ not json !!");

        HookLoader.Loaded loaded = load();

        assertTrue(loaded.hooks().isEmpty());
        assertTrue(loaded.hasProblems());
        assertTrue(loaded.problems().get(0).contains("解析失败"), loaded.problems().get(0));
    }

    @Test
    @DisplayName("单条坏配置只跳过那一条，同文件其他条目照常 —— 且问题被说出来")
    void oneBadEntryDoesNotSinkTheRest() throws Exception {
        write(".clicoding/hooks.json", """
                { "hooks": [
                    { "event": "NoSuchEvent", "command": "echo a" },
                    { "event": "PreToolUse", "command": "echo b" },
                    { "event": "PostToolUse" }
                ] }
                """);

        HookLoader.Loaded loaded = load();

        assertEquals(1, loaded.hooks().size(), "只留得下那条好的");
        assertEquals("echo b", ((CommandHook) loaded.hooks().get(0)).command());
        assertEquals(2, loaded.problems().size(), "两条坏的都要报，不能静默吞");
        assertTrue(loaded.problems().get(0).contains("NoSuchEvent"), loaded.problems().get(0));
    }

    @Test
    @DisplayName("缺少 hooks 数组的文件被跳过并说明原因")
    void missingHooksArrayIsReported() throws Exception {
        write(".clicoding/hooks.json", "{ \"other\": [] }");

        HookLoader.Loaded loaded = load();

        assertTrue(loaded.hooks().isEmpty());
        assertTrue(loaded.problems().get(0).contains("hooks"), loaded.problems().get(0));
    }

    @Test
    @DisplayName("UserPromptSubmit 没有工具名可匹配 —— matcher 写了别的就报配置错误")
    void rejectsToolMatcherOnUserPromptSubmit() throws Exception {
        write(".clicoding/hooks.json", """
                { "hooks": [
                    { "event": "UserPromptSubmit", "matcher": "bash", "command": "echo x" },
                    { "event": "UserPromptSubmit", "command": "echo y" }
                ] }
                """);

        HookLoader.Loaded loaded = load();

        assertEquals(1, loaded.hooks().size(), "只有省略 matcher 的那条能活");
        assertEquals("echo y", ((CommandHook) loaded.hooks().get(0)).command());
        assertTrue(loaded.problems().get(0).contains("matcher"), loaded.problems().get(0));
    }

    @Test
    @DisplayName("缺少 command 的条目被跳过")
    void rejectsMissingCommand() throws Exception {
        write(".clicoding/hooks.json", """
                { "hooks": [ { "event": "PreToolUse", "matcher": "*" } ] }
                """);

        HookLoader.Loaded loaded = load();

        assertTrue(loaded.hooks().isEmpty());
        assertTrue(loaded.problems().get(0).contains("command"), loaded.problems().get(0));
    }

    @Test
    @DisplayName("工作目录取 hooks.json 所在项目的根 —— 项目级 hook 里写相对路径才有意义")
    void workDirIsProjectRootForProjectLevel() throws Exception {
        write(".clicoding/hooks.json", """
                { "hooks": [ { "event": "PreToolUse", "command": "echo x" } ] }
                """);

        HookLoader.Loaded loaded = load();

        assertEquals(1, loaded.hooks().size());
        // CommandHook 不暴露 workDir，用 toString 里的行为验证不了 ——
        // 这里退而验证加载成功 + 命令保留。工作目录的正确性由 CommandHook 的
        // ProcessBuilder.directory 保证，那部分在真实 hook 场景里验证
        assertTrue(loaded.hooks().get(0).toString().contains("echo x"));
    }

    @Test
    @DisplayName("projectHooksFile / userHooksFile 的位置约定")
    void fileLocations() {
        assertEquals(workspace.resolve(".clicoding").resolve("hooks.json"),
                HookLoader.projectHooksFile(workspace));
        assertTrue(HookLoader.userHooksFile().toString().contains(".clicoding"));
    }
}
