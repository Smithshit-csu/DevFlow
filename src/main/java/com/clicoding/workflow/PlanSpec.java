package com.clicoding.workflow;

import java.util.List;

/** 模型只负责描述计划；运行状态由工作流维护，不能由模型提交“已完成”。 */
public record PlanSpec(String goal, List<String> constraints, List<Step> steps) {
    public PlanSpec {
        constraints = constraints == null ? List.of() : List.copyOf(constraints);
        steps = steps == null ? List.of() : List.copyOf(steps);
    }

    /** 稳定 ID 将依赖、验收证据与重试定位到同一步。 */
    public record Step(String id, String description, List<String> dependsOn,
                       List<String> expectedFiles, String acceptanceCriteria, List<Check> checks,
                       String type, String role, String mode, List<String> skills, int maxRounds,
                       String command, int timeoutSeconds) {
        /** 旧计划没有执行元数据时保持原有 Agent 步骤行为。 */
        public Step(String id, String description, List<String> dependsOn, List<String> expectedFiles,
                    String acceptanceCriteria, List<Check> checks) {
            this(id, description, dependsOn, expectedFiles, acceptanceCriteria, checks,
                    "agent", "general", null, List.of(), 0, null, 0);
        }
        public Step {
            type = type == null ? "agent" : type;
            role = role == null ? "general" : role;
            skills = skills == null ? List.of() : List.copyOf(skills);
            dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
            expectedFiles = expectedFiles == null ? List.of() : List.copyOf(expectedFiles);
            checks = checks == null ? List.of() : List.copyOf(checks);
        }
    }

    /** 支持文件存在、文本包含、命令退出码三类机器验收，文字标准同时供人工审阅。 */
    public record Check(String type, String path, String value, String command, int timeoutSeconds) {}
}
