package com.clicoding.eval;

import com.clicoding.agent.*;
import com.clicoding.llm.*;
import com.clicoding.trace.*;
import com.clicoding.tool.*;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 验证真实文件验收、试验隔离和并发轨迹关联，不以模型自述作为通过依据。 */
class EvaluationTest {
    @Test void nestedAgentAndBoundedUsageAreCountedOnce() throws Exception {
        LlmProvider base=new LlmProvider() {
            public ChatResponse chat(List<ChatMessage> m,List<ToolDefinition> t) { return new ChatResponse("ok","stop",new ChatResponse.Usage(12,3,15)); }
            public String modelName(){return "fake";} public String providerName(){return "fake";}
        };
        var provider=new TracingProvider(base); TraceLog log=new TraceLog();
        try(var binding=Trace.bind(log); var parent=Trace.span("agent",Map.of())) {
            provider.chat(List.of(),List.of());
            Thread worker=Thread.ofVirtual().start(()-> {
                try(var child=Trace.span("agent",Map.of())) { provider.chat(List.of(),List.of(),80); child.finish("ok",Map.of()); }
            });
            worker.join(); parent.finish("ok",Map.of());
        }
        var summary=log.summary(null);
        assertEquals(2L,summary.get("modelCalls")); assertEquals(1L,summary.get("boundedCalls"));
        assertEquals(24L,summary.get("knownPromptTokens")); assertEquals(6L,summary.get("knownCompletionTokens"));
    }
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();

    @Test void smokeSuiteRunsRealToolsInFreshWorkspaces() throws Exception {
        Map<String,Object> report = new EvaluationRunner().run(Path.of("evals/smoke.json"), root, 2, false, 10, 20, false,
                task -> new ScriptedProvider(task.path("script")));
        assertEquals(40L, report.get("passed"));
        assertEquals("scripted", report.get("mode"));
        List<?> trials = (List<?>)report.get("trials");
        Map<?,?> first = (Map<?,?>)trials.get(0), second = (Map<?,?>)trials.get(1);
        assertNotEquals(first.get("workspace"), second.get("workspace"));
        assertEquals(3L, first.get("unknownUsageCalls"));
        assertTrue(Files.isRegularFile(Path.of(first.get("traceFile").toString())));
        var trajectory = com.clicoding.session.Transcript.read(Path.of(first.get("trajectoryFile").toString()));
        assertTrue(trajectory.messages().stream().anyMatch(m -> m.role() == Role.TOOL));
    }

    @Test void modelClaimCannotPassWrongFinalState() throws Exception {
        Path suite = root.resolve("false.json");
        Files.writeString(suite, """
                {"tasks":[{"id":"wrong","prompt":"fix","files":{"x":"bad"},
                "checks":[{"type":"file_equals","path":"x","value":"good"}],
                "script":[{"content":"任务已完成"}]}]}
                """);
        Map<String,Object> report = new EvaluationRunner().run(suite, root.resolve("reports"), 1, false, 3, 10, false,
                task -> new ScriptedProvider(task.path("script")));
        assertEquals(0L, report.get("passed"));
        assertEquals(1L, report.get("failed"));
    }

    @Test void rejectsFixtureEscape() throws Exception {
        Path suite = root.resolve("escape.json");
        Files.writeString(suite, """
                {"tasks":[{"id":"escape","prompt":"x","files":{"../escaped":"oops"},
                "checks":[{"type":"file_absent","path":"x"}],"script":[{"content":"x"}]}]}
                """);
        Map<String,Object> report = new EvaluationRunner().run(suite, root.resolve("out"), 1, false, 3, 10, false,
                task -> new ScriptedProvider(task.path("script")));
        assertEquals(1L, report.get("environmentErrors"));
        assertNull(report.get("successRate"));
    }

    @Test void virtualThreadsKeepParentRunAndSensitiveArgumentsAreNotLogged() throws Exception {
        TraceLog log = new TraceLog();
        try (var binding = Trace.bind(log); var span = Trace.span("agent", Map.of())) {
            String run = span.runId();
            Thread worker = Thread.ofVirtual().start(() -> {
                try (var child = Trace.span("tool", Map.of("name", "read_file"))) { child.finish("ok", Map.of()); }
            });
            worker.join(); span.finish("ok", Map.of());
            assertTrue(log.events().stream().allMatch(e -> e.get("runId").equals(run)));
        }
        Map<String,Object> child = log.events().stream().filter(e -> e.get("kind").equals("tool")).findFirst().orElseThrow();
        assertNotNull(child.get("parentSpanId"));
        assertFalse(json.writeValueAsString(log.events()).contains("apiKey"));
    }

    @Test void wrapperKeepsBoundedCallsAndCountsActualUsageOnce() {
        LlmProvider base = new LlmProvider() {
            public ChatResponse chat(List<ChatMessage> m, List<ToolDefinition> t) { throw new AssertionError("应使用独立回复上限"); }
            public ChatResponse chat(List<ChatMessage> m, List<ToolDefinition> t, int max) {
                assertEquals(80, max); return new ChatResponse("ok", "stop", new ChatResponse.Usage(12, 3, 15));
            }
            public String modelName() { return "fake"; } public String providerName() { return "fake"; }
        };
        TraceLog log = new TraceLog();
        try (var binding = Trace.bind(log)) { new TracingProvider(base).chat(List.of(), List.of(), 80); }
        var ended = log.events().stream().filter(e -> e.get("phase").equals("end")).toList();
        assertEquals(1, ended.size());
        assertEquals(12, ((Map<?,?>)ended.getFirst().get("attributes")).get("promptTokens"));
    }
}
