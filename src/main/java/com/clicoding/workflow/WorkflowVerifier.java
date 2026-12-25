package com.clicoding.workflow;

import com.clicoding.agent.AgentListener;
import com.clicoding.hook.HookRunner;
import com.clicoding.llm.ToolCall;
import com.clicoding.os.ProcessIO;
import com.clicoding.os.ShellSupport;
import com.clicoding.tool.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** 独立于模型判断验收结果；命令仍通过工具注册表的权限、Hook、产物和追踪通道。 */
public final class WorkflowVerifier {
    private final Workspace workspace;
    private final PermissionManager permissions;
    private final HookRunner hooks;
    public WorkflowVerifier(Workspace workspace, PermissionManager permissions, HookRunner hooks) {
        this.workspace = workspace; this.permissions = permissions; this.hooks = hooks;
    }

    /** 未实际执行的检查（权限拒绝、Hook 拦截）直接阻塞，不触发模型自动修正。 */
    public record Verification(boolean passed, boolean retryable, List<String> evidence) {
        public Verification { evidence = List.copyOf(evidence); }
    }
    public Verification verify(PlanSpec.Step step, AgentListener listener) throws IOException {
        List<String> evidence = new ArrayList<>();
        boolean passed = true;
        for (var check : step.checks()) {
            if (Thread.currentThread().isInterrupted()) return new Verification(false, false, evidence);
            VerificationTool tool = new VerificationTool(check, workspace);
            ToolRegistry registry = new ToolRegistry(permissions, hooks);
            registry.register(tool);
            ToolCall call = new ToolCall(UUID.randomUUID().toString(), tool.name(), PlanValidator.JSON.writeValueAsString(check));
            listener.onToolCall(call);
            ToolResult result = registry.execute(call);
            listener.onToolResult(result);
            evidence.add(limit((result.success() ? "PASS " : "FAIL ") + tool.label() + "\n" + result.content(), 6000));
            passed &= result.success();
            if (!tool.executed || Thread.currentThread().isInterrupted()) return new Verification(false, false, evidence);
        }
        return new Verification(passed, !passed, evidence);
    }

    static String limit(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max - 16) + "\n[后续内容已省略]";
    }

    /** 验收条件在构造时绑定，避免工具参数被模型或展示层改写成另一项检查。 */
    private static final class VerificationTool implements Tool {
        private final PlanSpec.Check check;
        private final Workspace workspace;
        private boolean executed;
        private VerificationTool(PlanSpec.Check check, Workspace workspace) { this.check = check; this.workspace = workspace; }
        @Override public String name() { return "workflow_verify"; }
        @Override public String description() { return "验证已审阅计划的验收条件"; }
        @Override public Map<String, Object> parameterSchema() { return Map.of("type", "object", "properties", Map.of()); }
        @Override public boolean isReadOnly() { return !check.type().equals("command"); }
        @Override public List<String> targetPaths(Map<String, Object> args) {
            return check.path() == null ? List.of() : List.of(check.path());
        }
        String label() {
            return check.type().equals("command") ? "命令：" + check.command() + "（超时 " + check.timeoutSeconds() + "s）"
                    : check.type() + " " + check.path() + (check.value() == null ? "" : " 包含 " + check.value());
        }
        @Override public String describeAction(Map<String, Object> args) { return "工作流验收 " + label(); }
        @Override public ToolResult execute(Map<String, Object> args) throws Exception {
            executed = true;
            if (check.type().equals("command")) {
                ProcessBuilder builder = new ProcessBuilder(ShellSupport.shellCommand(check.command())).directory(workspace.root().toFile());
                ShellSupport.sanitizeEnvironment(builder.environment());
                var result = ProcessIO.run(builder, null, Duration.ofSeconds(check.timeoutSeconds()), 16_384);
                String content = "exitCode=" + result.exitCode() + ", timedOut=" + result.timedOut()
                        + ", truncated=" + result.truncated() + "\n" + result.stdout() + "\n" + result.stderr();
                return !result.timedOut() && result.exitCode() == 0 ? ToolResult.ok(content) : ToolResult.error(content);
            }
            // 每次检查都重新解析实际路径，计划保存之后出现的符号链接也要拦住。
            Path path = PlanValidator.path(check.path(), workspace);
            if (!Files.isRegularFile(path)) return ToolResult.error("文件不存在或不是普通文件");
            if (check.type().equals("file_exists")) return ToolResult.ok("文件存在：" + check.path());
            try (var input = Files.newInputStream(path)) {
                byte[] bytes = input.readNBytes(262_145);
                if (bytes.length > 262_144) return ToolResult.error("文件超过 256 KiB，请改用验收命令检查");
                return new String(bytes, StandardCharsets.UTF_8).contains(check.value())
                        ? ToolResult.ok("文件包含预期文本：" + check.value()) : ToolResult.error("文件未包含预期文本：" + check.value());
            }
        }
    }
}
