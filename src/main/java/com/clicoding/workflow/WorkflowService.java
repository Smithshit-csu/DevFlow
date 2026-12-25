package com.clicoding.workflow;

import com.clicoding.agent.AgentListener;
import com.clicoding.tool.Workspace;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import static com.clicoding.workflow.WorkflowRun.*;

/** 维护会话当前计划，隔离普通聊天与工作流，向 CLI 或未来其他界面提供同一个入口。 */
public final class WorkflowService {
    private final Workspace workspace;
    private final WorkflowStore store;
    private final PlanGenerator generator;
    private final WorkflowEngine engine;
    private final Map<String, WorkflowRun> active = new LinkedHashMap<>();
    public WorkflowService(Workspace workspace, WorkflowStore store, PlanGenerator generator, WorkflowEngine engine) {
        this.workspace = workspace; this.store = store; this.generator = generator; this.engine = engine;
    }
    public WorkflowRun current(String session) { return active.get(session); }
    public WorkflowStore store() { return store; }
    public WorkflowRun generate(String goal, String session, String projectPrompt, AgentListener listener) throws IOException {
        return create(generator.generate(goal, projectPrompt, listener), session);
    }
    public WorkflowRun importPlan(String relativePath, String session) throws IOException {
        Path path = PlanValidator.path(relativePath, workspace);
        if (!Files.isRegularFile(path)) throw new IOException("计划文件不存在");
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(PlanValidator.MAX_JSON_BYTES + 1);
            if (bytes.length > PlanValidator.MAX_JSON_BYTES) throw new IOException("计划文件超过 96 KiB");
            return create(PlanValidator.parse(new String(bytes, StandardCharsets.UTF_8), workspace), session);
        }
    }
    public WorkflowRun importTemplate(String relativePath, Map<String, String> parameters, String session) throws IOException {
        Path path = PlanValidator.path(relativePath, workspace);
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(PlanValidator.MAX_JSON_BYTES + 1);
            if (bytes.length > PlanValidator.MAX_JSON_BYTES) throw new IOException("模板超过 96 KiB");
            return create(WorkflowTemplate.instantiate(new String(bytes, StandardCharsets.UTF_8), parameters, workspace), session);
        }
    }
    public WorkflowRun create(PlanSpec plan, String session) throws IOException {
        PlanValidator.validate(plan, workspace);
        engine.validatePlan(plan);
        WorkflowRun run = WorkflowRun.create(plan, session, workspace.root().toString());
        try (var lease = store.lease(run.id())) { store.append("plan_created", run); }
        activate(session, run);
        return run;
    }
    public WorkflowRun resume(String id, String session) throws IOException {
        try (var lease = store.lease(id)) {
            WorkflowRun run = store.read(id).recovered(session);
            engine.validatePlan(run.plan());
            store.append("workflow_resumed", run);
            activate(session, run);
            return run;
        }
    }
    public WorkflowRun retry(String session, String stepId) throws IOException {
        WorkflowRun run = required(session);
        var step = run.steps().stream().filter(s -> s.id().equals(stepId)).findFirst()
                .orElseThrow(() -> new IOException("未找到步骤：" + stepId));
        if (step.status() != StepStatus.BLOCKED) throw new IOException("只能重试 BLOCKED 步骤");
        var definition = run.plan().steps().stream().filter(s -> s.id().equals(stepId)).findFirst().orElseThrow();
        if (definition.dependsOn().stream().anyMatch(d -> run.step(d).status() != StepStatus.PASSED))
            throw new IOException("依赖尚未完成，不能重试");
        try (var lease = store.lease(run.id())) {
            boolean blocked = run.steps().stream().anyMatch(s -> !s.id().equals(stepId) && s.status() == StepStatus.BLOCKED);
            WorkflowRun next = run.update(new StepRun(stepId, StepStatus.PENDING, step.attempts(), step.summary(), step.evidence()),
                    blocked ? Status.BLOCKED : Status.READY);
            store.append("retry_requested", next);
            activate(session, next);
            return next;
        }
    }
    public WorkflowRun execute(String session, String prompt, AgentListener listener, Consumer<WorkflowRun> changed) throws IOException {
        return engine.execute(required(session), prompt, listener, run -> { activate(session, run); changed.accept(run); });
    }
    private WorkflowRun required(String session) throws IOException {
        WorkflowRun run = current(session);
        if (run == null) throw new IOException("当前会话没有计划；先 /plan <任务>、/plan import <文件> 或 /workflow resume <ID>");
        return run;
    }
    private void activate(String session, WorkflowRun run) {
        active.put(session, run);
        if (active.size() > 32) active.remove(active.keySet().iterator().next());
    }
}
