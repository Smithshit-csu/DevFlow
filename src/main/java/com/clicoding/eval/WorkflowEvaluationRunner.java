package com.clicoding.eval;

import com.clicoding.agent.*;
import com.clicoding.artifact.*;
import com.clicoding.hook.*;
import com.clicoding.llm.*;
import com.clicoding.skill.SkillStore;
import com.clicoding.tool.*;
import com.clicoding.tool.impl.*;
import com.clicoding.trace.*;
import com.clicoding.workflow.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** 隔离执行固定工作流并独立核对产物；预期阻塞的场景通过不计作工作流完成。 */
public final class WorkflowEvaluationRunner {
    public Map<String, Object> run(Path suiteFile, Path output, int repeats, boolean live, int maxRounds,
                                    int timeoutSeconds, EvaluationRunner.ProviderFactory providers) throws IOException {
        return run(suiteFile, output, repeats, live, maxRounds, timeoutSeconds, 20, providers);
    }
    public Map<String, Object> run(Path suiteFile, Path output, int repeats, boolean live, int maxRounds,
                                    int timeoutSeconds, int subAgentMaxRounds, EvaluationRunner.ProviderFactory providers) throws IOException {
        if (repeats < 1 || repeats > 5 || maxRounds < 1 || maxRounds > 200 || timeoutSeconds < 1 || timeoutSeconds > 300)
            throw new IllegalArgumentException("repeats=1~5、max-rounds=1~200、timeout-seconds=1~300");
        if (subAgentMaxRounds < 1 || subAgentMaxRounds > 200) throw new IllegalArgumentException("子任务预算必须为 1~200");
        byte[] bytes;
        try (var input = Files.newInputStream(suiteFile)) {
            bytes = input.readNBytes(1_048_577);
            if (bytes.length > 1_048_576) throw new IOException("评测清单超过 1 MiB");
        }
        JsonNode suite = PlanValidator.JSON.readTree(bytes);
        JsonNode tasks = suite == null ? null : suite.get("tasks");
        if (tasks == null || !tasks.isArray() || tasks.isEmpty() || tasks.size() > 32) throw new IOException("工作流清单需要 1~32 个 tasks");
        Set<String> ids = new HashSet<>();
        for (JsonNode task : tasks) {
            String id = task.path("id").asText();
            if (!id.matches("[A-Za-z][A-Za-z0-9_-]{0,47}") || !ids.add(id)) throw new IOException("任务 ID 无效或重复");
            if (!Set.of("COMPLETED", "BLOCKED").contains(task.path("expected").path("status").asText()))
                throw new IOException("每个场景必须声明 expected.status=COMPLETED/BLOCKED");
            if (!task.path("assertions").isArray() || task.path("assertions").isEmpty() || task.path("assertions").size() > 32)
                throw new IOException("每个场景需要 1~32 项独立产物断言");
        }
        Files.createDirectories(output);
        Path directory = Files.createTempDirectory(output.toAbsolutePath(), "workflow-run-");
        List<Map<String, Object>> trials = new ArrayList<>();
        for (int repeat = 1; repeat <= repeats; repeat++) for (JsonNode task : tasks)
            trials.add(trial(task, repeat, directory, maxRounds, timeoutSeconds, subAgentMaxRounds, providers));
        long passed = trials.stream().filter(t -> "PASS".equals(t.get("status"))).count();
        long completed = trials.stream().filter(t -> "COMPLETED".equals(t.get("workflowStatus"))).count();
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("mode", live ? "live" : "scripted"); report.put("createdAt", Instant.now().toString());
        report.put("suite", suiteFile.toAbsolutePath().toString()); report.put("suiteSha256", digest(bytes));
        report.put("harnessVersion", "workflow-v1"); report.put("maxRounds", maxRounds); report.put("timeoutSeconds", timeoutSeconds);
        report.put("subAgentMaxRounds", subAgentMaxRounds);
        report.put("repeats", repeats); report.put("trials", trials); report.put("passed", passed); report.put("failed", trials.size() - passed);
        report.put("scenarioPassRate", (double) passed / trials.size());
        report.put("workflowsCompleted", completed); report.put("workflowCompletionRate", (double) completed / trials.size());
        report.put("reportFile", directory.resolve("report.json").toString());
        PlanValidator.JSON.writerWithDefaultPrettyPrinter().writeValue(directory.resolve("report.json").toFile(), report);
        return report;
    }

    private Map<String, Object> trial(JsonNode task, int repeat, Path directory, int rounds, int timeout,
                                       int subAgentRounds, EvaluationRunner.ProviderFactory providers) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("task", task.path("id").asText()); result.put("repeat", repeat);
        long started = System.nanoTime();
        AtomicBoolean expired = new AtomicBoolean();
        Thread owner = Thread.currentThread();
        Thread timer = Thread.ofVirtual().start(() -> {
            try { Thread.sleep(Duration.ofSeconds(timeout)); expired.set(true); owner.interrupt(); }
            catch (InterruptedException ignored) { /* 试验结束，取消定时器。 */ }
        });
        try {
            Path trialDir = Files.createDirectory(directory.resolve(task.path("id").asText() + "-" + repeat));
            Path work = Files.createDirectory(trialDir.resolve("workspace"));
            Workspace workspace = new Workspace(work);
            result.put("workspace", work.toString());
            writeFiles(task.path("files"), workspace);
            List<Hook> configured = new ArrayList<>();
            if (task.path("hooks").size() > 8) throw new IOException("评测 Hook 最多 8 个");
            for (JsonNode hook : task.path("hooks")) {
                HookEvent event = HookEvent.fromWireName(hook.path("event").asText());
                if (event == null) throw new IOException("未知 Hook 事件");
                configured.add(new CommandHook(event, hook.path("matcher").asText("*"), hook.path("command").asText(),
                        hook.path("timeoutSeconds").asInt(5), work));
            }
            HookRunner hooks = new HookRunner(configured);
            String mode = task.path("permission").asText("auto");
            if (!Set.of("auto", "read-only", "ask").contains(mode)) throw new IOException("评测权限无效");
            var permissions = new DefaultPermissionManager(PermissionMode.fromString(mode), workspace);
            ToolRegistry tools = new ToolRegistry(permissions, hooks);
            tools.register(new ReadFileTool(workspace)); tools.register(new ListDirTool(workspace)); tools.register(new GlobTool(workspace));
            tools.register(new GrepTool(workspace)); tools.register(new WriteFileTool(workspace)); tools.register(new EditFileTool(workspace));
            tools.register(new BashTool(workspace)); tools.register(new MoveFileTool(workspace));
            SkillStore skills = SkillStore.scan(work.resolve("empty-user-skills"), work.resolve(".clicoding/skills"));
            if (!skills.problems().isEmpty()) throw new IOException("评测技能装载失败：" + skills.problems());
            tools.register(new SkillTool(skills));
            PlanSpec plan = PlanValidator.parse(task.path("plan").toString(), workspace);
            Path traceFile = trialDir.resolve("trace.jsonl");
            result.put("traceFile", traceFile.toString());
            LlmProvider source = providers.create(task);
            try (LlmProvider provider = new TracingProvider(source, (messages, definitions) ->
                         (long) TokenEstimator.estimateMessages(messages) + TokenEstimator.estimateTools(definitions));
                 TraceLog trace = new TraceLog(traceFile); var binding = Trace.bind(trace);
                 var archives = Artifacts.bind(new ArtifactStore(trialDir.resolve("artifacts")));
                 var span = Trace.span("workflow_eval", Map.of("task", task.path("id").asText(), "repeat", repeat))) {
                result.put("model", provider.modelName());
                var taskTool = new TaskTool(new AgentSubAgentRunner(provider, permissions, new RuleBasedCompressor(), work,
                        ModelLimits.contextWindow(provider.modelName()), SubAgentRecorder.NONE, hooks),
                        Math.min(subAgentRounds, task.path("subAgentMaxRounds").asInt(subAgentRounds)));
                tools.register(taskTool); taskTool.setToolSource(tools::all);
                var executor = new MixedStepExecutor(workspace, tools, new AgentStepExecutor(provider, tools, false,
                        ModelLimits.contextWindow(provider.modelName()), new RuleBasedCompressor(), rounds, skills::resolveBodies));
                WorkflowStore store = new WorkflowStore(trialDir.resolve("workflows"), workspace);
                WorkflowEngine engine = new WorkflowEngine(store, executor, new WorkflowVerifier(workspace, permissions, hooks), hooks);
                WorkflowService service = new WorkflowService(workspace, store, null, engine);
                WorkflowRun run = service.create(plan, "eval");
                run = service.execute("eval", "执行当前隔离工作区的固定任务。", new AgentListener() {}, ignored -> {});
                String retry = task.path("resumeAndRetry").asText("");
                if (!retry.isBlank()) {
                    if (run.status() != WorkflowRun.Status.BLOCKED) throw new IOException("恢复场景的首次运行应先阻塞");
                    result.put("beforeResume", run);
                    // 重新构建服务并从磁盘加载，不能依赖旧服务的 active Map。
                    service = new WorkflowService(workspace, new WorkflowStore(trialDir.resolve("workflows"), workspace), null, engine);
                    service.resume(run.id(), "resumed"); service.retry("resumed", retry);
                    run = service.execute("resumed", "继续固定任务，保留已通过步骤。", new AgentListener() {}, ignored -> {});
                }
                result.put("workflowId", run.id()); result.put("workflowStatus", run.status().name()); result.put("steps", run.steps());
                result.put("totalAttempts", run.steps().stream().mapToInt(WorkflowRun.StepRun::attempts).sum());
                result.put("additionalAttempts", run.steps().stream().mapToInt(s -> Math.max(0, s.attempts() - 1)).sum());
                result.put("passedSteps", run.steps().stream().filter(s -> s.status() == WorkflowRun.StepStatus.PASSED).count());
                result.put("blockedSteps", run.steps().stream().filter(s -> s.status() == WorkflowRun.StepStatus.BLOCKED).count());
                result.put("metrics", trace.summary(span.runId()));
                List<String> errors = assertResults(task, run, workspace);
                if (source instanceof ScriptedProvider scripted) {
                    result.put("scriptRemaining", scripted.remaining());
                    if (task.path("requireScriptConsumed").asBoolean(false) && scripted.remaining() != 0)
                        errors.add("回放脚本未完整消费，可能存在提前结束");
                }
                result.put("assertionErrors", errors);
                result.put("status", expired.get() ? "TIMEOUT" : errors.isEmpty() ? "PASS" : "FAIL");
                span.finish(errors.isEmpty() ? "ok" : "error", Map.of("workflowStatus", run.status().name()));
            }
        } catch (Exception e) {
            result.put("status", expired.get() ? "TIMEOUT" : "ERROR");
            result.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            timer.interrupt();
            try { timer.join(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (expired.get()) { result.put("status", "TIMEOUT"); Thread.interrupted(); }
            result.put("durationMillis", (System.nanoTime() - started) / 1_000_000);
        }
        return result;
    }

    private static void writeFiles(JsonNode files, Workspace workspace) throws IOException {
        if (!files.isMissingNode() && !files.isObject()) throw new IOException("files 必须为对象");
        if (files.size() > 128) throw new IOException("文件最多 128 个");
        var fields = files.fields();
        while (fields.hasNext()) {
            var entry = fields.next();
            if (!entry.getValue().isTextual() || entry.getValue().asText().length() > 262_144) throw new IOException("文件内容无效或过大");
            Path file = PlanValidator.path(entry.getKey(), workspace);
            Files.createDirectories(file.getParent()); Files.writeString(file, entry.getValue().asText());
        }
    }
    private static List<String> assertResults(JsonNode task, WorkflowRun run, Workspace workspace) throws IOException {
        List<String> errors = new ArrayList<>();
        if (!run.status().name().equals(task.path("expected").path("status").asText())) errors.add("工作流状态不符");
        var states = task.path("expected").path("steps").fields();
        while (states.hasNext()) {
            var entry = states.next(); var actual = run.step(entry.getKey()); var expected = entry.getValue();
            if (!actual.status().name().equals(expected.path("status").asText())) errors.add(entry.getKey() + " 状态不符");
            if (expected.has("attempts") && actual.attempts() != expected.path("attempts").asInt(-1)) errors.add(entry.getKey() + " 尝试次数不符");
        }
        for (JsonNode assertion : task.path("assertions")) {
            Path file = PlanValidator.path(assertion.path("path").asText(), workspace);
            boolean pass;
            switch (assertion.path("type").asText()) {
                case "not_exists" -> pass = !Files.exists(file);
                case "exists" -> pass = Files.isRegularFile(file);
                case "contains", "equals" -> {
                    String text = "";
                    if (Files.isRegularFile(file)) try (var input = Files.newInputStream(file)) {
                        byte[] bytes = input.readNBytes(262_145);
                        if (bytes.length > 262_144) throw new IOException("断言文件超过 256 KiB");
                        text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                    }
                    if (!assertion.path("value").isTextual()) throw new IOException("文本断言缺少 value");
                    pass = Files.isRegularFile(file) && (assertion.path("type").asText().equals("equals")
                            ? text.equals(assertion.path("value").asText()) : text.contains(assertion.path("value").asText()));
                }
                default -> throw new IOException("未知外部断言类型");
            }
            if (!pass) errors.add("产物断言失败：" + assertion.path("path").asText());
        }
        return errors;
    }
    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
