package com.clicoding.cli;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import com.clicoding.workflow.PlanSpec;
import com.clicoding.workflow.WorkflowRun;
import static com.clicoding.workflow.WorkflowRun.*;

/** 无模型、无工具副作用的工作流终端预览，复用真实渲染代码，样例状态全部为模拟。 */
public final class WorkflowPreview {
    public static void main(String[] args) {
        boolean color = args.length > 0 && args[0].equals("--color");
        int width = args.length > 1 ? Integer.parseInt(args[1]) : 88;
        PrintWriter writer = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
        Output out = new Output(writer, color, () -> width);
        writer.println("工作流视图预览：以下状态是模拟数据，不调用模型、不修改文件。");
        var run = fixture();
        out.workflow(run, true, null);
        run = run.update(new StepRun("first", StepStatus.RUNNING, 1, "", List.of()), Status.RUNNING);
        out.workflow(run, false, null);
        run = run.update(new StepRun("first", StepStatus.PASSED, 1, "说明已生成", List.of("PASS 文件检查")), Status.READY);
        run = run.update(new StepRun("second", StepStatus.BLOCKED, 2, "验收未通过", List.of("FAIL 命令检查\nexitCode=7")), Status.BLOCKED);
        out.workflow(run, false, null);
        run = run.update(new StepRun("second", StepStatus.PASSED, 3, "已修正并验收", List.of("PASS 命令检查\nexitCode=0")), Status.COMPLETED);
        out.workflow(run, false, null);
    }

    static WorkflowRun fixture() {
        var check = new PlanSpec.Check("file_contains", "demo/note.txt", "workflow-ready", null, 0);
        var first = new PlanSpec.Step("first", "创建说明文件", List.of(), List.of("demo/note.txt"), "文件包含演示标记", List.of(check));
        var second = new PlanSpec.Step("second", "生成使用指南", List.of("first"), List.of("demo/README.md"), "指南包含演示标记",
                List.of(new PlanSpec.Check("file_contains", "demo/README.md", "workflow-ready", null, 0)));
        return WorkflowRun.create(new PlanSpec("创建说明并生成使用指南", List.of("只修改演示目录"), List.of(first, second)), "memory", ".");
    }
}
