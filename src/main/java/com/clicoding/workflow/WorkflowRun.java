package com.clicoding.workflow;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 不可变运行快照，每次状态迁移产生新版本，防止内存成功而持久化失败。 */
public record WorkflowRun(String id, int version, String sessionId, String workspace, PlanSpec plan,
                          Status status, List<StepRun> steps, String updatedAt) {
    public WorkflowRun { steps = List.copyOf(steps); }
    /** 总体状态只有所有步骤验收通过才进入 COMPLETED。 */
    public enum Status { READY, RUNNING, BLOCKED, COMPLETED }
    /** RUNNING 表示可能已有副作用；恢复时必须阻塞，不能自动重新运行。 */
    public enum StepStatus { PENDING, RUNNING, PASSED, BLOCKED }
    /** 证据与模型总结分开保存，attempts 累计真实执行次数。 */
    public record StepRun(String id, StepStatus status, int attempts, String summary, List<String> evidence) {
        public StepRun { evidence = List.copyOf(evidence); }
    }

    public static WorkflowRun create(PlanSpec plan, String sessionId, String workspace) {
        return new WorkflowRun(UUID.randomUUID().toString(), 1, sessionId, workspace, plan, Status.READY,
                plan.steps().stream().map(s -> new StepRun(s.id(), StepStatus.PENDING, 0, "", List.of())).toList(),
                Instant.now().toString());
    }
    public StepRun step(String id) {
        return steps.stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
    }
    public WorkflowRun update(StepRun next, Status status) {
        return new WorkflowRun(id, version + 1, sessionId, workspace, plan, status,
                steps.stream().map(s -> s.id().equals(next.id()) ? next : s).toList(), Instant.now().toString());
    }
    public WorkflowRun recovered(String session) {
        var next = steps.stream().map(s -> s.status() == StepStatus.RUNNING
                ? new StepRun(s.id(), StepStatus.BLOCKED, s.attempts(),
                    "上次执行未正常结束；请检查文件后显式 retry，已产生的修改不会回滚", s.evidence()) : s).toList();
        Status state = next.stream().anyMatch(s -> s.status() == StepStatus.BLOCKED) ? Status.BLOCKED : status;
        return new WorkflowRun(id, version + 1, session, workspace, plan, state, next, Instant.now().toString());
    }
}
