package com.clicoding.workflow;

import com.clicoding.tool.Workspace;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** 在模型与执行器之间校验协议、依赖和路径，拒绝不能确定执行含义的计划。 */
public final class PlanValidator {
    public static final int MAX_JSON_BYTES = 96 * 1024;
    public static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private PlanValidator() {}

    public static PlanSpec parse(String json, Workspace workspace) throws IOException {
        if (json == null || json.length() > MAX_JSON_BYTES) throw new IOException("计划 JSON 超出限额");
        try {
            PlanSpec plan = JSON.readValue(json, PlanSpec.class);
            validate(plan, workspace);
            return plan;
        } catch (IllegalArgumentException e) { throw new IOException("计划无效：" + e.getMessage(), e); }
    }

    public static void validate(PlanSpec plan, Workspace workspace) {
        require(plan != null, "缺少计划");
        text(plan.goal(), 4000, "目标");
        require(plan.constraints().size() <= 8, "约束最多 8 条");
        plan.constraints().forEach(s -> text(s, 1000, "约束"));
        require(!plan.steps().isEmpty() && plan.steps().size() <= 12, "步骤数量必须为 1~12");
        Map<String, PlanSpec.Step> index = new LinkedHashMap<>();
        for (var step : plan.steps()) {
            require(step != null && step.id() != null && step.id().matches("[a-zA-Z][a-zA-Z0-9_-]{0,31}"), "步骤 ID 格式错误");
            require(index.putIfAbsent(step.id(), step) == null, "重复步骤 ID：" + step.id());
            text(step.description(), 2000, "步骤描述");
            text(step.acceptanceCriteria(), 2000, "验收标准");
            require(Set.of("agent", "command").contains(step.type()), "不支持的步骤类型：" + step.type());
            require(step.maxRounds() >= 0 && step.maxRounds() <= 200, "步骤轮数必须为 0~200，0 表示使用全局预算");
            AgentRole role = AgentRole.named(step.role());
            require(step.mode() == null || Set.of("read-only", "full").contains(step.mode()), "执行模式必须为 read-only/full");
            require(!role.readOnly() || !"full".equals(step.mode()), "只读角色不能升级为 full");
            require(step.skills().size() <= 4 && new HashSet<>(step.skills()).size() == step.skills().size(), "技能最多 4 个且不能重复");
            for (String skill : step.skills()) require(skill.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}"), "技能名称格式错误");
            if (step.type().equals("command")) {
                text(step.command(), 2048, "步骤命令");
                require(step.timeoutSeconds() >= 1 && step.timeoutSeconds() <= 120, "步骤命令超时必须为 1~120 秒");
                require(step.role().equals("general") && step.mode() == null && step.skills().isEmpty() && step.maxRounds() == 0,
                        "命令步骤不能携带 Agent 角色、技能、模式或轮数");
            } else require(step.command() == null && step.timeoutSeconds() == 0, "Agent 步骤不能携带命令字段");
            require(step.expectedFiles().size() <= 12, "预期文件最多 12 个");
            step.expectedFiles().forEach(s -> path(s, workspace));
            require(step.dependsOn().size() <= 12 && new HashSet<>(step.dependsOn()).size() == step.dependsOn().size(), "依赖过多或重复");
            require(!step.checks().isEmpty() && step.checks().size() <= 4, "每步必须提供 1~4 个机器验收项");
            for (var check : step.checks()) {
                require(check != null && check.type() != null, "缺少验收类型");
                switch (check.type()) {
                    case "file_exists", "file_contains" -> {
                        path(check.path(), workspace);
                        require(check.command() == null && check.timeoutSeconds() == 0, "文件检查不能携带命令");
                        if (check.type().equals("file_contains")) text(check.value(), 4096, "匹配文本");
                        else require(check.value() == null, "存在检查不能携带匹配文本");
                    }
                    case "command" -> {
                        require(!AgentRole.readOnly(step), "只读 Agent 步骤不能配置命令验收，请使用独立命令步骤");
                        text(check.command(), 2048, "验收命令");
                        require(check.path() == null && check.value() == null, "命令检查不能携带文件条件");
                        require(check.timeoutSeconds() >= 1 && check.timeoutSeconds() <= 120, "命令超时必须为 1~120 秒");
                    }
                    default -> throw new IllegalArgumentException("未知验收类型：" + check.type());
                }
            }
        }
        for (var step : plan.steps()) for (String dependency : step.dependsOn())
            require(index.containsKey(dependency), "不存在的依赖：" + dependency);
        Set<String> done = new HashSet<>(), visiting = new HashSet<>();
        for (var step : plan.steps()) visit(step.id(), index, done, visiting);
    }

    private static void visit(String id, Map<String, PlanSpec.Step> index, Set<String> done, Set<String> visiting) {
        if (done.contains(id)) return;
        require(visiting.add(id), "依赖存在循环：" + id);
        for (String dep : index.get(id).dependsOn()) visit(dep, index, done, visiting);
        visiting.remove(id); done.add(id);
    }

    public static Path path(String value, Workspace workspace) {
        text(value, 512, "工作区相对路径");
        Path relative = Path.of(value);
        require(!relative.isAbsolute() && !value.contains(":"), "必须使用工作区相对路径：" + value);
        Path resolved = workspace.resolve(value);
        require(workspace.contains(resolved), "路径越过工作区：" + value);
        return resolved;
    }

    private static void text(String value, int max, String label) {
        require(value != null && !value.isBlank() && value.length() <= max && value.indexOf('\0') < 0,
                label + "为空或超出长度限制");
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}
