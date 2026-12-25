package com.clicoding.memory;

import com.clicoding.agent.*;
import com.clicoding.hook.*;
import com.clicoding.llm.*;
import com.clicoding.tool.*;
import com.clicoding.tool.impl.*;
import com.clicoding.workflow.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 通过真实 AgentLoop 验证跨会话注入、预算、权限及各入口复用，而非只检查存储 API。 */
class MemoryIntegrationTest {
    @TempDir Path root;
    private MemoryService memory;
    private ToolRegistry tools;
    private final AgentListener listener = new AgentListener() {};
    @BeforeEach void setup() throws Exception {
        memory = new MemoryService(new MemoryStore(root.resolve("memory"), root), 4000);
        memory.sessionSource(() -> "source-session");
        tools = registry(PermissionMode.AUTO, HookRunner.NONE);
    }
    @AfterEach void cleanInterrupt() { Thread.interrupted(); }

    @Test void aFreshConversationRecallsSavedKnowledgeWithoutResumingHistory() throws Exception {
        remember("build.test", "使用 mvn test 验证项目", true);
        var first = new Conversation("base", 64000); first.addUser("first-private-question");
        var provider = new Capture(text("answer"));
        new AgentLoop(provider, tools, false, 5, new RuleBasedCompressor(), memory::contextFor).run(first, listener);
        var freshMemory = new MemoryService(new MemoryStore(root.resolve("memory"), root), 4000);
        var second = new Conversation("base", 64000); second.addUser("new task");
        var secondProvider = new Capture(text("answer"));
        new AgentLoop(secondProvider, tools, false, 5, new RuleBasedCompressor(), freshMemory::contextFor).run(second, listener);
        assertTrue(secondProvider.requests.getFirst().getFirst().content().contains("使用 mvn test"));
        assertTrue(secondProvider.requests.getFirst().stream().noneMatch(m -> m.content() != null && m.content().contains("first-private-question")));
        assertEquals(1, secondProvider.requests.size());
    }
    @Test void toolWritesAndForgettingRefreshReferenceBetweenModelRounds() {
        var provider = new Capture(call("save_memory", "{\"key\":\"build.test\",\"content\":\"durable-fact\",\"pinned\":true}"),
                call("save_memory", "{\"action\":\"forget\",\"key\":\"build.test\",\"revision\":1}"), text("done"));
        Conversation conversation = new Conversation("base", 64000); conversation.addUser("remember then forget");
        var result = new AgentLoop(provider, tools, false, 5, new RuleBasedCompressor(), memory::contextFor).run(conversation, listener);
        assertTrue(result.isCompleted());
        assertTrue(provider.requests.get(1).getFirst().content().contains("durable-fact"));
        assertFalse(provider.requests.get(2).getFirst().content().contains("durable-fact"));
        assertTrue(conversation.validate().isEmpty());
    }
    @Test void readonlyPermissionsAndHooksProtectPersistence() throws Exception {
        var readonly = registry(PermissionMode.READ_ONLY, HookRunner.NONE);
        var write = new ToolCall("w", "save_memory", "{\"key\":\"a\",\"content\":\"blocked\"}");
        assertFalse(readonly.execute(write).success()); assertTrue(memory.list().isEmpty());
        var hook = new Hook() {
            @Override public HookEvent event() { return HookEvent.PRE_TOOL_USE; }
            @Override public boolean matches(HookContext context) { return context.toolName().equals("save_memory"); }
            @Override public HookDecision run(HookContext context) { return HookDecision.block("禁止记忆写入"); }
        };
        assertFalse(registry(PermissionMode.AUTO, new HookRunner(List.of(hook))).execute(write).success());
        assertFalse(Files.exists(memory.file()));
        remember("readable", "known fact", false);
        assertTrue(readonly.execute(new ToolCall("r", "search_memory", "{\"action\":\"get\",\"key\":\"readable\"}")).success());
    }
    @Test void referenceIsBudgetedAndCanStopBeforeOversizedRequest() throws Exception {
        remember("large", "中文参考".repeat(200), true);
        var provider = new Capture(text("must not run"));
        Conversation conversation = new Conversation("base", 256); conversation.addUser("task");
        int before = conversation.estimatedTokens();
        var result = new AgentLoop(provider, tools.subset(t -> false), false, 5, new RuleBasedCompressor(), memory::contextFor).run(conversation, listener);
        assertEquals(AgentResult.Status.CONTEXT_EXHAUSTED, result.status());
        assertTrue(conversation.estimatedTokens() > before); assertTrue(provider.requests.isEmpty());
    }
    @Test void referenceReplacementPreservesSummaryButNeverWritesItToMessageSink() {
        List<ChatMessage> stored = new ArrayList<>();
        Conversation conversation = new Conversation("base", 64000, new MessageSink() {
            @Override public void onAppend(ChatMessage message) { stored.add(message); }
        });
        conversation.addUser("task");
        conversation.setReferenceContext("unique-memory-first");
        int tokens = conversation.estimatedTokens();
        conversation.setReferenceContext("unique-memory-first"); assertEquals(tokens, conversation.estimatedTokens());
        conversation.applySummaries(List.of("existing-summary"));
        conversation.setReferenceContext("unique-memory-second");
        assertTrue(conversation.messages().getFirst().content().contains("existing-summary"));
        assertFalse(conversation.messages().getFirst().content().contains("unique-memory-first"));
        assertTrue(stored.stream().noneMatch(m -> m.content().contains("unique-memory")));
        conversation.clear(); assertEquals("base", conversation.messages().getFirst().content());
        Conversation emptyBase = new Conversation("", 64000);
        emptyBase.setReferenceContext("temporary"); emptyBase.clear(); assertTrue(emptyBase.messages().isEmpty());
    }
    @Test void planInvestigationAndWorkflowRoleReceiveSameProjectKnowledge() throws Exception {
        remember("project.fact", "shared-project-fact", true);
        var step = new PlanSpec.Step("read", "read project", List.of(), List.of(), "file exists",
                List.of(new PlanSpec.Check("file_exists", "marker", null, null, 0)), "agent", "researcher", null, List.of(), 0, null, 0);
        PlanSpec plan = new PlanSpec("task", List.of(), List.of(step));
        var planning = new Capture(text("investigated"), text(PlanValidator.JSON.writeValueAsString(plan)));
        new PlanGenerator(planning, new Workspace(root), 64000, 5, memory::contextFor).generate("task", "base", listener);
        assertTrue(planning.requests.getFirst().getFirst().content().contains("shared-project-fact"));
        var workflow = new Capture(text("done"));
        new AgentStepExecutor(workflow, tools, false, 64000, new RuleBasedCompressor(), 10,
                names -> "", memory::contextFor).execute(plan, step, List.of(), "", "base", listener);
        assertTrue(workflow.requests.getFirst().getFirst().content().contains("shared-project-fact"));
        assertTrue(workflow.definitions.getFirst().stream().anyMatch(d -> d.name().equals("search_memory")));
        assertTrue(workflow.definitions.getFirst().stream().noneMatch(d -> d.name().equals("save_memory")));
    }
    @Test void subAgentCanUseMemoryWhileItsConversationStaysIndependent() throws Exception {
        remember("project.fact", "child-shared-fact", true);
        var provider = new Capture(text("child result"));
        var runner = new AgentSubAgentRunner(provider, new DefaultPermissionManager(PermissionMode.AUTO, new Workspace(root)),
                new RuleBasedCompressor(), root, 64000, SubAgentRecorder.NONE, HookRunner.NONE);
        runner.setReferenceSource(memory::contextFor);
        assertTrue(runner.run(new SubAgentRunner.Request("child", "focused task", List.of(new ReadFileTool(new Workspace(root))), 5)).success());
        assertTrue(provider.requests.getFirst().getFirst().content().contains("child-shared-fact"));
        assertEquals(1, provider.requests.getFirst().stream().filter(m -> m.role() == Role.USER).count());
    }
    @Test void defaultLoopsDoNotReadUserMemoryAndLookupCancellationAvoidsProvider() throws Exception {
        remember("fact", "not-for-isolated-evaluation", true);
        var provider = new Capture(text("answer"));
        Conversation isolated = new Conversation("base", 64000); isolated.addUser("task");
        new AgentLoop(provider, tools, false, 5, new RuleBasedCompressor()).run(isolated, listener);
        assertFalse(provider.requests.getFirst().getFirst().content().contains("not-for-isolated-evaluation"));
        var cancelled = new Capture(text("must not run"));
        Conversation conversation = new Conversation("base", 64000); conversation.addUser("task");
        var result = new AgentLoop(cancelled, tools, false, 5, new RuleBasedCompressor(), q -> {
            Thread.currentThread().interrupt(); return "reference";
        }).run(conversation, listener);
        assertEquals(AgentResult.Status.CANCELLED, result.status()); assertTrue(cancelled.requests.isEmpty());
    }
    @Test void failingReferenceSourceClearsPreviouslyInjectedData() {
        var provider = new Capture(text("answer"));
        Conversation conversation = new Conversation("base", 64000); conversation.addUser("task");
        conversation.setReferenceContext("stale-reference");
        new AgentLoop(provider, tools, false, 5, new RuleBasedCompressor(), q -> { throw new IllegalStateException("unavailable"); })
                .run(conversation, listener);
        assertFalse(provider.requests.getFirst().getFirst().content().contains("stale-reference"));
    }
    private MemoryEntry remember(String key, String content, boolean pinned) throws Exception {
        return memory.remember(new MemoryService.Input(key, "fact", content, List.of(), pinned, null), "user");
    }
    private ToolRegistry registry(PermissionMode mode, HookRunner hooks) {
        var result = new ToolRegistry(new DefaultPermissionManager(mode, new Workspace(root)), hooks);
        result.register(new MemoryReadTool(memory)); result.register(new MemoryWriteTool(memory));
        result.register(new ReadFileTool(new Workspace(root)));
        return result;
    }
    private static ChatResponse text(String content) { return new ChatResponse(content, "stop", null); }
    private static ChatResponse call(String tool, String args) {
        return new ChatResponse(null, "tool_calls", null, List.of(new ToolCall(UUID.randomUUID().toString(), tool, args)));
    }
    /** 捕获真实发给 Provider 的上下文，验证记忆确实进入预算与请求。 */
    private static final class Capture implements LlmProvider {
        private final Deque<ChatResponse> responses;
        private final List<List<ChatMessage>> requests = new ArrayList<>();
        private final List<List<ToolDefinition>> definitions = new ArrayList<>();
        private Capture(ChatResponse... responses) { this.responses = new ArrayDeque<>(List.of(responses)); }
        @Override public ChatResponse chat(List<ChatMessage> messages, List<ToolDefinition> tools) {
            requests.add(List.copyOf(messages)); definitions.add(List.copyOf(tools)); return responses.removeFirst();
        }
        @Override public String providerName() { return "offline"; }
        @Override public String modelName() { return "test"; }
    }
}
