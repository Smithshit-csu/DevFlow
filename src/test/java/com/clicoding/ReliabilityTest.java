package com.clicoding;

import com.clicoding.agent.*;
import com.clicoding.hook.*;
import com.clicoding.llm.*;
import com.clicoding.os.*;
import com.clicoding.tool.*;
import com.clicoding.tool.impl.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/** 执行入口、路径、Hook 与搜索修复的离线回归，不依赖模型服务。 */
class ReliabilityTest {
    @TempDir Path root;

    @Test void incompleteToolsNeverExecuteOrLeaveDanglingCalls() {
        for (String reason : List.of("incomplete", "length")) {
            AtomicInteger executions = new AtomicInteger();
            ToolRegistry registry = registry();
            registry.register(new Tool() {
                public String name() { return "probe"; }
                public String description() { return "probe"; }
                public Map<String,Object> parameterSchema() { return Map.of("type", "object"); }
                public ToolResult execute(Map<String,Object> args) { executions.incrementAndGet(); return ToolResult.ok("done"); }
            });
            LlmProvider provider = new LlmProvider() {
                public ChatResponse chat(List<ChatMessage> messages, List<ToolDefinition> tools) {
                    return new ChatResponse("partial", reason, null, List.of(new ToolCall("a", "probe", "{}")));
                }
                public String modelName() { return "test"; }
                public String providerName() { return "test"; }
            };
            Conversation conversation = new Conversation("system", 64_000);
            conversation.addUser("task");
            assertEquals(AgentResult.Status.INCOMPLETE, new AgentLoop(provider, registry, false).run(conversation, new AgentListener() {}).status());
            assertEquals(0, executions.get());
            assertTrue(conversation.validate().isEmpty());
        }
    }

    @Test void nullArgumentsReturnErrorsAndNextCallStillWorks() throws Exception {
        Files.writeString(root.resolve("ok.txt"), "ok");
        ToolRegistry registry = registry();
        registry.register(new ReadFileTool(new Workspace(root)));
        assertFalse(registry.execute(new ToolCall("a", "read_file", "{\"path\":null}")).success());
        assertFalse(registry.execute(new ToolCall("b", "read_file", "null")).success());
        assertTrue(registry.execute(new ToolCall("c", "read_file", "{\"path\":\"ok.txt\"}")).success());
        assertDoesNotThrow(() -> HookContext.beforeTool("x", Collections.singletonMap("optional", null)).toJson());
    }

    @Test void realPathChecksLinkParentForExistingAndNewFiles() throws Exception {
        Path outside = Files.createTempDirectory(root, "outside");
        Path project = Files.createDirectory(root.resolve("project"));
        Files.writeString(outside.resolve("secret"), "secret");
        try { Files.createSymbolicLink(project.resolve("link"), outside); }
        catch (java.io.IOException | UnsupportedOperationException e) { Assumptions.abort("当前平台无法创建符号链接"); }
        Workspace workspace = new Workspace(project);
        assertFalse(workspace.contains(project.resolve("link/secret")));
        assertFalse(workspace.contains(project.resolve("link/new/file")));
        assertTrue(workspace.contains(project.resolve("new/file")));
    }

    @Test void hookFingerprintBindsContentsAndWorkspace() throws Exception {
        byte[] config = "{\"hooks\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertNotEquals(HookLoader.fingerprint(root, config), HookLoader.fingerprint(root, "changed".getBytes()));
        assertNotEquals(HookLoader.fingerprint(root, config), HookLoader.fingerprint(Files.createDirectory(root.resolve("other")), config));
    }

    @Test void projectHookDisabledUnlessExactFingerprintApproved() throws Exception {
        Files.createDirectory(root.resolve(".clicoding"));
        byte[] config = "{\"hooks\":[{\"event\":\"PreToolUse\",\"command\":\"echo trusted\"}]}".getBytes();
        Files.write(root.resolve(".clicoding/hooks.json"), config);
        assertTrue(HookLoader.loadTrusted(root, null, false).problems().stream().anyMatch(s -> s.contains("未获信任")));
        var approved = HookLoader.loadTrusted(root, HookLoader.fingerprint(root, config), false);
        assertTrue(approved.hooks().stream().anyMatch(h -> h.toString().contains("trusted")));
        assertTrue(HookLoader.loadTrusted(root, null, true).hooks().isEmpty());
    }

    @Test void invalidGlobDoesNotBroadenSearchAndIgnoredSubtreeIsPruned() throws Exception {
        Files.writeString(root.resolve("a.txt"), "needle\nneedle\n");
        Path ignored = Files.createDirectories(root.resolve("node_modules/deep"));
        Files.writeString(ignored.resolve("b.txt"), "needle");
        var grep = new GrepTool(new Workspace(root));
        assertFalse(grep.execute(Map.of("pattern", "needle", "glob", "[")).success());
        var visited = new ArrayList<Path>();
        ScanRules.walkFiles(root, p -> { visited.add(p); return true; });
        assertEquals(List.of(root.resolve("a.txt")), visited);
        assertTrue(grep.execute(Map.of("pattern", "needle", "max_results", 1)).content().contains("结果不完整"));
    }

    @Test void pagedReadDoesNotRequireExactTotalAndLongLinesAreBounded() throws Exception {
        Path file = root.resolve("large.txt");
        Files.writeString(file, "x".repeat(200_000) + "\nnext\nlast\n");
        var page = FileSupport.readLines(file, 0, 1);
        assertTrue(page.getFirst().length() < 66_000);
        String content = new ReadFileTool(new Workspace(root)).execute(Map.of("path", "large.txt", "limit", 1)).content();
        assertTrue(content.contains("后续仍有内容"));
        assertFalse(content.contains("共 3 行"));
    }

    @Test @Timeout(12) void hookTimeoutIncludesBlockedStdin() {
        String command = "\"" + ProcessFixture.javaCommand() + "\" -cp \""
                + System.getProperty("java.class.path") + "\" com.clicoding.ProcessFixture hold";
        HookDecision decision = new CommandHook(HookEvent.USER_PROMPT_SUBMIT, "*", command, 1, root)
                .run(HookContext.beforePrompt("x".repeat(1_048_576)));
        assertTrue(decision.reason().contains("超时"), decision.toString());
    }

    @Test void boundedLineRejectsBeforeAllocatingUnlimitedInput() throws Exception {
        try (var reader = new java.io.BufferedReader(new java.io.StringReader("x".repeat(1000)))) {
            assertThrows(java.io.IOException.class, () -> BoundedReader.readLine(reader, 100, true));
        }
    }

    private ToolRegistry registry() {
        return new ToolRegistry(new DefaultPermissionManager(PermissionMode.AUTO, new Workspace(root)));
    }
}
