package com.clicoding.cli;

import com.clicoding.workflow.*;
import java.nio.file.Path;
import java.util.*;
import static com.clicoding.workflow.WorkflowRun.*;

/** 将运行快照转换为终端视图，展示依赖和真实验收进度，不修改执行状态。 */
final class WorkflowView {
    private WorkflowView() {}

    static List<String> lines(WorkflowRun run, boolean details, Path record) {
        List<String> lines = new ArrayList<>();
        long passed = run.steps().stream().filter(s -> s.status() == StepStatus.PASSED).count();
        int total = run.steps().size();
        int filled = total == 0 ? 0 : (int) (passed * 12 / total);
        lines.add("PLAN / 工作流 · " + run.status() + " · 状态版本 " + run.version());
        lines.add("ID：" + run.id());
        lines.add("目标：" + run.plan().goal());
        lines.add("[" + "#".repeat(filled) + "-".repeat(12 - filled) + "] " + passed + "/" + total + " 步验收通过");
        lines.add("");
        lines.add("依赖视图 · ✓ 通过  ▶ 执行中  ! 阻塞  ○ 等待");
        Map<String, PlanSpec.Step> remaining = new LinkedHashMap<>();
        run.plan().steps().forEach(s -> remaining.put(s.id(), s));
        Map<String, Integer> depth = new HashMap<>();
        while (!remaining.isEmpty()) {
            var step = remaining.values().stream().filter(s -> depth.keySet().containsAll(s.dependsOn())).findFirst().orElse(null);
            if (step == null) { lines.add("依赖异常，请检查计划"); break; }
            int level = step.dependsOn().stream().mapToInt(depth::get).max().orElse(-1) + 1;
            depth.put(step.id(), level); remaining.remove(step.id());
            StepRun state = run.step(step.id());
            String indent = "  ".repeat(Math.min(level, 4));
            String label = switch (state.status()) {
                case PASSED -> "✓ " + step.id() + " · 已通过";
                case RUNNING -> "▶ " + step.id() + " · 执行中";
                case BLOCKED -> "! " + step.id() + " · 已阻塞";
                case PENDING -> "○ " + step.id() + (step.dependsOn().stream().allMatch(d -> run.step(d).status() == StepStatus.PASSED)
                        ? " · 就绪" : " · 等待依赖");
            };
            lines.add(indent + (remaining.isEmpty() ? "└─ " : "├─ ") + label + " · 尝试 " + state.attempts());
            lines.add(indent + "   " + step.description());
            lines.add(indent + "   依赖 ← " + (step.dependsOn().isEmpty() ? "无" : String.join(", ", step.dependsOn())));
            if (details) {
                if (step.type().equals("command")) lines.add("  命令步骤：" + step.command() + " · 超时 " + step.timeoutSeconds() + " 秒");
                else lines.add("  Agent 角色：" + step.role() + " · 模式：" + (AgentRole.readOnly(step) ? "read-only" : "full")
                        + " · 技能：" + step.skills() + " · 轮数：" + (step.maxRounds() == 0 ? "全局预算" : "不超过 " + step.maxRounds()));
                lines.add("  预期文件：" + step.expectedFiles());
                lines.add("  验收标准：" + step.acceptanceCriteria());
                for (var check : step.checks()) lines.add("  检查：" + checkText(check));
                if (!state.summary().isBlank()) lines.add("  步骤总结：" + state.summary());
                for (String evidence : state.evidence()) lines.add("  " + evidenceLabel(state) + evidence);
            } else if (state.status() == StepStatus.BLOCKED) {
                lines.add("  停止说明：" + preview(state.summary()));
                state.evidence().stream().filter(e -> e.startsWith("FAIL")).findFirst()
                        .ifPresent(e -> lines.add("  验收失败：" + preview(e)));
            }
        }
        if (details) {
            lines.add("");
            run.plan().constraints().forEach(c -> lines.add("约束：" + c));
            lines.add("记录：" + (record == null ? "仅内存，本次不保存" : record));
        }
        lines.add("");
        if (run.status() == Status.COMPLETED) lines.add("机器验收全部通过，请继续人工审阅产物。");
        else if (run.status() == Status.BLOCKED) {
            lines.add("检查文件及证据后：");
            run.steps().stream().filter(s -> s.status() == StepStatus.BLOCKED)
                    .forEach(s -> lines.add("/workflow retry " + s.id()));
            lines.add("然后 /execute 继续；已发生的修改不会自动回滚。");
        } else if (run.status() == Status.READY) lines.add(details
                ? "审阅计划与检查条件后 /execute；/workflow status 查看详情。" : "当前步骤已通过，继续处理后续步骤。");
        else lines.add("Ctrl+C 取消；/workflow status 查看详情。");
        return List.copyOf(lines);
    }

    private static String evidenceLabel(StepRun step) {
        return step.status() == StepStatus.RUNNING || step.status() == StepStatus.PENDING ? "上次验收：" : "验收证据：";
    }
    private static String checkText(PlanSpec.Check check) {
        return switch (check.type()) {
            case "command" -> "命令 " + check.command() + " · 超时 " + check.timeoutSeconds() + " 秒 · 退出码必须为 0";
            case "file_contains" -> "文件 " + check.path() + " 包含文本：" + check.value();
            default -> "文件存在：" + check.path();
        };
    }
    private static String preview(String value) {
        String text = value.replace('\n', ' ');
        return text.length() <= 180 ? text : text.substring(0, 180) + "…（完整信息见 /workflow status）";
    }
}
