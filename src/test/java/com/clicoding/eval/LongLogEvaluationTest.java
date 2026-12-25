package com.clicoding.eval;

import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.LlmException;
import com.clicoding.llm.Role;
import com.clicoding.session.Transcript;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 验证评测从实际检索结果取得修复证据，并使用真实工作区和独立验收。 */
class LongLogEvaluationTest {
    @TempDir Path root;

    @Test void bothStrategiesFindEvidenceRemovedFromReadResult() throws Exception {
        var baseline = run(Path.of("evals/long-log.json"), false);
        var candidate = run(Path.of("evals/long-log.json"), true);
        assertEquals(3L, baseline.get("passed"));
        assertEquals(3L, candidate.get("passed"));
        assertEquals(baseline.get("suiteSha256"), candidate.get("suiteSha256"));
        assertFalse(Files.exists(Path.of(baseline.get("reportFile").toString()).resolveSibling("artifacts")));
        var baselineTrial = firstTrial(baseline);
        var candidateTrial = firstTrial(candidate);
        assertNotEquals(baselineTrial.get("workspace"), candidateTrial.get("workspace"));
        assertEquals(Map.of("edit_file", 1L, "grep", 1L, "read_file", 1L), baselineTrial.get("toolCallsByName"));
        assertEquals(Map.of("edit_file", 1L, "search_artifact", 1L, "read_file", 1L), candidateTrial.get("toolCallsByName"));
        var tools = Transcript.read(Path.of(candidateTrial.get("trajectoryFile").toString())).messages().stream()
                .filter(message -> message.role() == Role.TOOL).map(ChatMessage::content).toList();
        var baselineTools = Transcript.read(Path.of(baselineTrial.get("trajectoryFile").toString())).messages().stream()
                .filter(message -> message.role() == Role.TOOL).map(ChatMessage::content).toList();
        assertFalse(baselineTools.get(0).contains("artifact_id="));
        assertFalse(baselineTools.get(0).contains("expectedRetries=3"));
        assertTrue(baselineTools.get(1).contains("expectedRetries=3"));
        assertTrue(tools.get(0).contains("artifact_id="));
        assertFalse(tools.get(0).contains("expectedRetries=3"));
        assertTrue(tools.get(1).contains("expectedRetries=3"));
        var comparison = EvaluationComparison.compare(baseline, candidate);
        assertEquals(3, comparison.get("bothPassed"));
        assertEquals(0, comparison.get("completeUsagePairs"));
        assertNull(comparison.get("actualPromptTokensDelta"));
        assertTrue(EvaluationMetrics.number(candidateTrial, "estimatedPromptTokens") > 0);
        assertEquals(4L, candidateTrial.get("unknownUsageCalls"));
    }

    @Test void capturedWrongValueFailsIndependentCheck() throws Exception {
        var mapper = new ObjectMapper();
        var source = mapper.readTree(Path.of("evals/long-log.json").toFile());
        var task = (com.fasterxml.jackson.databind.node.ObjectNode) source.path("tasks").get(0);
        var log = (com.fasterxml.jackson.databind.node.ObjectNode) task.path("logs").get(0);
        log.put("evidence", "ERROR phase=verify expectedRetries=7");
        Path fixture = root.resolve("mutated.json");
        var suite = mapper.createObjectNode();
        suite.putArray("tasks").add(task);
        mapper.writeValue(fixture.toFile(), suite);
        var result = firstTrial(run(fixture, true));
        assertEquals("ASSERTION_FAILED", result.get("failureKind"));
        assertEquals("maxRetries=7\nlogLevel=INFO\n", Files.readString(Path.of(result.get("workspace").toString(), "config/app.properties")));
    }

    @Test void missingToolEvidenceStopsReplayBeforeRepair() throws Exception {
        var task = new ObjectMapper().readTree("""
                {"scripts":{"artifacts-on":[{"capture":{"id":"artifact_id"},
                 "toolCalls":[{"name":"search_artifact","arguments":{"artifact_id":"${id}"}}]}]}}
                """);
        var provider = ScriptedProvider.forTask(task, true);
        assertThrows(LlmException.class, () -> provider.chat(List.of(ChatMessage.tool("read", "no reference")), List.of()));
    }

    @Test void legacyScriptsKeepLiteralPlaceholders() throws Exception {
        var task = new ObjectMapper().readTree("""
                {"script":[{"toolCalls":[{"name":"write_file","arguments":{"content":"${userName}"}}]}]}
                """);
        var response = ScriptedProvider.forTask(task, true).chat(List.of(), List.of());
        assertTrue(response.toolCalls().getFirst().arguments().contains("${userName}"));
    }

    @Test void comparisonExcludesEnvironmentPairsAndComparesOnlyKnownUsage() {
        var before = report(false, trial("stable", "PASS", 20), trial("gain", "FAIL", 100),
                trial("env", "ENV_ERROR", 700));
        var after = report(true, trial("gain", "PASS", 500), trial("stable", "PASS", 12),
                trial("env", "PASS", 300));
        var comparison = EvaluationComparison.compare(before, after);
        assertEquals(2, comparison.get("comparablePairs"));
        assertEquals(1, comparison.get("excludedEnvironmentPairs"));
        assertEquals(1, comparison.get("gains"));
        assertEquals(1, comparison.get("completeUsagePairs"));
        assertEquals(-8L, comparison.get("actualPromptTokensDelta"));
        after.put("suiteSha256", "different");
        assertThrows(IllegalArgumentException.class, () -> EvaluationComparison.compare(before, after));
    }

    private Map<String, Object> run(Path suite, boolean artifacts) throws Exception {
        return new EvaluationRunner().run(suite, root, 1, false, 10, 30, false, artifacts,
                task -> ScriptedProvider.forTask(task, artifacts));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstTrial(Map<String, Object> report) {
        return ((List<Map<String, Object>>) report.get("trials")).getFirst();
    }

    @SafeVarargs
    private static Map<String, Object> report(boolean artifacts, Map<String, Object>... trials) {
        return new LinkedHashMap<>(Map.of("mode", "live", "suiteSha256", "same", "artifactsEnabled", artifacts,
                "trials", List.of(trials), "reportFile", "report.json"));
    }

    private static Map<String, Object> trial(String task, String status, long tokens) {
        return Map.of("task", task, "repeat", 1, "status", status, "knownUsageCalls", 1,
                "unknownUsageCalls", 0, "knownPromptTokens", tokens, "knownCompletionTokens", 5, "durationMillis", 10);
    }
}
