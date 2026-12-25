package com.clicoding.workflow;

import java.util.Map;

/** 内置角色明确职责及只读上限；步骤可以进一步收窄能力。 */
public record AgentRole(String name, boolean readOnly, String instruction) {
    private static final Map<String, AgentRole> ROLES = Map.of(
            "general", new AgentRole("general", false, "完成当前任务并提供可核对的结论。"),
            "coder", new AgentRole("coder", false, "聚焦实现与回归，遵守项目规范，不擅自放宽验收。"),
            "researcher", new AgentRole("researcher", true, "只读调查，区分已查证事实、推论和未覆盖范围。"),
            "reviewer", new AgentRole("reviewer", true, "只读审查，指出问题证据、影响和建议，不修改文件。"));
    public static AgentRole named(String name) {
        AgentRole role = ROLES.get(name);
        if (role == null) throw new IllegalArgumentException("未知角色：" + name);
        return role;
    }
    public static boolean readOnly(PlanSpec.Step step) {
        return named(step.role()).readOnly() || "read-only".equals(step.mode());
    }
}
