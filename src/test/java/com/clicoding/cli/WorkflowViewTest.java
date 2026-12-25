package com.clicoding.cli;

import com.clicoding.workflow.*;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.util.List;
import static com.clicoding.workflow.WorkflowRun.*;
import static org.junit.jupiter.api.Assertions.*;

/** 视图必须忠实表达验收进度、依赖与失败原因，并保留窄屏和纯文本可读性。 */
class WorkflowViewTest {
    @Test void ordersDependenciesAndShowsExplicitJoinWithoutChangingSnapshot() {
        var spec = new PlanSpec("依赖视图", List.of(), List.of(step("join", List.of("left", "right")),
                step("right", List.of("root")), step("root", List.of()), step("left", List.of("root"))));
        WorkflowRun run = WorkflowRun.create(spec, "memory", ".");
        String view = String.join("\n", WorkflowView.lines(run, true, null));
        assertTrue(view.indexOf("○ root") < view.indexOf("○ right"));
        assertTrue(view.indexOf("○ left") < view.indexOf("○ join"));
        assertTrue(view.contains("依赖 ← left, right"));
        assertTrue(view.contains("0/4 步验收通过"));
        assertEquals(1, run.version()); assertEquals(Status.READY, run.status());
    }
    @Test void onlyPassedStepsAdvanceProgressAndCompletedViewNeedsHumanReview() {
        WorkflowRun run = fixture();
        run = run.update(new StepRun("first", StepStatus.PASSED, 1, "完成", List.of("PASS file")), Status.READY);
        run = run.update(new StepRun("second", StepStatus.RUNNING, 1, "", List.of()), Status.RUNNING);
        String view = String.join("\n", WorkflowView.lines(run, false, null));
        assertTrue(view.contains("[######------] 1/2"));
        assertTrue(view.contains("▶ second"));
        run = run.update(new StepRun("second", StepStatus.PASSED, 1, "完成", List.of("PASS file")), Status.COMPLETED);
        view = String.join("\n", WorkflowView.lines(run, true, null));
        assertTrue(view.contains("[############] 2/2"));
        assertTrue(view.contains("人工审阅"));
    }
    @Test void blockedViewShowsFailureAndExactRetryCommand() {
        var run = fixture().update(new StepRun("first", StepStatus.BLOCKED, 2, "执行停止",
                List.of("FAIL 命令检查\nexitCode=7")), Status.BLOCKED);
        String view = String.join("\n", WorkflowView.lines(run, false, null));
        assertTrue(view.contains("! first")); assertTrue(view.contains("○ second · 等待依赖"));
        assertTrue(view.contains("exitCode=7")); assertTrue(view.contains("/workflow retry first"));
        assertTrue(view.contains("0/2 步验收通过"));
    }
    @Test void reviewRetainsFullCommandsCriteriaAndConstraints() {
        String command = "echo " + "long-command-tail".repeat(20);
        var step = new PlanSpec.Step("check", "验证", List.of(), List.of("demo/file"), "业务验收标准",
                List.of(new PlanSpec.Check("command", null, null, command, 37)));
        var run = WorkflowRun.create(new PlanSpec("目标", List.of("只读范围"), List.of(step)), "memory", ".");
        String view = String.join("\n", WorkflowView.lines(run, true, null));
        assertTrue(view.contains(command)); assertTrue(view.contains("超时 37 秒"));
        assertTrue(view.contains("业务验收标准")); assertTrue(view.contains("约束：只读范围"));
        assertTrue(view.contains("仅内存"));
    }
    @Test void outputWrapsChineseAndRemovesControlSequencesOnNarrowTerminals() {
        var run = WorkflowRun.create(new PlanSpec("长中文目标\u001B[2J\u0007", List.of(), List.of(step("first", List.of()))), "memory", ".");
        for (int width : List.of(24, 40, 80)) {
            StringWriter buffer = new StringWriter();
            new Output(new PrintWriter(buffer), false, () -> width).workflow(run, true, null);
            String output = buffer.toString();
            assertFalse(output.contains("\u001B")); assertFalse(output.contains("\u0007"));
            output.lines().filter(s -> !s.isBlank()).forEach(line -> assertTrue(Box.displayWidth(line) <= width, line));
            assertTrue(output.contains("╭"));
        }
    }
    @Test void cardEndsStreamAndRetryEvidenceIsClearlyHistorical() {
        var run = fixture().update(new StepRun("first", StepStatus.RUNNING, 2, "正在修正", List.of("FAIL previous")), Status.RUNNING);
        StringWriter buffer = new StringWriter();
        Output out = new Output(new PrintWriter(buffer), false, () -> 80);
        out.assistantStart(); out.assistantChunk("模型输出"); out.workflow(run, true, null);
        String output = buffer.toString();
        assertTrue(output.contains("模型输出" + System.lineSeparator()));
        assertTrue(output.contains("上次验收：FAIL previous"));
        assertFalse(output.contains("\u001B"));
    }
    static WorkflowRun fixture() {
        return WorkflowRun.create(new PlanSpec("创建说明并生成使用指南", List.of("只修改演示目录"),
                List.of(step("first", List.of()), step("second", List.of("first")))), "memory", ".");
    }
    private static PlanSpec.Step step(String id, List<String> deps) {
        return new PlanSpec.Step(id, "步骤 " + id, deps, List.of("demo/" + id), "文件包含演示标记",
                List.of(new PlanSpec.Check("file_contains", "demo/" + id, "workflow-ready", null, 0)));
    }
}
