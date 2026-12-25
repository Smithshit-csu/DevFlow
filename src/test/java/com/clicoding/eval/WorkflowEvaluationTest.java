package com.clicoding.eval;

import com.clicoding.llm.*;
import com.clicoding.workflow.PlanValidator;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 评测必须独立校验产物，且区分预期阻塞、实际完成与框架超时。 */
class WorkflowEvaluationTest {
    @TempDir Path root;
    @Test void fixedWorkflowSuiteCoversCompositionPermissionsRepairAndResume() throws Exception {
        var report = new WorkflowEvaluationRunner().run(Path.of("evals/workflow.json"), root, 1, false, 30, 45,
                task -> new ScriptedProvider(task.path("script")));
        assertEquals(10L, report.get("passed")); assertEquals(0L, report.get("failed"));
        assertTrue(((Number) report.get("workflowsCompleted")).intValue() < 10);
        var saved = PlanValidator.JSON.readTree(Files.readString(Path.of(report.get("reportFile").toString())));
        assertEquals("scripted", saved.path("mode").asText());
        for (var trial : saved.path("trials")) {
            assertEquals("PASS", trial.path("status").asText(), trial.toPrettyString());
            assertTrue(Files.isRegularFile(Path.of(trial.path("traceFile").asText())));
            if (trial.path("task").asText().equals("sub-agent-budget")) {
                assertEquals(12, trial.path("metrics").path("modelCalls").asInt());
                assertEquals(0, trial.path("scriptRemaining").asInt());
            }
            if (trial.path("task").asText().equals("resume-skips-passed"))
                assertEquals("BLOCKED", trial.path("beforeResume").path("status").asText());
        }
    }
    @Test void externalAssertionCanFailAnOtherwiseCompletedWorkflow() throws Exception {
        var suite = PlanValidator.JSON.readTree(Files.readString(Path.of("evals/workflow.json")));
        var selected = suite.path("tasks").get(0).deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) selected.path("assertions").get(0)).put("value", "independent-wrong-value");
        var single = PlanValidator.JSON.createObjectNode(); single.putArray("tasks").add(selected);
        Path file = root.resolve("wrong.json"); Files.writeString(file, single.toString());
        var report = new WorkflowEvaluationRunner().run(file, root, 1, false, 30, 30, task -> new ScriptedProvider(task.path("script")));
        var saved = PlanValidator.JSON.readTree(Files.readString(Path.of(report.get("reportFile").toString())));
        assertEquals("COMPLETED", saved.path("trials").get(0).path("workflowStatus").asText());
        assertEquals("FAIL", saved.path("trials").get(0).path("status").asText());
        assertEquals(0L, report.get("passed"));
    }
    @Test void globalSubAgentBudgetCanNarrowFixtureBudget() throws Exception {
        var suite = PlanValidator.JSON.readTree(Files.readString(Path.of("evals/workflow.json")));
        var single = PlanValidator.JSON.createObjectNode();
        single.putArray("tasks").add(suite.path("tasks").get(9));
        Path file = root.resolve("budget.json"); Files.writeString(file, single.toString());
        var report = new WorkflowEvaluationRunner().run(file, root, 1, false, 30, 30, 5,
                task -> new ScriptedProvider(task.path("script")));
        assertEquals(5, report.get("subAgentMaxRounds"));
        assertEquals(1L, report.get("failed"), "预算不足必须使完整子任务回放失败");
    }
    @Test void overallDeadlineInterruptsModelAndDoesNotLeakInterruptToNextTrial() throws Exception {
        var suite = PlanValidator.JSON.readTree(Files.readString(Path.of("evals/workflow.json")));
        var one = PlanValidator.JSON.createObjectNode(); one.putArray("tasks").add(suite.path("tasks").get(1));
        Path file = root.resolve("slow.json"); Files.writeString(file, one.toString());
        var report = new WorkflowEvaluationRunner().run(file, root, 1, false, 30, 1, task -> new LlmProvider() {
            @Override public ChatResponse chat(List<ChatMessage> messages, List<ToolDefinition> tools) {
                try { Thread.sleep(20000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new LlmException("cancelled"); }
                return new ChatResponse("late", "stop", null);
            }
            @Override public String modelName() { return "slow"; }
            @Override public String providerName() { return "slow"; }
        });
        var saved = PlanValidator.JSON.readTree(Files.readString(Path.of(report.get("reportFile").toString())));
        assertEquals("TIMEOUT", saved.path("trials").get(0).path("status").asText());
        assertFalse(Thread.currentThread().isInterrupted());
    }
    @Test void suiteRequiresExplicitExpectationsAndRejectsEscapingFiles() throws Exception {
        Path file = root.resolve("suite.json");
        Files.writeString(file, "{\"tasks\":[{\"id\":\"bad\"}]}");
        assertThrows(java.io.IOException.class, () -> new WorkflowEvaluationRunner().run(file, root, 1, false, 30, 2, t -> null));
        var suite = PlanValidator.JSON.readTree(Files.readString(Path.of("evals/workflow.json")));
        var bad = (com.fasterxml.jackson.databind.node.ObjectNode) suite.path("tasks").get(1).deepCopy();
        bad.putObject("files").put("../outside", "bad");
        var single = PlanValidator.JSON.createObjectNode(); single.putArray("tasks").add(bad);
        Files.writeString(file, single.toString());
        var report = new WorkflowEvaluationRunner().run(file, root, 1, false, 30, 2, t -> { fail("不能调用模型"); return null; });
        assertEquals(0L, report.get("passed"));
    }
}
