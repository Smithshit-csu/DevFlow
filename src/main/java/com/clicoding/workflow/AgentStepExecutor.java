package com.clicoding.workflow;

import com.clicoding.agent.*;
import com.clicoding.llm.LlmProvider;
import com.clicoding.tool.ToolRegistry;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/** 每步使用独立上下文，注入目标、依赖结论和失败证据，并复用原有 AgentLoop 及工具权限。 */
public final class AgentStepExecutor implements StepExecutor {
    private final LlmProvider provider;
    private final ToolRegistry tools;
    private final boolean stream;
    private final ContextCompressor compressor;
    private final int maxRounds;
    private final Function<List<String>, String> skills;
    private final Function<String, String> references;
    private static final Set<String> READ_TOOLS = Set.of("read_file", "list_dir", "glob", "grep", "read_artifact", "search_artifact", "search_memory");
    private final int window;
    public AgentStepExecutor(LlmProvider provider, ToolRegistry tools, boolean stream, int window, ContextCompressor compressor) {
        this(provider, tools, stream, window, compressor, AgentLoop.DEFAULT_MAX_ROUNDS);
    }
    public AgentStepExecutor(LlmProvider provider, ToolRegistry tools, boolean stream, int window,
                             ContextCompressor compressor, int maxRounds) {
        this(provider, tools, stream, window, compressor, maxRounds, names -> {
            if (!names.isEmpty()) throw new IllegalArgumentException("未配置技能解析器");
            return "";
        });
    }
    public AgentStepExecutor(LlmProvider provider, ToolRegistry tools, boolean stream, int window,
                             ContextCompressor compressor, int maxRounds, Function<List<String>, String> skills) {
        this(provider, tools, stream, window, compressor, maxRounds, skills, query -> "");
    }
    public AgentStepExecutor(LlmProvider provider, ToolRegistry tools, boolean stream, int window,
                             ContextCompressor compressor, int maxRounds, Function<List<String>, String> skills,
                             Function<String, String> references) {
        this.provider = provider; this.tools = tools; this.stream = stream; this.compressor = compressor;
        this.maxRounds = maxRounds; this.skills = skills;
        this.window = window;
        this.references = references;
    }
    @Override public void validate(PlanSpec plan) {
        for (var step : plan.steps()) if (step.type().equals("agent")) {
            AgentRole.named(step.role()); skills.apply(step.skills());
        }
    }
    @Override public AgentResult execute(PlanSpec plan, PlanSpec.Step step, List<WorkflowRun.StepRun> completed,
                                         String feedback, String projectPrompt, AgentListener listener) {
        validate(plan);
        AgentRole role = AgentRole.named(step.role());
        boolean readOnly = AgentRole.readOnly(step);
        ToolRegistry selected = readOnly ? tools.subset(t -> READ_TOOLS.contains(t.name()) && t.isReadOnly()) : tools;
        int rounds = step.maxRounds() == 0 ? maxRounds : Math.min(maxRounds, step.maxRounds());
        AgentLoop loop = new AgentLoop(provider, selected, stream, rounds, compressor, references);
        Conversation conversation = new Conversation(projectPrompt + "\n角色：" + role.name() + "。" + role.instruction()
                + "\n你在执行工作流中的一个步骤。只处理当前步骤，遵守全局约束。"
                + "expectedFiles 是预期产物，不是路径权限白名单。不得放宽验收条件；程序会独立验收。"
                + skills.apply(step.skills()), window);
        StringBuilder message = new StringBuilder("总目标：").append(plan.goal()).append("\n约束：").append(plan.constraints())
                .append("\n当前步骤：").append(step.description()).append("\n预期文件：").append(step.expectedFiles())
                .append("\n验收标准：").append(step.acceptanceCriteria()).append("\n机器验收：").append(step.checks())
                .append("\n已经完成的依赖结论（仅供参考，需要时重新读文件）：\n");
        for (var prior : completed) if (step.dependsOn().contains(prior.id()))
            message.append(prior.id()).append(": ").append(WorkflowVerifier.limit(prior.summary(), 1500))
                    .append("\n验收证据：").append(WorkflowVerifier.limit(prior.evidence().toString(), 1000)).append('\n');
        if (!feedback.isBlank()) message.append("\n上次尝试反馈，请检查并修正实现，不得改验收标准：\n").append(feedback);
        conversation.addUser(message.toString());
        return loop.run(conversation, listener);
    }
}
