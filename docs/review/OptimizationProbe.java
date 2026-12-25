package com.clicoding.llm.openai;

import com.clicoding.agent.AgentListener;
import com.clicoding.agent.AgentLoop;
import com.clicoding.agent.Conversation;
import com.clicoding.hook.CommandHook;
import com.clicoding.hook.HookContext;
import com.clicoding.hook.HookEvent;
import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.ChatResponse;
import com.clicoding.llm.LlmProvider;
import com.clicoding.llm.ToolCall;
import com.clicoding.llm.ToolDefinition;
import com.clicoding.tool.DefaultPermissionManager;
import com.clicoding.tool.PermissionMode;
import com.clicoding.tool.Tool;
import com.clicoding.tool.ToolRegistry;
import com.clicoding.tool.ToolResult;
import com.clicoding.tool.Workspace;
import com.clicoding.tool.impl.GrepTool;
import com.clicoding.tool.impl.ReadFileTool;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.clicoding.llm.openai.OpenAiCompatibleProvider.parseSse;

/**
 * 2026-10-26 优化审查的离线诊断程序。
 * 不接入真实模型；用计数器代替有副作用的工具，避免修改业务文件。
 * 输出当前行为，不把已知缺陷固化为应长期保持的测试契约。
 * 运行方式见 OPTIMIZATION-REVIEW.md。
 */
public final class OptimizationProbe {
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("--ignore-stdin")) {
            // 有限等待，确保诊断程序本身不会永久挂起。
            Thread.sleep(4000);
            return;
        }
        if (args.length > 0 && args[0].equals("--boundary")) {
            Workspace boundary = new Workspace(Path.of(args[1]));
            Path linkedFile = boundary.resolve("linked/marker.txt");
            ToolRegistry readOnly = new ToolRegistry(
                    new DefaultPermissionManager(PermissionMode.READ_ONLY, boundary));
            readOnly.register(new ReadFileTool(boundary));
            ToolResult result = readOnly.execute(new ToolCall("boundary", "read_file",
                    "{\"path\":\"linked/marker.txt\"}"));
            System.out.println("LINK_BOUNDARY: lexical_inside=" + boundary.contains(linkedFile)
                    + ", real_inside=" + linkedFile.toRealPath().startsWith(boundary.root().toRealPath())
                    + ", read_only_success=" + result.success());
            return;
        }

        Workspace workspace = Workspace.currentDirectory();
        ToolRegistry registry = new ToolRegistry(
                new DefaultPermissionManager(PermissionMode.READ_ONLY, workspace));
        registry.register(new ReadFileTool(workspace));
        try {
            ToolResult result = registry.execute(
                    new ToolCall("null-path", "read_file", "{\"path\":null}"));
            System.out.println("NULL_ARGUMENT: returned_result=" + result.success());
        } catch (RuntimeException e) {
            System.out.println("NULL_ARGUMENT: escaped=" + e.getClass().getSimpleName());
        }

        String unfinishedSse = """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"probe-1","function":{"name":"probe_action","arguments":"{}"}}]}}]}

                """;
        ChatResponse incomplete = parseSse(new ByteArrayInputStream(
                unfinishedSse.getBytes(StandardCharsets.UTF_8)), token -> { });
        AtomicInteger executed = new AtomicInteger();
        ToolRegistry actionRegistry = new ToolRegistry(
                new DefaultPermissionManager(PermissionMode.AUTO, workspace));
        actionRegistry.register(new Tool() {
            public String name() { return "probe_action"; }
            public String description() { return "Increment an in-memory counter"; }
            public Map<String, Object> parameterSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            public ToolResult execute(Map<String, Object> arguments) {
                executed.incrementAndGet();
                return ToolResult.ok("counted");
            }
        });
        LlmProvider scripted = new LlmProvider() {
            private int calls;
            public ChatResponse chat(List<ChatMessage> messages, List<ToolDefinition> tools) {
                return calls++ == 0 ? incomplete
                        : new ChatResponse("done", "stop", ChatResponse.Usage.EMPTY);
            }
            public String providerName() { return "offline-probe"; }
            public String modelName() { return "offline-probe"; }
        };
        Conversation conversation = new Conversation("Probe", 32768);
        conversation.addUser("Run the probe");
        new AgentLoop(scripted, actionRegistry, false).run(conversation, new AgentListener() { });
        System.out.println("INCOMPLETE_TOOL: incomplete=" + incomplete.isIncomplete()
                + ", executed=" + executed.get());

        try {
            parseSse(new ByteArrayInputStream("data: null\n\n".getBytes(StandardCharsets.UTF_8)),
                    token -> { });
            System.out.println("NULL_SSE: returned_response");
        } catch (RuntimeException e) {
            System.out.println("NULL_SSE: escaped=" + e.getClass().getSimpleName());
        }

        Path probeDir = Files.createTempDirectory(Path.of("target"), "optimization-probe-");
        Path sample = probeDir.resolve("sample.txt");
        try {
            Files.writeString(sample, "REVIEW_NEEDLE", StandardCharsets.UTF_8);
            ToolResult result = new GrepTool(new Workspace(probeDir)).execute(
                    Map.of("pattern", "REVIEW_NEEDLE", "glob", "["));
            System.out.println("INVALID_GLOB: success=" + result.success()
                    + ", matched_txt=" + result.content().contains("sample.txt"));
        } finally {
            Files.deleteIfExists(sample);
            Files.deleteIfExists(probeDir);
        }

        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String command = "\"" + java + "\" -cp \"" + System.getProperty("java.class.path")
                + "\" " + OptimizationProbe.class.getName() + " --ignore-stdin";
        CommandHook hook = new CommandHook(HookEvent.PRE_TOOL_USE, "*", command,
                1, workspace.root());
        long start = System.nanoTime();
        var decision = hook.run(HookContext.beforeTool("write_file",
                Map.of("content", "x".repeat(1024 * 1024))));
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
        System.out.println("HOOK_STDIN: timeout_seconds=1, child_sleep_ms=4000, elapsed_ms="
                + elapsedMillis + ", allowed=" + decision.allowed());
    }
}
