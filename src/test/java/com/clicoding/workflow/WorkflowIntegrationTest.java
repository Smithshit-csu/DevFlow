package com.clicoding.workflow;

import com.clicoding.agent.*;
import com.clicoding.eval.ScriptedProvider;
import com.clicoding.hook.*;
import com.clicoding.llm.*;
import com.clicoding.skill.SkillStore;
import com.clicoding.tool.*;
import com.clicoding.tool.impl.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static com.clicoding.workflow.WorkflowRun.*;

/** 验证角色、技能、Hook、命令和模板穿过真实执行入口后的组合行为。 */
class WorkflowIntegrationTest {
    @TempDir Path root;
    private Workspace workspace;
    private final AgentListener listener = new AgentListener() {};
    @BeforeEach void setup() { workspace = new Workspace(root); }

    @Test void commandStepsNeedNoModelAndStillRunIndependentChecks() throws Exception {
        var service = service(noModel(), HookRunner.NONE, PermissionMode.AUTO, null);
        var run = service.create(plan(command("build", "echo command-ok > result.txt", List.of())), "s");
        run = service.execute("s", "", listener, ignored -> {});
        assertEquals(Status.COMPLETED, run.status());
        assertEquals(1, run.step("build").attempts());
        assertTrue(Files.readString(root.resolve("result.txt")).contains("command-ok"));
        assertTrue(run.step("build").evidence().getFirst().startsWith("PASS"));
    }
    @Test void taskToolUsesConfiguredSubAgentBudget() throws Exception {
        AtomicInteger received = new AtomicInteger();
        var task = new TaskTool(request -> {
            received.set(request.maxRounds());
            return new SubAgentRunner.Report(true, "done", 1, 0, 0, null);
        }, 37);
        task.setToolSource(() -> List.of(new ReadFileTool(workspace)));
        assertTrue(task.execute(Map.of("prompt", "调查文件", "description", "读取")).success());
        assertEquals(37, received.get());
    }
    @Test void nonzeroCommandBlocksEvenIfItsAcceptanceFileAlreadyExists() throws Exception {
        Files.writeString(root.resolve("result.txt"), "command-ok");
        var service = service(noModel(), HookRunner.NONE, PermissionMode.AUTO, null);
        service.create(plan(command("bad", "exit 7", List.of())), "s");
        var run = service.execute("s", "", listener, ignored -> {});
        assertEquals(Status.BLOCKED, run.status()); assertEquals(1, run.step("bad").attempts());
        assertTrue(run.step("bad").summary().contains("exitCode=7"));
        assertTrue(run.step("bad").evidence().isEmpty());
    }
    @Test void readOnlyPermissionAndToolHookBothPreventCommandWrites() throws Exception {
        var service = service(noModel(), HookRunner.NONE, PermissionMode.READ_ONLY, null);
        service.create(plan(command("blocked", "echo command-ok > result.txt", List.of())), "s");
        assertEquals(Status.BLOCKED, service.execute("s", "", listener, ignored -> {}).status());
        assertFalse(Files.exists(root.resolve("result.txt")));
        var hooks = new HookRunner(List.of(hook(HookEvent.PRE_TOOL_USE, c -> HookDecision.block("拒绝工具"))));
        service = service(noModel(), hooks, PermissionMode.AUTO, null);
        service.create(plan(command("blocked", "echo command-ok > result.txt", List.of())), "s");
        assertTrue(service.execute("s", "", listener, ignored -> {}).step("blocked").summary().contains("拒绝工具"));
        assertFalse(Files.exists(root.resolve("result.txt")));
    }
    @Test void lifecycleOrderAndPayloadReflectPersistedSuccess() throws Exception {
        List<HookContext> events = new ArrayList<>();
        List<Hook> hooks = new ArrayList<>();
        for (var event : List.of(HookEvent.WORKFLOW_START, HookEvent.STEP_START, HookEvent.STEP_PASSED, HookEvent.WORKFLOW_END))
            hooks.add(hook(event, c -> { events.add(c); return HookDecision.allow(); }));
        var service = service(noModel(), new HookRunner(hooks), PermissionMode.AUTO, null);
        var created = service.create(plan(command("build", "echo command-ok > result.txt", List.of())), "s");
        service.execute("s", "", listener, ignored -> {});
        assertEquals(List.of(HookEvent.WORKFLOW_START, HookEvent.STEP_START, HookEvent.STEP_PASSED, HookEvent.WORKFLOW_END),
                events.stream().map(HookContext::event).toList());
        assertEquals(created.id(), events.get(1).workflowId()); assertEquals("build", events.get(1).stepId());
        assertEquals(1, events.get(1).attempt()); assertEquals("COMPLETED", events.getLast().status());
        var json = PlanValidator.JSON.readTree(events.get(1).toJson());
        assertEquals("build", json.path("step_id").asText()); assertEquals(created.id(), json.path("workflow_id").asText());
        assertTrue(new CommandHook(HookEvent.STEP_START, "build", "exit 0", 1, root).matches(events.get(1)));
    }
    @Test void toolHooksInheritWorkflowIdentityWithoutChangingToolMatchers() throws Exception {
        List<HookContext> seen = new ArrayList<>();
        var hooks = new HookRunner(List.of(hook(HookEvent.PRE_TOOL_USE, c -> { seen.add(c); return HookDecision.allow(); })));
        var service = service(noModel(), hooks, PermissionMode.AUTO, null);
        var created = service.create(plan(command("build", "echo command-ok > result.txt", List.of())), "s");
        service.execute("s", "", listener, ignored -> {});
        assertEquals(2, seen.size());
        assertTrue(seen.stream().allMatch(c -> created.id().equals(c.workflowId()) && "build".equals(c.stepId())));
        assertTrue(new CommandHook(HookEvent.PRE_TOOL_USE, "workflow_command", "exit 0", 1, root).matches(seen.getFirst()));
        assertNull(HookContext.beforeTool("read_file", Map.of()).workflowId());
    }
    @Test void startHooksCanBlockBeforeAnyAttemptAndNotificationsCannotUndoSuccess() throws Exception {
        for (HookEvent event : List.of(HookEvent.WORKFLOW_START, HookEvent.STEP_START)) {
            var hooks = new HookRunner(List.of(hook(event, c -> HookDecision.fault("策略故障"))));
            var service = service(noModel(), hooks, PermissionMode.AUTO, null);
            service.create(plan(command("gate", "echo command-ok > result.txt", List.of())), "s");
            var run = service.execute("s", "", listener, ignored -> {});
            assertEquals(Status.BLOCKED, run.status()); assertEquals(0, run.step("gate").attempts());
            assertFalse(Files.exists(root.resolve("result.txt")));
        }
        var service = service(noModel(), new HookRunner(List.of(hook(HookEvent.STEP_PASSED, c -> HookDecision.block("通知失败")),
                hook(HookEvent.WORKFLOW_END, c -> HookDecision.fault("通知故障")))), PermissionMode.AUTO, null);
        service.create(plan(command("pass", "echo command-ok > result.txt", List.of())), "s");
        assertEquals(Status.COMPLETED, service.execute("s", "", listener, ignored -> {}).status());
    }
    @Test void roleAndSkillsAreInjectedAndReadonlyRoleCannotGetWriteTool() throws Exception {
        Files.createDirectories(root.resolve("skills"));
        Files.writeString(root.resolve("skills/java-style.md"), "---\nname: java-style\ndescription: 规范\n---\n固定规范：拒绝空白参数。");
        var skills = SkillStore.scan(root.resolve("none"), root.resolve("skills"));
        List<List<ChatMessage>> messages = new ArrayList<>(); List<List<ToolDefinition>> definitions = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        LlmProvider provider = new LlmProvider() {
            @Override public ChatResponse chat(List<ChatMessage> m, List<ToolDefinition> t) {
                messages.add(m); definitions.add(t);
                if (calls.getAndIncrement() == 0) return new ChatResponse(null, "tool_calls", null,
                        List.of(new ToolCall("write", "write_file", "{\"path\":\"forbidden\",\"content\":\"bad\"}")));
                return new ChatResponse("调查完成", "stop", null);
            }
            @Override public String modelName() { return "test"; }
            @Override public String providerName() { return "test"; }
        };
        Files.writeString(root.resolve("result.txt"), "command-ok");
        var step = agent("review", "reviewer", List.of("java-style"), 0);
        var service = service(provider, HookRunner.NONE, PermissionMode.AUTO, skills);
        service.create(plan(step), "s");
        assertEquals(Status.COMPLETED, service.execute("s", "项目提示", listener, ignored -> {}).status());
        assertTrue(messages.getFirst().getFirst().content().contains("拒绝空白参数"));
        assertTrue(messages.getFirst().getFirst().content().contains("reviewer"));
        assertTrue(definitions.getFirst().stream().noneMatch(t -> t.name().equals("write_file")));
        assertFalse(Files.exists(root.resolve("forbidden")));
    }
    @Test void missingOrOversizedSkillsRejectBeforeReplacingCurrentPlan() throws Exception {
        var skills = SkillStore.scan(root.resolve("none"), root.resolve("skills"));
        var service = service(noModel(), HookRunner.NONE, PermissionMode.AUTO, skills);
        var original = service.create(plan(command("a", "exit 0", List.of())), "s");
        assertThrows(IllegalArgumentException.class, () -> service.create(plan(agent("a", "coder", List.of("missing"), 0)), "s"));
        assertEquals(original, service.current("s"));
        Files.createDirectories(root.resolve("skills"));
        Files.writeString(root.resolve("skills/large.md"), "---\nname: large\ndescription: large\n---\n" + "x".repeat(25000));
        var large = SkillStore.scan(root.resolve("none"), root.resolve("skills"));
        assertThrows(IllegalArgumentException.class, () -> large.resolveBodies(List.of("large")));
    }
    @Test void stepBudgetOnlyNarrowsGlobalBudget() throws Exception {
        var script = PlanValidator.JSON.readTree("[{\"toolCalls\":[{\"name\":\"read_file\",\"arguments\":{\"path\":\"result.txt\"}}]},{\"content\":\"done\"}]");
        Files.writeString(root.resolve("result.txt"), "command-ok");
        var service = service(new ScriptedProvider(script), HookRunner.NONE, PermissionMode.AUTO, null);
        service.create(plan(agent("limited", "researcher", List.of(), 1)), "s");
        var run = service.execute("s", "", listener, ignored -> {});
        assertEquals(Status.BLOCKED, run.status()); assertTrue(run.step("limited").summary().contains("MAX_ROUNDS"));
    }
    @Test void protocolRejectsRoleEscalationAndMixedCommandMetadata() {
        var review = new PlanSpec.Step("a", "审查", List.of(), List.of(), "检查", List.of(check()), "agent", "reviewer", "full", List.of(), 0, null, 0);
        assertThrows(IllegalArgumentException.class, () -> PlanValidator.validate(plan(review), workspace));
        var mixed = new PlanSpec.Step("a", "命令", List.of(), List.of(), "检查", List.of(check()), "command", "coder", null, List.of(), 0, "exit 0", 5);
        assertThrows(IllegalArgumentException.class, () -> PlanValidator.validate(plan(mixed), workspace));
    }
    @Test void typedTemplateEscapesJsonAndRejectsMissingUnknownAndPathTraversal() throws Exception {
        String template = """
                {"name":"sample","parameters":{"topic":{"type":"text"},"file":{"type":"path","defaultValue":"result.txt"}},
                 "plan":{"goal":"${topic}","steps":[{"id":"a","description":"read ${file}","acceptanceCriteria":"exists",
                 "checks":[{"type":"file_exists","path":"${file}"}]}]}}
                """;
        String text = "带引号 \" 和 JSON { }";
        PlanSpec expanded = WorkflowTemplate.instantiate(template, Map.of("topic", text), workspace);
        assertEquals(text, expanded.goal()); assertEquals(1, expanded.steps().size());
        assertThrows(IOException.class, () -> WorkflowTemplate.instantiate(template, Map.of(), workspace));
        assertThrows(IOException.class, () -> WorkflowTemplate.instantiate(template, Map.of("topic", "x", "extra", "y"), workspace));
        assertThrows(IllegalArgumentException.class, () -> WorkflowTemplate.instantiate(template, Map.of("topic", "x", "file", "../outside"), workspace));
    }
    @Test void templateCommandInterpolationOnlyAcceptsRestrictedTokens() throws Exception {
        String template = """
                {"name":"cmd","parameters":{"value":{"type":"token"}},"plan":{"goal":"command",
                "steps":[{"id":"a","description":"cmd","type":"command","command":"echo ${value}","timeoutSeconds":5,
                "acceptanceCriteria":"check","checks":[{"type":"file_exists","path":"result.txt"}]}]}}
                """;
        assertEquals("echo safe", WorkflowTemplate.instantiate(template, Map.of("value", "safe"), workspace).steps().getFirst().command());
        for (String bad : List.of("x & echo bad", "x;echo", "$(whoami)", "%PATH%", "x\ny", "${nested}"))
            assertThrows(IOException.class, () -> WorkflowTemplate.instantiate(template, Map.of("value", bad), workspace));
        assertThrows(IOException.class, () -> WorkflowTemplate.instantiate(template.replace("\"token\"", "\"text\""), Map.of("value", "safe"), workspace));
    }

    private WorkflowService service(LlmProvider provider, HookRunner hooks, PermissionMode mode, SkillStore skills) {
        ToolRegistry tools = new ToolRegistry(new DefaultPermissionManager(mode, workspace), hooks);
        tools.register(new ReadFileTool(workspace)); tools.register(new WriteFileTool(workspace));
        var executor = new AgentStepExecutor(provider, tools, false, 64000, new RuleBasedCompressor(), 30,
                skills == null ? names -> { if (!names.isEmpty()) throw new IllegalArgumentException("missing"); return ""; } : skills::resolveBodies);
        WorkflowStore store = new WorkflowStore(root.resolve("runs" + UUID.randomUUID()), workspace);
        var engine = new WorkflowEngine(store, new MixedStepExecutor(workspace, tools, executor),
                new WorkflowVerifier(workspace, new DefaultPermissionManager(mode, workspace), hooks), hooks);
        return new WorkflowService(workspace, store, null, engine);
    }
    private static PlanSpec plan(PlanSpec.Step... steps) { return new PlanSpec("整合测试", List.of(), List.of(steps)); }
    private static PlanSpec.Check check() { return new PlanSpec.Check("file_contains", "result.txt", "command-ok", null, 0); }
    private static PlanSpec.Step command(String id, String command, List<String> deps) {
        return new PlanSpec.Step(id, "执行 " + id, deps, List.of(), "检查真实文件", List.of(check()), "command", "general", null, List.of(), 0, command, 5);
    }
    private static PlanSpec.Step agent(String id, String role, List<String> skills, int rounds) {
        return new PlanSpec.Step(id, "调查", List.of(), List.of(), "检查", List.of(check()), "agent", role, null, skills, rounds, null, 0);
    }
    private static Hook hook(HookEvent event, java.util.function.Function<HookContext, HookDecision> action) {
        return new Hook() {
            @Override public HookEvent event() { return event; }
            @Override public boolean matches(HookContext c) { return true; }
            @Override public HookDecision run(HookContext c) { return action.apply(c); }
        };
    }
    private static LlmProvider noModel() {
        return new LlmProvider() {
            @Override public ChatResponse chat(List<ChatMessage> m, List<ToolDefinition> t) { throw new AssertionError("命令步骤不应调用模型"); }
            @Override public String providerName() { return "none"; }
            @Override public String modelName() { return "none"; }
        };
    }
}
