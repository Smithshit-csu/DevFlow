package com.clicoding.workflow;

import com.clicoding.agent.*;
import com.clicoding.trace.Trace;
import com.clicoding.hook.*;
import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;
import static com.clicoding.workflow.WorkflowRun.*;

/** 按依赖串行推进状态机；模型执行完成和验收完成是两道独立的关卡。 */
public final class WorkflowEngine {
    private final WorkflowStore store;
    private final StepExecutor executor;
    private final WorkflowVerifier verifier;
    private final HookRunner hooks;
    public WorkflowEngine(WorkflowStore store, StepExecutor executor, WorkflowVerifier verifier) {
        this(store, executor, verifier, HookRunner.NONE);
    }
    public WorkflowEngine(WorkflowStore store, StepExecutor executor, WorkflowVerifier verifier, HookRunner hooks) {
        this.store = store; this.executor = executor; this.verifier = verifier;
        this.hooks = hooks;
    }
    public void validatePlan(PlanSpec plan) { executor.validate(plan); }
    public WorkflowRun execute(WorkflowRun initial, String projectPrompt, AgentListener listener,
                               Consumer<WorkflowRun> changed) throws IOException {
        try (var lease = store.lease(initial.id());
             var span = Trace.span("workflow", Map.of("workflowId", initial.id(), "version", initial.version()))) {
            // 持久化乐观版本检查在副作用之前完成，拒绝过期 CLI 持有的快照。
            if (!store.read(initial.id()).equals(initial)) throw new IOException("工作流已变化，请重新 resume");
            validatePlan(initial.plan());
            if (initial.steps().stream().anyMatch(s -> s.status() == StepStatus.RUNNING))
                throw new IOException("存在未结束步骤，请先 resume 并检查后 retry");
            WorkflowRun run = initial;
            if (run.status() == Status.COMPLETED || run.status() == Status.BLOCKED || Thread.currentThread().isInterrupted()) return run;
            boolean finished = false;
            try {
            HookDecision start = lifecycle(HookEvent.WORKFLOW_START, run, null, listener);
            if (!start.allowed()) {
                var first = run.plan().steps().stream().filter(s -> initial.step(s.id()).status() == StepStatus.PENDING
                        && s.dependsOn().stream().allMatch(d -> initial.step(d).status() == StepStatus.PASSED)).findFirst().orElseThrow();
                run = commit("workflow_blocked", run.update(new StepRun(first.id(), StepStatus.BLOCKED,
                        run.step(first.id()).attempts(), WorkflowVerifier.limit("WorkflowStart 拦截：" + start.reason(), 4000), List.of()), Status.BLOCKED), changed);
                lifecycle(HookEvent.STEP_BLOCKED, run, first.id(), listener);
                finished = true;
                return run;
            }
            while (run.status() != Status.COMPLETED && run.status() != Status.BLOCKED) {
                if (Thread.currentThread().isInterrupted()) break;
                if (run.steps().stream().anyMatch(s -> s.status() == StepStatus.RUNNING))
                    throw new IOException("存在未结束步骤，请先 resume 并检查后 retry");
                Set<String> passed = new HashSet<>();
                run.steps().stream().filter(s -> s.status() == StepStatus.PASSED).forEach(s -> passed.add(s.id()));
                WorkflowRun snapshot = run;
                PlanSpec.Step step = run.plan().steps().stream().filter(s -> snapshot.step(s.id()).status() == StepStatus.PENDING)
                        .filter(s -> passed.containsAll(s.dependsOn())).findFirst().orElse(null);
                if (step == null) throw new IOException("没有可执行步骤，请检查阻塞状态");
                StepRun previousAttempt = run.step(step.id());
                String feedback = previousAttempt.attempts() == 0 ? "" : WorkflowVerifier.limit(
                        previousAttempt.summary() + "\n" + String.join("\n", previousAttempt.evidence()), 6000);
                for (int attempt = 0; attempt < 2; attempt++) {
                    if (Thread.currentThread().isInterrupted()) break;
                    StepRun before = run.step(step.id());
                    HookDecision gate = lifecycle(HookEvent.STEP_START, run, step.id(), listener);
                    if (!gate.allowed()) {
                        run = commit("step_blocked", run.update(new StepRun(step.id(), StepStatus.BLOCKED,
                                before.attempts(), WorkflowVerifier.limit("StepStart 拦截：" + gate.reason(), 4000), before.evidence()), Status.BLOCKED), changed);
                        lifecycle(HookEvent.STEP_BLOCKED, run, step.id(), listener);
                        break;
                    }
                    run = commit("step_started", run.update(new StepRun(step.id(), StepStatus.RUNNING,
                            before.attempts() + 1, before.summary(), before.evidence()), Status.RUNNING), changed);
                    Attempt result = attempt(run, step, feedback, projectPrompt, listener);
                    if (result.passed()) {
                        boolean allOthersPassed = run.steps().stream().allMatch(s -> s.id().equals(step.id()) || s.status() == StepStatus.PASSED);
                        run = commit("step_passed", run.update(new StepRun(step.id(), StepStatus.PASSED,
                                run.step(step.id()).attempts(), result.summary(), result.evidence()),
                                allOthersPassed ? Status.COMPLETED : Status.READY), changed);
                        lifecycle(HookEvent.STEP_PASSED, run, step.id(), listener);
                        break;
                    }
                    boolean repair = result.retryable() && attempt == 0 && !Thread.currentThread().isInterrupted();
                    run = commit(repair ? "verification_failed" : "step_blocked", run.update(new StepRun(step.id(),
                            repair ? StepStatus.RUNNING : StepStatus.BLOCKED, run.step(step.id()).attempts(),
                            result.summary(), result.evidence()), repair ? Status.RUNNING : Status.BLOCKED), changed);
                    if (!repair) { lifecycle(HookEvent.STEP_BLOCKED, run, step.id(), listener); break; }
                    feedback = WorkflowVerifier.limit(String.join("\n", result.evidence()), 6000);
                    listener.onWarning("步骤 " + step.id() + " 验收失败，开始一次修正；验收条件保持原样");
                }
                if (Thread.currentThread().isInterrupted() && run.status() == Status.RUNNING) {
                    var current = run.step(step.id());
                    run = commit("step_blocked", run.update(new StepRun(current.id(), StepStatus.BLOCKED,
                            current.attempts(), "任务已取消，请检查修改后显式 retry", current.evidence()), Status.BLOCKED), changed);
                }
            }
            span.finish(run.status() == Status.COMPLETED ? "ok" : "blocked", Map.of("state", run.status().name()));
            finished = true;
            return run;
            } finally {
                if (!Thread.currentThread().isInterrupted()) {
                    HookDecision end = hooks.run(HookContext.workflow(HookEvent.WORKFLOW_END, run.id(), null,
                            finished ? run.status().name() : "ERROR", 0));
                    reportNotice(end, listener);
                }
            }
        }
    }

    private HookDecision lifecycle(HookEvent event, WorkflowRun run, String step, AgentListener listener) {
        if (Thread.currentThread().isInterrupted()) return HookDecision.block("任务已取消");
        int attempt = step == null ? 0 : run.step(step).attempts() + (event == HookEvent.STEP_START ? 1 : 0);
        HookDecision decision = hooks.run(HookContext.workflow(event, run.id(), step, run.status().name(), attempt));
        if (event.failClosedOnFault()) {
            if (decision.note() != null) listener.onWarning(decision.note());
        } else reportNotice(decision, listener);
        return decision;
    }
    private static void reportNotice(HookDecision decision, AgentListener listener) {
        if (!decision.allowed()) listener.onWarning("完成事件 Hook 提示（不回滚已保存结果）：" + decision.reason());
        if (decision.note() != null) listener.onWarning(decision.note());
    }

    private Attempt attempt(WorkflowRun run, PlanSpec.Step step, String feedback, String prompt, AgentListener listener) {
        try (var span = Trace.span("workflow_step", Map.of("workflowId", run.id(), "stepId", step.id(),
                "attempt", run.step(step.id()).attempts()));
             var hookScope = HookScope.bind(run.id(), step.id(), "RUNNING", run.step(step.id()).attempts())) {
            AgentResult result = executor.execute(run.plan(), step,
                    run.steps().stream().filter(s -> s.status() == StepStatus.PASSED).toList(), feedback, prompt, listener);
            if (!result.isCompleted() || Thread.currentThread().isInterrupted())
                return new Attempt(false, false, WorkflowVerifier.limit("执行未完成：" + result.status()
                        + "\n" + result.textOrEmpty() + "\n" + (result.detail() == null ? "" : result.detail()), 4000), List.of());
            var verification = verifier.verify(step, listener);
            if (Thread.currentThread().isInterrupted())
                return new Attempt(false, false, "验收已取消；请检查已产生的修改后显式 retry", verification.evidence());
            boolean passed = verification.passed() && !Thread.currentThread().isInterrupted();
            span.finish(passed ? "ok" : "blocked", Map.of("verified", passed));
            return new Attempt(passed, verification.retryable(), WorkflowVerifier.limit(result.textOrEmpty(), 4000), verification.evidence());
        } catch (RuntimeException | IOException e) {
            return new Attempt(false, false, WorkflowVerifier.limit("执行异常：" + e.getClass().getSimpleName() + " " + e.getMessage(), 4000), List.of());
        }
    }

    private WorkflowRun commit(String event, WorkflowRun run, Consumer<WorkflowRun> changed) throws IOException {
        // FileChannel 遇到中断会直接关闭；短暂清除标记，确保“取消”本身也能保存，再交还中断。
        boolean interrupted = Thread.interrupted();
        try { store.append(event, run); changed.accept(run); return run; }
        finally { if (interrupted) Thread.currentThread().interrupt(); }
    }
    /** 一次尝试的结果，权限拒绝和执行中断不属于可以自动修正的验收失败。 */
    private record Attempt(boolean passed, boolean retryable, String summary, List<String> evidence) {}
}
