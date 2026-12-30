package com.clicoding.workflow;

import com.clicoding.agent.*;
import com.clicoding.llm.ToolCall;
import com.clicoding.os.CommandExecutor;
import com.clicoding.tool.*;
import java.time.Duration;
import java.util.*;

/** 按步骤类型分派；命令通过同一权限与 Hook 通道执行，退出码独立于模型判断。 */
public final class MixedStepExecutor implements StepExecutor {
    private final Workspace workspace;
    private final ToolRegistry tools;
    private final StepExecutor agents;
    private final CommandExecutor commands;
    public MixedStepExecutor(Workspace workspace, ToolRegistry tools, StepExecutor agents) {
        this(workspace, tools, agents, CommandExecutor.HOST);
    }
    public MixedStepExecutor(Workspace workspace, ToolRegistry tools, StepExecutor agents, CommandExecutor commands) {
        this.workspace = workspace; this.tools = tools; this.agents = agents;
        this.commands = commands;
    }
    @Override public void validate(PlanSpec plan) { agents.validate(plan); }
    @Override public AgentResult execute(PlanSpec plan, PlanSpec.Step step, List<WorkflowRun.StepRun> completed,
                                         String feedback, String prompt, AgentListener listener) {
        if (step.type().equals("agent")) return agents.execute(plan, step, completed, feedback, prompt, listener);
        if (!step.type().equals("command")) throw new IllegalArgumentException("未知步骤类型");
        ToolRegistry registry = tools.subset(t -> false);
        registry.register(new CommandStepTool(step, workspace, commands));
        try {
            ToolCall call = new ToolCall(UUID.randomUUID().toString(), "workflow_command",
                    PlanValidator.JSON.writeValueAsString(Map.of("command", step.command(), "timeoutSeconds", step.timeoutSeconds())));
            listener.onToolCall(call);
            ToolResult result = registry.execute(call);
            listener.onToolResult(result);
            if (Thread.currentThread().isInterrupted()) return AgentResult.of(AgentResult.Status.CANCELLED, result.content(), 0, "命令已取消");
            return result.success() ? AgentResult.completed(result.content(), 0)
                    : AgentResult.of(AgentResult.Status.EXECUTION_FAILED, result.content(), 0, "命令步骤失败");
        } catch (java.io.IOException e) { throw new IllegalStateException(e); }
    }

    /** 绑定经校验的命令，传给注册表的 JSON 只负责展示和 Hook 上下文。 */
    private record CommandStepTool(PlanSpec.Step step, Workspace workspace, CommandExecutor commands) implements Tool {
        @Override public String name() { return "workflow_command"; }
        @Override public String description() { return "执行当前工作流的命令步骤"; }
        @Override public Map<String, Object> parameterSchema() { return Map.of("type", "object", "properties", Map.of()); }
        @Override public String describeAction(Map<String, Object> args) {
            return "执行步骤 " + step.id() + "\n" + step.command() + "\n超时：" + step.timeoutSeconds()
                    + " 秒\n执行环境：" + commands.environment();
        }
        @Override public ToolResult execute(Map<String, Object> args) throws Exception {
            var result = commands.run(workspace.root(), step.command(), Duration.ofSeconds(step.timeoutSeconds()),
                    16_384, false, null);
            String output = "exitCode=" + result.exitCode() + ", timedOut=" + result.timedOut() + ", truncated=" + result.truncated()
                    + "\n" + result.stdout() + "\n" + result.stderr();
            return result.exitCode() == 0 && !result.timedOut() ? ToolResult.ok(output) : ToolResult.error(output);
        }
    }
}
