package com.clicoding.workflow;

import com.clicoding.agent.AgentListener;
import com.clicoding.agent.AgentResult;
import java.util.List;

/** 工作流只依赖步骤执行契约，离线评测可以替换执行器而无需启动终端或真实模型。 */
@FunctionalInterface
public interface StepExecutor {
    /** 接收计划前校验角色、技能等运行时引用，失败不得开始执行。 */
    default void validate(PlanSpec plan) {}
    AgentResult execute(PlanSpec plan, PlanSpec.Step step, List<WorkflowRun.StepRun> completed,
                        String feedback, String projectPrompt, AgentListener listener);
}
