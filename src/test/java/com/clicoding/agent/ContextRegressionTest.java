package com.clicoding.agent;

import com.clicoding.llm.*;
import com.clicoding.session.*;
import com.clicoding.tool.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** 上下文专项回归：验证恢复一致性、摘要质量边界和模型实际收到的内容。 */
class ContextRegressionTest {
    @TempDir Path dir;

    static class Fake implements LlmProvider {
        String digest;
        int requests;
        int requestedMax;
        String answer = "摘要";
        String finish = "stop";
        int reserve;
        public ChatResponse chat(List<ChatMessage> messages, List<ToolDefinition> tools) {
            requests++;
            digest = messages.get(messages.size() - 1).content();
            return new ChatResponse(answer, finish, ChatResponse.Usage.EMPTY);
        }
        public ChatResponse chat(List<ChatMessage> messages, List<ToolDefinition> tools, int maxTokens) {
            requestedMax = maxTokens;
            return chat(messages, tools);
        }
        public int maxOutputTokens() { return reserve; }
        public String modelName() { return "test"; }
        public String providerName() { return "test"; }
    }

    static void addResults(Conversation c, String tool, int count) {
        c.addUser("保留兼容性，完成修改");
        for (int i = 0; i < count; i++) {
            c.addAssistantToolCalls("行动意图：验证兼容性", List.of(new ToolCall("id" + i, tool, "{}")));
            c.addToolResult("id" + i, "x".repeat(6000));
        }
        c.addAssistant("已观察所有结果");
    }

    @Test void trimOnlySurvivesReplayAndKeepsRawAuditLines() throws Exception {
        Path file = dir.resolve("history.jsonl");
        List<ChatMessage> expected;
        try (Transcript t = Transcript.open(file, SessionMeta.create("ctx", "test", dir), List.of())) {
            Conversation c = new Conversation("system", 200000, t);
            addResults(c, "read_file", 4);
            CompactResult result = c.trimToolOutputs(100000);
            assertEquals(1, result.trimmedCount());
            expected = c.messages().stream().filter(m -> m.role() != Role.SYSTEM).toList();
            assertEquals(expected, t.entries().stream().map(Transcript.Entry::message).toList());
            assertEquals(result.tokensAfter(), c.estimatedTokens());
        }
        assertEquals(expected, Transcript.read(file).messages());
        assertTrue(Files.readString(file).contains("x".repeat(6000)), "原始观察仍在只追加日志里");
    }

    @Test void trimAndDropReplayTogetherAcrossTwoCompactions() throws Exception {
        Path file = dir.resolve("mixed.jsonl");
        List<ChatMessage> expected;
        try (Transcript t = Transcript.open(file, SessionMeta.create("mix", "test", dir), List.of())) {
            Conversation c = new Conversation("system", 200000, t);
            addResults(c, "read_file", 6);
            c.compact(new RuleBasedCompressor(), 5000);
            c.addUser("继续"); c.addAssistant("继续完成");
            c.compact(new RuleBasedCompressor(), 4000);
            expected = c.messages().stream().filter(m -> m.role() != Role.SYSTEM).toList();
            assertTrue(c.validate().isEmpty(), c.validate().toString());
        }
        assertEquals(expected, Transcript.read(file).messages());
    }

    @Test void oversizeSummaryIsVisibleAndStatisticsDescribeAppliedContext() {
        Conversation c = new Conversation("system", 2000);
        for (int i = 0; i < 4; i++) {
            c.addUser("request" + "x".repeat(100)); c.addAssistant("answer" + "x".repeat(100));
        }
        Fake f = new Fake(); f.answer = "SUMMARY_MARKER" + "x".repeat(3000) + "NEXT_STEP";
        CompactResult result = c.compact(new LlmCompressor(f, 2000), 80);
        assertTrue(c.messages().get(0).content().contains("SUMMARY_MARKER"));
        assertTrue(c.messages().get(0).content().contains("NEXT_STEP"));
        assertTrue(c.messages().get(0).content().contains("截短"));
        assertEquals(c.estimatedTokens(), result.tokensAfter());
        assertTrue(f.requestedMax > 0 && f.requestedMax <= 200);
    }

    @Test void ruleSummaryAndInheritedSummariesAlsoHaveABound() {
        Conversation c = new Conversation("system", 1000);
        c.applySummaries(List.of("OLDER" + "x".repeat(4000), "LATEST" + "z".repeat(4000)));
        assertTrue(c.messages().get(0).content().contains("LATEST"));
        assertTrue(TokenEstimator.estimate(c.messages().get(0).content()) <= 205);
        Conversation noBase = new Conversation("", 1000);
        noBase.applySummaries(List.of("remember this"));
        assertEquals(Role.SYSTEM, noBase.messages().get(0).role());
    }

    @Test void summaryReceivesAssistantIntentAndRejectsIncompleteResponses() {
        List<ChatMessage> history = List.of(ChatMessage.system("system"), ChatMessage.user("fix"),
                ChatMessage.assistantToolCalls("INTENT_MARKER", List.of(new ToolCall("t", "read_file", "{}"))),
                ChatMessage.tool("t", "x".repeat(800)), ChatMessage.assistant("done"));
        Fake f = new Fake(); f.answer = "应被丢弃的半截摘要"; f.finish = "length";
        CompactResult result = new LlmCompressor(f).compress(history, 25);
        assertTrue(f.digest.contains("INTENT_MARKER"));
        assertTrue(result.degraded());
        assertFalse(result.summary().contains(f.answer));
    }

    @Test void oldLargeResultAgesOutEvenWhenNewResultsAreSmall() {
        Conversation c = new Conversation("system", 200000);
        addResults(c, "read_file", 1);
        for (int i = 0; i < 10; i++) {
            c.addAssistantToolCalls(List.of(new ToolCall("s" + i, "grep", "{}")));
            c.addToolResult("s" + i, "small");
        }
        assertEquals(1, ToolOutputTrimmer.trim(c.messages()).trimmedCount());
    }

    @Test void freshParallelBatchIsProtectedBeforeFirstObservation() {
        List<ChatMessage> messages = new ArrayList<>();
        List<ToolCall> calls = new ArrayList<>();
        for (int i = 0; i < 5; i++) calls.add(new ToolCall("fresh" + i, "read_file", "{}"));
        messages.add(ChatMessage.assistantToolCalls(calls));
        for (ToolCall call : calls) messages.add(ChatMessage.tool(call.id(), "x".repeat(6000)));
        assertEquals(0, ToolOutputTrimmer.trim(messages, 10).trimmedCount());
        messages.add(ChatMessage.assistant("观察完毕"));
        assertEquals(5, ToolOutputTrimmer.trim(messages, 10).trimmedCount());
    }

    @Test void unsafeToolRetainsOutcomeAndDoesNotInviteReplay() {
        Conversation c = new Conversation("system", 200000);
        addResults(c, "bash", 1);
        c.addAssistantToolCalls(List.of(new ToolCall("cmd", "bash", "{}")));
        c.addToolResult("cmd", "command-start\n" + "x".repeat(6000) + "\nBUILD FAILURE");
        c.addAssistant("已观察");
        String excerpt = ToolOutputTrimmer.trim(c.messages(), 10).messages().stream()
                .filter(m -> "cmd".equals(m.toolCallId())).findFirst().orElseThrow().content();
        assertTrue(excerpt.contains("BUILD FAILURE"));
        assertTrue(excerpt.contains("不要"));
        assertFalse(excerpt.contains("重新调用"));
    }

    @Test void requestBudgetIncludesSchemasAndReplyReservation() {
        Fake f = new Fake(); f.reserve = 900;
        Conversation c = new Conversation("system", 1000); c.addUser("hi");
        AgentResult result = new AgentLoop(f, new ToolRegistry(new DefaultPermissionManager(
                PermissionMode.READ_ONLY, Workspace.currentDirectory())), false).run(c, new AgentListener() { });
        assertEquals(AgentResult.Status.CONTEXT_EXHAUSTED, result.status());
        assertEquals(0, f.requests);
        assertTrue(TokenEstimator.estimateTools(List.of(new ToolDefinition("read", "x".repeat(5000), Map.of()))) > 1000);
    }

    @Test void freeTrimCanAvoidAnUnnecessarySummaryRequest() {
        Conversation c = new Conversation("system", 10000);
        addResults(c, "read_file", 7);
        Fake model = new Fake();
        ContextCompressor mustNotCall = new ContextCompressor() {
            public CompactResult compress(List<ChatMessage> m, int budget) { fail("无需付费摘要"); return null; }
            public String name() { return "test"; }
        };
        new AgentLoop(model, new ToolRegistry(new DefaultPermissionManager(PermissionMode.READ_ONLY,
                Workspace.currentDirectory())), false, 10, mustNotCall).run(c, new AgentListener() { });
        assertEquals(1, model.requests);
    }

    @Test void corruptedToolUpdateCannotReplaceAnotherMessage() throws Exception {
        Path file = dir.resolve("corrupt.jsonl");
        try (Transcript t = Transcript.open(file, SessionMeta.create("bad", "test", dir), List.of())) {
            t.onAppend(ChatMessage.user("do not replace"));
        }
        Files.writeString(file, "\n{\"type\":\"compact\",\"dropped\":0,\"toolUpdates\":["
                + "{\"index\":0,\"toolCallId\":\"wrong\",\"content\":\"bad\"},"
                + "{\"index\":999999999999,\"content\":\"bad\"}]}\n", StandardOpenOption.APPEND);
        var loaded = Transcript.read(file);
        assertEquals("do not replace", loaded.messages().get(0).content());
        assertFalse(loaded.problems().isEmpty());
    }

    @Test void snapshotProjectionAlsoSurvivesResumeSeeding() throws Exception {
        Path original = dir.resolve("original.jsonl");
        try (Transcript t = Transcript.open(original, SessionMeta.create("first", "test", dir), List.of())) {
            Conversation c = new Conversation("system", 200000, t);
            addResults(c, "read_file", 4);
            c.trimToolOutputs(100000);
        }
        var loaded = Transcript.read(original);
        Path resumed = dir.resolve("resumed.jsonl");
        try (Transcript t = Transcript.open(resumed, SessionMeta.create("second", "test", dir), loaded.entries())) {
            t.onAppend(ChatMessage.user("continue"));
        }
        assertEquals(loaded.messages(), Transcript.read(resumed).messages().subList(0, loaded.messages().size()));
    }
}
