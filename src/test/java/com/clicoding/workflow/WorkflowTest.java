package com.clicoding.workflow;

import com.clicoding.agent.*;
import com.clicoding.hook.HookRunner;
import com.clicoding.llm.*;
import com.clicoding.llm.ChatResponse.Usage;
import com.clicoding.tool.*;
import com.clicoding.tool.impl.WriteFileTool;
import com.clicoding.trace.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static com.clicoding.workflow.WorkflowRun.*;

/** 用真实临时文件、真实子进程和脚本模型验证计划到恢复的闭环，不调用付费接口。 */
class WorkflowTest {
    @TempDir Path root;
    private final AgentListener listener = new AgentListener() {};
    private Workspace workspace;
    @BeforeEach void setup() { workspace = new Workspace(root); }
    @AfterEach void clearInterrupt() { Thread.interrupted(); }

    @Test void rejectsDuplicateMissingAndCyclicDependencies() {
        var a = step("a", List.of(), exists("a.txt"));
        assertThrows(IllegalArgumentException.class, () -> PlanValidator.validate(plan(a, a), workspace));
        assertThrows(IllegalArgumentException.class, () -> PlanValidator.validate(plan(step("b", List.of("missing"), exists("b.txt"))), workspace));
        assertThrows(IllegalArgumentException.class, () -> PlanValidator.validate(plan(step("a", List.of("b"), exists("a.txt")),
                step("b", List.of("a"), exists("b.txt"))), workspace));
    }
    @Test void rejectsEscapesEmptyChecksAndUnknownFields() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> PlanValidator.validate(plan(step("a", List.of(), exists("../secret"))), workspace));
        assertThrows(IllegalArgumentException.class, () -> PlanValidator.validate(plan(step("a", List.of())), workspace));
        String json = PlanValidator.JSON.writeValueAsString(plan(step("a", List.of(), exists("a.txt"))));
        assertThrows(IOException.class, () -> PlanValidator.parse(json.substring(0, json.length() - 1) + ",\"status\":\"COMPLETED\"}", workspace));
        assertThrows(IOException.class, () -> PlanValidator.parse(json + " {}", workspace));
        assertThrows(IOException.class, () -> PlanValidator.parse("{\"goal\":\"one\",\"goal\":\"two\"}", workspace));
    }
    @Test void rejectsUnboundedCommandAndUnsupportedCheck() {
        assertThrows(IllegalArgumentException.class, () -> PlanValidator.validate(plan(step("a", List.of(), command("exit 0", 121))), workspace));
        assertThrows(IllegalArgumentException.class, () -> PlanValidator.validate(plan(step("a", List.of(), new PlanSpec.Check("llm_judge", null, null, null, 0))), workspace));
    }
    @Test void executesDependencyOrderEvenWhenPlanOrderIsReversed() throws Exception {
        var spec = plan(step("b", List.of("a"), contains("b.txt", "second")), step("a", List.of(), contains("a.txt", "first")));
        List<String> order = new ArrayList<>();
        StepExecutor exec = (p, s, completed, feedback, prompt, l) -> {
            order.add(s.id());
            if (s.id().equals("b")) assertEquals("a", completed.getFirst().id());
            write(s.id() + ".txt", s.id().equals("a") ? "first" : "second");
            return AgentResult.completed("done " + s.id(), 1);
        };
        WorkflowService service = service(null, exec, auto());
        service.create(spec, "session");
        var run = service.execute("session", "project rules", listener, ignored -> {});
        assertEquals(List.of("a", "b"), order);
        assertEquals(Status.COMPLETED, run.status());
        assertTrue(run.steps().stream().allMatch(s -> s.evidence().getFirst().startsWith("PASS")));
        assertEquals(1, run.step("a").attempts());
    }
    @Test void modelClaimWithoutArtifactsNeverCountsAsCompletion() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        WorkflowService service = service(null, (p, s, c, f, r, l) -> {
            calls.incrementAndGet(); return AgentResult.completed("全部成功", 1);
        }, auto());
        service.create(plan(step("a", List.of(), exists("missing")), step("b", List.of("a"), exists("b"))), "s");
        var run = service.execute("s", "", listener, ignored -> {});
        assertEquals(Status.BLOCKED, run.status());
        assertEquals(2, calls.get());
        assertEquals(StepStatus.PENDING, run.step("b").status());
        assertTrue(run.step("a").evidence().getFirst().startsWith("FAIL"));
    }
    @Test void allowsOneRepairWithUnchangedChecksAndFailureFeedback() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        var spec = plan(step("a", List.of(), contains("a.txt", "correct")));
        WorkflowService service = service(null, (p, s, c, f, r, l) -> {
            assertEquals(spec, p);
            if (attempts.incrementAndGet() == 2) assertTrue(f.contains("未包含预期文本"));
            write("a.txt", attempts.get() == 1 ? "wrong" : "correct");
            return AgentResult.completed("完成", 1);
        }, auto());
        service.create(spec, "s");
        var run = service.execute("s", "", listener, ignored -> {});
        assertEquals(Status.COMPLETED, run.status());
        assertEquals(2, run.step("a").attempts());
    }
    @Test void incompleteAgentAndExceptionsDoNotTriggerRepair() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        WorkflowService service = service(null, (p, s, c, f, r, l) -> {
            calls.incrementAndGet(); return AgentResult.of(AgentResult.Status.MAX_ROUNDS, "", 10, "limit");
        }, auto());
        service.create(plan(step("a", List.of(), exists("a"))), "s");
        assertEquals(Status.BLOCKED, service.execute("s", "", listener, ignored -> {}).status());
        assertEquals(1, calls.get());
        WorkflowService broken = service(null, (p, s, c, f, r, l) -> { throw new IllegalStateException("offline"); }, auto());
        broken.create(plan(step("a", List.of(), exists("a"))), "s");
        assertTrue(broken.execute("s", "", listener, ignored -> {}).step("a").summary().contains("offline"));
    }
    @Test void cancelledExecutionPersistsBlockedAndRetainsInterrupt() throws Exception {
        WorkflowService service = service(root.resolve("journal"), (p, s, c, f, r, l) -> {
            write("a.txt", "partial"); Thread.currentThread().interrupt();
            return AgentResult.of(AgentResult.Status.CANCELLED, "", 1, "cancelled");
        }, auto());
        var created = service.create(plan(step("a", List.of(), exists("a.txt"))), "s");
        var run = service.execute("s", "", listener, ignored -> {});
        assertEquals(Status.BLOCKED, run.status());
        assertTrue(Thread.currentThread().isInterrupted()); Thread.interrupted();
        assertEquals(StepStatus.BLOCKED, new WorkflowStore(root.resolve("journal"), workspace).read(created.id()).step("a").status());
        assertEquals("partial", Files.readString(root.resolve("a.txt")));
    }
    @Test void commandUsesRealExitCodeAndPermissionsCanBlockWithoutExecution() throws Exception {
        var checks = new WorkflowVerifier(workspace, auto(), HookRunner.NONE);
        var failure = checks.verify(step("a", List.of(), command("exit 7", 5)), listener);
        assertFalse(failure.passed()); assertTrue(failure.retryable());
        assertTrue(failure.evidence().getFirst().contains("exitCode=7"));
        assertTrue(checks.verify(step("a", List.of(), command("exit 0", 5)), listener).passed());
        var denied = new WorkflowVerifier(workspace, new DefaultPermissionManager(PermissionMode.READ_ONLY, workspace), HookRunner.NONE)
                .verify(step("a", List.of(), command("echo forbidden > forbidden.txt", 5)), listener);
        assertFalse(denied.passed()); assertFalse(denied.retryable());
        assertFalse(Files.exists(root.resolve("forbidden.txt")));
    }
    @Test void commandPermissionDenialBlocksWorkflowWithoutRepair() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        WorkflowService service = service(null, (p, s, c, f, r, l) -> { calls.incrementAndGet(); return AgentResult.completed("done", 1); },
                new DefaultPermissionManager(PermissionMode.READ_ONLY, workspace));
        service.create(plan(step("a", List.of(), command("exit 0", 5))), "s");
        assertEquals(Status.BLOCKED, service.execute("s", "", listener, ignored -> {}).status());
        assertEquals(1, calls.get());
    }
    @Test void verificationHooksCanBlockCommandsBeforeTheyStart() throws Exception {
        var hook = new com.clicoding.hook.Hook() {
            @Override public com.clicoding.hook.HookEvent event() { return com.clicoding.hook.HookEvent.PRE_TOOL_USE; }
            @Override public boolean matches(com.clicoding.hook.HookContext context) { return true; }
            @Override public com.clicoding.hook.HookDecision run(com.clicoding.hook.HookContext context) {
                return com.clicoding.hook.HookDecision.block("测试策略拒绝");
            }
        };
        var verification = new WorkflowVerifier(workspace, auto(), new HookRunner(List.of(hook)))
                .verify(step("a", List.of(), command("echo forbidden > forbidden.txt", 5)), listener);
        assertFalse(verification.passed()); assertFalse(verification.retryable());
        assertTrue(verification.evidence().getFirst().contains("测试策略拒绝"));
        assertFalse(Files.exists(root.resolve("forbidden.txt")));
    }
    @Test void verificationEvidenceIsBoundedIncludingLargeCheckLabels() throws Exception {
        String value = "x".repeat(4096);
        write("a", "y");
        var result = new WorkflowVerifier(workspace, auto(), HookRunner.NONE).verify(step("a", List.of(), contains("a", value)), listener);
        assertFalse(result.passed()); assertTrue(result.evidence().getFirst().length() <= 6000);
    }
    @Test void commandTimeoutCannotPassVerification() throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", com.clicoding.os.ShellSupport.isWindows() ? "java.exe" : "java").toString();
        Files.writeString(root.resolve("Sleep.java"), "class Sleep { public static void main(String[] args) throws Exception { Thread.sleep(20000); } }");
        var result = new WorkflowVerifier(workspace, auto(), HookRunner.NONE)
                .verify(step("a", List.of(), command("\"" + java + "\" Sleep.java", 1)), listener);
        assertFalse(result.passed()); assertTrue(result.evidence().getFirst().contains("timedOut=true"));
    }
    @Test void verificationRefusesToReadOversizedFiles() throws Exception {
        Files.writeString(root.resolve("large"), "x".repeat(262_145));
        var result = new WorkflowVerifier(workspace, auto(), HookRunner.NONE).verify(step("a", List.of(), contains("large", "x")), listener);
        assertFalse(result.passed()); assertTrue(result.evidence().getFirst().contains("256 KiB"));
    }
    @Test void realAgentToolsUseExistingPermissionsAndSeparateStepContexts() throws Exception {
        QueueProvider provider = new QueueProvider(tools("write_file", "{\"path\":\"a.txt\",\"content\":\"verified\"}"), text("done"));
        ToolRegistry registry = new ToolRegistry(auto()); registry.register(new WriteFileTool(workspace));
        var executor = new AgentStepExecutor(provider, registry, false, 64000, new RuleBasedCompressor());
        WorkflowService service = service(null, executor, auto());
        service.create(plan(step("a", List.of(), contains("a.txt", "verified"))), "s");
        var run = service.execute("s", "遵守项目约定", listener, ignored -> {});
        assertEquals(Status.COMPLETED, run.status());
        assertEquals("verified", Files.readString(root.resolve("a.txt")));
        assertTrue(provider.requests.getFirst().getFirst().content().contains("遵守项目约定"));
    }
    @Test void readonlyInvestigationExposesOnlyFourLocalToolsAndRejectsWrites() throws Exception {
        String json = PlanValidator.JSON.writeValueAsString(plan(step("a", List.of(), exists("a.txt"))));
        QueueProvider provider = new QueueProvider(tools("write_file", "{\"path\":\"forbidden\",\"content\":\"bad\"}"), text("调查结论"), text(json));
        PlanSpec result = new PlanGenerator(provider, workspace, 64000).generate("添加文件", "rules", listener);
        assertEquals("a", result.steps().getFirst().id());
        assertEquals(Set.of("read_file", "list_dir", "glob", "grep"), new HashSet<>(provider.definitions.getFirst()));
        assertTrue(provider.requests.get(1).stream().anyMatch(m -> m.role() == Role.TOOL && m.content().contains("不存在名为 write_file")));
        assertTrue(provider.definitions.getLast().isEmpty()); assertEquals(3072, provider.boundedLimit);
        assertFalse(Files.exists(root.resolve("forbidden")));
    }
    @Test void readonlyInvestigationCannotReadOutsideWorkspace() throws Exception {
        String json = PlanValidator.JSON.writeValueAsString(plan(step("a", List.of(), exists("a.txt"))));
        QueueProvider provider = new QueueProvider(tools("read_file", "{\"path\":\"../outside-secret\"}"), text("调查"), text(json));
        new PlanGenerator(provider, workspace, 64000).generate("任务", "", listener);
        assertTrue(provider.requests.get(1).stream().anyMatch(m -> m.role() == Role.TOOL && m.content().contains("只允许读取当前工作区")));
    }
    @Test void truncatedOrInvalidStructuredResponseIsNotAccepted() {
        QueueProvider truncated = new QueueProvider(text("调查"), new ChatResponse("{}", "length", Usage.EMPTY));
        assertThrows(IOException.class, () -> new PlanGenerator(truncated, workspace, 64000).generate("task", "", listener));
        QueueProvider invalid = new QueueProvider(text("调查"), text("not json"));
        assertThrows(IOException.class, () -> new PlanGenerator(invalid, workspace, 64000).generate("task", "", listener));
    }
    @Test void defaultPlanningCanInvestigateBeyondSixRounds() throws Exception {
        List<ChatResponse> replies = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            write("source" + i, "evidence " + i);
            replies.add(tools("read_file", "{\"path\":\"source" + i + "\"}"));
        }
        replies.add(text("已调查八个文件"));
        replies.add(text(PlanValidator.JSON.writeValueAsString(plan(step("a", List.of(), exists("a"))))));
        QueueProvider provider = new QueueProvider(replies.toArray(ChatResponse[]::new));
        assertEquals("a", new PlanGenerator(provider, workspace, 64000).generate("阅读相关模块", "", listener).steps().getFirst().id());
        assertEquals(10, provider.requests.size());
    }
    @Test void investigationReservesLastRoundForSummaryAndPersistsCoverageWarning() throws Exception {
        write("first", "first evidence"); write("second", "last tool evidence");
        QueueProvider provider = new QueueProvider(tools("read_file", "{\"path\":\"first\"}"),
                tools("read_file", "{\"path\":\"second\"}"), text("调查有限，尚有模块未读"),
                text(PlanValidator.JSON.writeValueAsString(plan(step("a", List.of(), exists("a"))))));
        PlanSpec result = new PlanGenerator(provider, workspace, 64000, 3).generate("阅读整个项目", "", listener);
        assertEquals(4, provider.requests.size());
        assertTrue(provider.definitions.get(2).isEmpty());
        assertTrue(provider.requests.get(2).stream().anyMatch(m -> m.role() == Role.TOOL && m.content().contains("last tool evidence")));
        assertTrue(result.constraints().stream().anyMatch(c -> c.contains("未保证覆盖整个项目")));
        assertTrue(provider.requests.get(3).getLast().content().contains("未保证覆盖整个项目"));
    }
    @Test void summaryCannotExecuteUnexpectedToolCallsOrAcceptTruncatedResponse() {
        for (ChatResponse summary : List.of(tools("read_file", "{\"path\":\"unexpected\"}"),
                new ChatResponse("partial", "length", Usage.EMPTY))) {
            QueueProvider provider = new QueueProvider(textToolForMissing(), summary);
            assertThrows(IOException.class, () -> new PlanGenerator(provider, workspace, 64000, 2).generate("task", "", listener));
            assertEquals(2, provider.requests.size());
        }
    }
    private static ChatResponse textToolForMissing() { return tools("read_file", "{\"path\":\"missing\"}"); }
    @Test void stepExecutorCanRunBeyondTenRoundsAndHonorsExplicitLimit() {
        List<ChatResponse> replies = new ArrayList<>();
        for (int i = 0; i < 12; i++) replies.add(tools("write_file", "{\"path\":\"file" + i + "\",\"content\":\"ok\"}"));
        replies.add(text("done"));
        QueueProvider provider = new QueueProvider(replies.toArray(ChatResponse[]::new));
        ToolRegistry registry = new ToolRegistry(auto()); registry.register(new WriteFileTool(workspace));
        var step = step("a", List.of(), exists("file11"));
        var result = new AgentStepExecutor(provider, registry, false, 64000, new RuleBasedCompressor())
                .execute(plan(step), step, List.of(), "", "", listener);
        assertTrue(result.isCompleted()); assertEquals(13, result.rounds());
        QueueProvider limited = new QueueProvider(replies.toArray(ChatResponse[]::new));
        var stopped = new AgentStepExecutor(limited, registry, false, 64000, new RuleBasedCompressor(), 2)
                .execute(plan(step), step, List.of(), "", "", listener);
        assertEquals(AgentResult.Status.MAX_ROUNDS, stopped.status()); assertEquals(2, limited.requests.size());
    }
    @Test void saveReloadAndExplicitRetrySkipAlreadyPassedDependencies() throws Exception {
        Path dir = root.resolve("journal");
        List<String> calls = new ArrayList<>();
        StepExecutor executor = (p, s, c, f, r, l) -> {
            if (calls.size() == 3) assertTrue(f.contains("文件不存在"), "显式重试也需要上次失败证据");
            calls.add(s.id()); if (s.id().equals("a")) write("a", "exists"); return AgentResult.completed("done", 1);
        };
        var service = service(dir, executor, auto());
        var created = service.create(plan(step("a", List.of(), exists("a")), step("b", List.of("a"), exists("b"))), "old");
        assertEquals(Status.BLOCKED, service.execute("old", "", listener, ignored -> {}).status());
        assertEquals(List.of("a", "b", "b"), calls);
        var restored = service(dir, executor, auto());
        assertNull(restored.current("new"));
        assertEquals(Status.BLOCKED, restored.resume(created.id(), "new").status());
        restored.execute("new", "", listener, ignored -> {});
        assertEquals(3, calls.size());
        write("b", "manual fix"); restored.retry("new", "b");
        assertEquals(Status.COMPLETED, restored.execute("new", "", listener, ignored -> {}).status());
        assertEquals(List.of("a", "b", "b", "b"), calls);
        assertTrue(Files.readString(service.store().file(created.id())).contains("verification_failed"));
    }
    @Test void crashedRunningStepIsBlockedOnResumeAndNeverAutomaticallyReplayed() throws Exception {
        WorkflowStore store = new WorkflowStore(root.resolve("journal"), workspace);
        var run = WorkflowRun.create(plan(step("a", List.of(), exists("a"))), "old", root.toString());
        store.append("plan_created", run);
        var running = run.update(new StepRun("a", StepStatus.RUNNING, 1, "", List.of()), Status.RUNNING);
        store.append("step_started", running);
        AtomicInteger calls = new AtomicInteger();
        var restored = service(root.resolve("journal"), (p, s, c, f, r, l) -> { calls.incrementAndGet(); return AgentResult.completed("", 1); }, auto());
        assertEquals(StepStatus.BLOCKED, restored.resume(run.id(), "new").step("a").status());
        assertEquals(Status.BLOCKED, restored.execute("new", "", listener, ignored -> {}).status());
        assertEquals(0, calls.get());
    }
    @Test void tornLastLineIsIgnoredAndRemovedBeforeAppend() throws Exception {
        WorkflowStore store = new WorkflowStore(root.resolve("journal"), workspace);
        var run = WorkflowRun.create(plan(step("a", List.of(), exists("a"))), "s", root.toString());
        store.append("plan_created", run);
        Files.writeString(store.file(run.id()), "{\"torn", StandardOpenOption.APPEND);
        assertEquals(run, store.read(run.id()));
        store.append("workflow_resumed", run.recovered("new"));
        assertEquals(2, store.read(run.id()).version());
        assertFalse(Files.readString(store.file(run.id())).contains("torn"));
    }
    @Test void storeRejectsWorkspaceMismatchCorruptionAndInvalidIds() throws Exception {
        WorkflowStore store = new WorkflowStore(root.resolve("journal"), workspace);
        var run = WorkflowRun.create(plan(step("a", List.of(), exists("a"))), "s", root.toString());
        store.append("plan_created", run);
        assertThrows(IOException.class, () -> new WorkflowStore(root.resolve("journal"), new Workspace(root.resolve("other"))).read(run.id()));
        assertThrows(IllegalArgumentException.class, () -> store.read("../secret"));
        Files.writeString(store.file(run.id()), "broken\n", StandardOpenOption.APPEND);
        assertThrows(IOException.class, () -> store.read(run.id()));
    }
    @Test void leaseAndVersionCheckPreventConcurrentOrStaleExecution() throws Exception {
        var service = service(root.resolve("journal"), (p, s, c, f, r, l) -> { fail("不能执行过期计划"); return null; }, auto());
        var run = service.create(plan(step("a", List.of(), exists("a"))), "s");
        try (var lease = service.store().lease(run.id())) { assertThrows(IOException.class, () -> service.store().lease(run.id())); }
        service.store().append("workflow_resumed", run.recovered("other"));
        assertThrows(IOException.class, () -> service.execute("s", "", listener, ignored -> {}));
    }
    @Test void storageFailureStopsBeforeAnyAgentSideEffects() throws Exception {
        Path dir = root.resolve("journal");
        AtomicInteger calls = new AtomicInteger();
        var service = service(dir, (p, s, c, f, r, l) -> { calls.incrementAndGet(); return AgentResult.completed("", 1); }, auto());
        var run = service.create(plan(step("a", List.of(), exists("a"))), "s");
        Files.delete(service.store().file(run.id())); Files.delete(dir.resolve(run.id() + ".lock")); Files.delete(dir); Files.writeString(dir, "not directory");
        assertThrows(IOException.class, () -> service.execute("s", "", listener, ignored -> {}));
        assertEquals(0, calls.get());
    }
    @Test void noSessionKeepsOnlyMemoryAndSessionSelectionsAreIsolated() throws Exception {
        var service = service(null, (p, s, c, f, r, l) -> AgentResult.completed("", 1), auto());
        var run = service.create(plan(step("a", List.of(), exists("a"))), "first");
        assertNull(service.store().file(run.id())); assertNull(service.current("second"));
        assertEquals(run, service.store().list().getFirst());
        try (var files = Files.list(root)) { assertEquals(0, files.count()); }
    }
    @Test void importIsValidatedBeforeReplacingCurrentPlan() throws Exception {
        var service = service(null, (p, s, c, f, r, l) -> AgentResult.completed("", 1), auto());
        var plan = plan(step("a", List.of(), exists("a")));
        Files.writeString(root.resolve("plan.json"), PlanValidator.JSON.writeValueAsString(plan));
        var original = service.importPlan("plan.json", "s");
        assertEquals(plan, original.plan());
        Files.writeString(root.resolve("plan.json"), "not json");
        assertThrows(IOException.class, () -> service.importPlan("plan.json", "s"));
        assertEquals(original, service.current("s"));
        assertThrows(IllegalArgumentException.class, () -> service.importPlan("../plan.json", "s"));
    }
    @Test void commandRegistryIncludesPlanWorkflowHelpAndRejectsDuplicates() {
        var service = service(null, (p, s, c, f, r, l) -> AgentResult.completed("", 1), auto());
        var commands = new com.clicoding.cli.command.CommandRegistry();
        for (String name : List.of("/plan", "/execute", "/workflow"))
            commands.register(new com.clicoding.cli.command.WorkflowCommand(name, service));
        assertEquals(3, commands.helpLines().size());
        assertTrue(commands.helpLines().stream().anyMatch(line -> line.usage().contains("resume")));
        assertThrows(IllegalStateException.class, () -> commands.register(new com.clicoding.cli.command.WorkflowCommand("/plan", service)));
    }
    @Test void tracesConnectWorkflowStepsAgentCallsAndVerification() throws Exception {
        try (TraceLog log = new TraceLog(); var binding = Trace.bind(log)) {
            var service = service(null, (p, s, c, f, r, l) -> { write("a", "ok"); return AgentResult.completed("done", 1); }, auto());
            service.create(plan(step("a", List.of(), exists("a"))), "s");
            assertEquals(Status.COMPLETED, service.execute("s", "", listener, ignored -> {}).status());
            assertEquals(1, ((Number) log.summary(null).get("toolCalls")).intValue());
        }
    }

    private WorkflowService service(Path directory, StepExecutor executor, PermissionManager permissions) {
        WorkflowStore store = new WorkflowStore(directory, workspace);
        return new WorkflowService(workspace, store, null, new WorkflowEngine(store, executor,
                new WorkflowVerifier(workspace, permissions, HookRunner.NONE)));
    }
    private PermissionManager auto() { return new DefaultPermissionManager(PermissionMode.AUTO, workspace); }
    private static PlanSpec plan(PlanSpec.Step... steps) { return new PlanSpec("测试目标", List.of("保留既有行为"), List.of(steps)); }
    private static PlanSpec.Step step(String id, List<String> deps, PlanSpec.Check... checks) {
        return new PlanSpec.Step(id, "实现步骤 " + id, deps, List.of(), "检查指定条件", List.of(checks));
    }
    private static PlanSpec.Check exists(String path) { return new PlanSpec.Check("file_exists", path, null, null, 0); }
    private static PlanSpec.Check contains(String path, String value) { return new PlanSpec.Check("file_contains", path, value, null, 0); }
    private static PlanSpec.Check command(String command, int timeout) { return new PlanSpec.Check("command", null, null, command, timeout); }
    private void write(String path, String content) {
        try { Files.writeString(root.resolve(path), content); } catch (IOException e) { throw new IllegalStateException(e); }
    }
    private static ChatResponse text(String text) { return new ChatResponse(text, "stop", Usage.EMPTY); }
    private static ChatResponse tools(String name, String args) { return new ChatResponse(null, "tool_calls", Usage.EMPTY,
            List.of(new ToolCall("call_" + UUID.randomUUID(), name, args))); }

    /** 记录实际输入，验证阶段工具权限和请求预算，不伪造验收结果。 */
    private static final class QueueProvider implements LlmProvider {
        private final Deque<ChatResponse> queue;
        private final List<List<ChatMessage>> requests = new ArrayList<>();
        private final List<List<String>> definitions = new ArrayList<>();
        private int boundedLimit;
        QueueProvider(ChatResponse... responses) { queue = new ArrayDeque<>(List.of(responses)); }
        @Override public ChatResponse chat(List<ChatMessage> messages, List<ToolDefinition> tools) {
            requests.add(List.copyOf(messages)); definitions.add(tools.stream().map(ToolDefinition::name).toList());
            return queue.removeFirst();
        }
        @Override public ChatResponse chat(List<ChatMessage> messages, List<ToolDefinition> tools, int maxTokens) {
            boundedLimit = maxTokens; return chat(messages, tools);
        }
        @Override public String providerName() { return "offline"; }
        @Override public String modelName() { return "test"; }
    }
}
