package com.clicoding.eval;

import com.clicoding.agent.*;
import com.clicoding.llm.*;
import com.clicoding.os.*;
import com.clicoding.tool.*;
import com.clicoding.tool.impl.*;
import com.clicoding.trace.*;
import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** 在全新工作区执行任务，以独立文件或进程断言验收，并输出可复查的报告和轨迹。 */
public final class EvaluationRunner {
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 每个试验单独创建 Provider，避免脚本索引与连接生命周期相互污染。 */
    @FunctionalInterface public interface ProviderFactory { LlmProvider create(JsonNode task); }

    public Map<String,Object> run(Path suiteFile, Path outputRoot, int repeats, boolean live,
                                  int maxRounds, int timeoutSeconds, boolean llmCompaction,
                                  ProviderFactory providers) throws IOException {
        return run(suiteFile, outputRoot, repeats, live, maxRounds, timeoutSeconds, llmCompaction,
                true, providers);
    }

    public Map<String,Object> run(Path suiteFile, Path outputRoot, int repeats, boolean live,
                                  int maxRounds, int timeoutSeconds, boolean llmCompaction,
                                  boolean artifacts, ProviderFactory providers) throws IOException {
        if (repeats < 1 || repeats > 10) throw new IllegalArgumentException("repeats 范围为 1～10");
        if (maxRounds < 1 || maxRounds > 100 || timeoutSeconds < 1 || timeoutSeconds > 600)
            throw new IllegalArgumentException("max-rounds 范围 1～100，timeout-seconds 范围 1～600");
        byte[] bytes;
        try (var in = Files.newInputStream(suiteFile)) { bytes = in.readNBytes(1_048_577); }
        if (bytes.length > 1_048_576) throw new IOException("评测清单超过 1 MiB");
        JsonNode suite = JSON.readTree(bytes);
        if (suite == null || !suite.path("tasks").isArray() || suite.path("tasks").isEmpty())
            throw new IllegalArgumentException("评测清单需要非空 tasks 数组");
        if (suite.path("tasks").size() * repeats > 256) throw new IllegalArgumentException("一次最多 256 个试验");
        Set<String> ids = new HashSet<>();
        for (JsonNode task : suite.path("tasks")) {
            String id = task.path("id").asText();
            if (!id.matches("[A-Za-z0-9_-]{1,64}") || !ids.add(id)) throw new IllegalArgumentException("非法或重复任务 ID：" + id);
            if (!task.path("checks").isArray() || task.path("checks").isEmpty()) throw new IllegalArgumentException("任务缺少独立 checks：" + id);
            if (task.path("checks").size() > 32 || !task.path("prompt").isTextual() || task.path("prompt").asText().isBlank())
                throw new IllegalArgumentException("任务需要非空 prompt，且 checks 最多 32 项");
        }
        Files.createDirectories(outputRoot);
        Path directory = Files.createTempDirectory(outputRoot, "run-").toAbsolutePath();
        Files.createDirectory(directory.resolve("traces"));
        Files.createDirectory(directory.resolve("trajectories"));
        Files.createDirectory(directory.resolve("workspaces"));
        List<Map<String,Object>> trials = new ArrayList<>();
        for (JsonNode task : suite.path("tasks")) for (int repeat = 1; repeat <= repeats; repeat++) {
            trials.add(trial(task, repeat, directory, suiteFile.toAbsolutePath().getParent(), maxRounds,
                    timeoutSeconds, llmCompaction, artifacts, providers));
        }
        long passed = trials.stream().filter(t -> t.get("status").equals("PASS")).count();
        long environment = trials.stream().filter(t -> t.get("status").equals("ENV_ERROR")).count();
        Map<String,Object> report = new LinkedHashMap<>();
        report.put("createdAt", java.time.Instant.now().toString());
        report.put("systemPromptVersion", "coding-eval-v1");
        report.put("harnessVersion", "0.1.0");
        report.put("mode", live ? "live" : "scripted");
        report.put("artifactsEnabled", artifacts);
        report.put("suite", suiteFile.toAbsolutePath().toString());
        report.put("suiteSha256", hash(bytes));
        report.put("repeats", repeats); report.put("maxRounds", maxRounds);
        report.put("timeoutSeconds", timeoutSeconds); report.put("compaction", llmCompaction ? "llm" : "rule");
        report.put("trials", trials); report.put("passed", passed);
        report.put("failed", trials.size() - passed - environment); report.put("environmentErrors", environment);
        report.put("successRate", trials.size() == environment ? null : (double)passed / (trials.size() - environment));
        report.put("metrics", EvaluationMetrics.summarize(trials));
        report.put("reportFile", directory.resolve("report.json").toString());
        JSON.writerWithDefaultPrettyPrinter().writeValue(directory.resolve("report.json").toFile(), report);
        return report;
    }

    private Map<String,Object> trial(JsonNode task, int repeat, Path directory, Path suiteDirectory, int maxRounds,
                                      int timeoutSeconds, boolean llmCompaction, boolean artifacts,
                                      ProviderFactory providers) {
        String id = task.path("id").asText();
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("task", id); result.put("repeat", repeat);
        long start = System.nanoTime();
        long deadline = start + secondsNanos(timeoutSeconds);
        Path work;
        try {
            work = Files.createTempDirectory(directory.resolve("workspaces"), id + "-");
            Workspace workspace = new Workspace(work);
            var fields = task.path("files").fields();
            int count = 0;
            while (fields.hasNext()) {
                var file = fields.next();
                if (++count > 128 || file.getValue().asText().length() > 262_144) throw new IOException("任务文件额度超限");
                Path target = safe(workspace, file.getKey());
                Files.createDirectories(target.getParent());
                Files.writeString(target, file.getValue().asText());
            }
            writeLogs(task.path("logs"), workspace);
            result.put("workspace", work.toString());
        } catch (Exception e) {
            result.put("status", "ENV_ERROR"); result.put("error", e.getClass().getSimpleName());
            result.put("failureKind", "WORKSPACE_SETUP");
            result.put("durationMillis", (System.nanoTime()-start)/1_000_000);
            return result;
        }
        Path traceFile = directory.resolve("traces").resolve(id + "-" + repeat + ".jsonl");
        Path trajectoryFile = directory.resolve("trajectories").resolve(id + "-" + repeat + ".jsonl");
        TraceLog log;
        try {
            log = new TraceLog(traceFile);
        } catch (IOException e) {
            result.put("status", "ENV_ERROR");
            result.put("failureKind", "TRACE_SETUP");
            result.put("error", e.getClass().getSimpleName());
            result.put("durationMillis", (System.nanoTime()-start)/1_000_000);
            return result;
        }
        result.put("traceFile", traceFile.toString());
        String failureStage = "TRIAL_SETUP";
        try (log; var binding = Trace.bind(log);
             var archives = com.clicoding.artifact.Artifacts.bind(artifacts
                     ? new com.clicoding.artifact.ArtifactStore(directory.resolve("artifacts").resolve(id + "-" + repeat))
                     : null);
             LlmProvider provider = new TracingProvider(providers.create(task), (messages, definitions) ->
                     (long) TokenEstimator.estimateMessages(messages) + TokenEstimator.estimateTools(definitions));
             var transcript = com.clicoding.session.Transcript.open(trajectoryFile,
                     com.clicoding.session.SessionMeta.create(id + "-" + repeat, provider.modelName(), work), List.of())) {
            result.put("model", provider.modelName());
            result.put("maxOutputTokens", provider.maxOutputTokens());
            Workspace workspace = new Workspace(work);
            // 评测模型只接触工作区文件，不提供 shell、任务派生或评测清单读取能力。
            ToolRegistry tools = new ToolRegistry((tool, action, paths, args) -> {
                for (String path : paths) if (!workspace.contains(workspace.resolve(path))) return PermissionDecision.deny("超出评测工作区");
                return PermissionDecision.allow();
            });
            tools.register(new ReadFileTool(workspace)); tools.register(new ListDirTool(workspace));
            tools.register(new GlobTool(workspace)); tools.register(new GrepTool(workspace));
            tools.register(new EditFileTool(workspace)); tools.register(new WriteFileTool(workspace)); tools.register(new MoveFileTool(workspace));
            if (artifacts) {
                tools.register(new ArtifactTool(false));
                tools.register(new ArtifactTool(true));
            }
            int window = ModelLimits.contextWindow(provider.modelName());
            ContextCompressor compressor = llmCompaction ? new LlmCompressor(provider, window) : new RuleBasedCompressor();
            Conversation conversation = new Conversation("完成用户的代码任务，先读取相关文件再修改。仅允许访问当前工作区。", window, transcript);
            conversation.addUser(task.path("prompt").asText());
            AgentResult agent;
            failureStage = "AGENT_ERROR";
            var deadlineFired = new java.util.concurrent.atomic.AtomicBoolean();
            Thread owner = Thread.currentThread();
            Thread timer = Thread.ofVirtual().start(() -> {
                try {
                    long remaining = deadline - System.nanoTime();
                    if (remaining > 0) Thread.sleep(Duration.ofNanos(remaining));
                    deadlineFired.set(true);
                    owner.interrupt();
                }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            });
            try { agent = new AgentLoop(provider, tools, false, maxRounds, compressor).run(conversation, new AgentListener() {}); }
            finally {
                timer.interrupt();
                boolean interrupted = Thread.interrupted();
                try { timer.join(1000); } catch (InterruptedException e) { interrupted = true; }
                if (interrupted) Thread.currentThread().interrupt();
            }
            boolean cancelled = Thread.interrupted();
            result.put("agentStatus", agent.status().name());
            failureStage = "GRADER_ERROR";
            boolean graded = !cancelled && !deadlineFired.get() && agent.isCompleted()
                    && System.nanoTime() < deadline;
            List<String> checks = graded ? grade(task.path("checks"), workspace, suiteDirectory, deadline) : List.of();
            result.put("checksFailed", checks);
            result.put("checksExecuted", graded);
            if (deadlineFired.get() || System.nanoTime() >= deadline) {
                result.put("failureKind", "TIMEOUT");
            } else if (cancelled || !agent.isCompleted()) {
                result.put("failureKind", cancelled ? "CANCELLED" : "AGENT_" + agent.status().name());
            } else if (!checks.isEmpty()) {
                result.put("failureKind", "ASSERTION_FAILED");
            }
            result.put("status", result.containsKey("failureKind") ? "FAIL" : "PASS");
            failureStage = "RESOURCE_CLOSE";
        } catch (Exception e) {
            boolean interrupted = Thread.interrupted();
            boolean timedOut = System.nanoTime() >= deadline;
            result.put("status", e instanceof IOException && failureStage.equals("TRIAL_SETUP") ? "ENV_ERROR" : "FAIL");
            result.put("failureKind", timedOut ? "TIMEOUT" : interrupted ? "CANCELLED" : failureStage);
            result.put("error", e.getClass().getSimpleName());
        }
        result.putAll(EvaluationMetrics.trial(log));
        if (Files.isRegularFile(trajectoryFile)) result.put("trajectoryFile", trajectoryFile.toString());
        result.put("durationMillis", (System.nanoTime()-start)/1_000_000);
        return result;
    }

    private static void writeLogs(JsonNode logs, Workspace workspace) throws IOException {
        if (logs.isMissingNode()) return;
        if (!logs.isArray() || logs.size() > 8) throw new IOException("logs 最多包含 8 个日志定义");
        for (JsonNode log : logs) {
            Path path = safe(workspace, log.path("path").asText());
            int lines = log.path("lines").asInt();
            int evidenceLine = log.path("evidenceLine").asInt();
            String evidence = log.path("evidence").asText();
            if (lines < 1 || lines > 2_000 || evidenceLine < 1 || evidenceLine > lines
                    || evidence.isBlank() || evidence.length() > 500 || evidence.contains("\n") || evidence.contains("\r")) {
                throw new IOException("日志定义的行数或证据无效");
            }
            Files.createDirectories(path.getParent());
            try (var writer = Files.newBufferedWriter(path, java.nio.charset.StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)) {
                for (int line = 1; line <= lines; line++) {
                    writer.write(line == evidenceLine ? evidence
                            : "INFO worker=build phase=compile detail=incremental-input-processed sequence=" + line);
                    writer.write('\n');
                }
            }
        }
    }

    private static long secondsNanos(int seconds) { return java.util.concurrent.TimeUnit.SECONDS.toNanos(seconds); }

    private List<String> grade(JsonNode checks, Workspace workspace, Path suiteDirectory, long deadline) throws Exception {
        List<String> failures = new ArrayList<>();
        for (JsonNode check : checks) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) { failures.add("任务总期限已耗尽"); break; }
            String type = check.path("type").asText();
            if (type.equals("command")) {
                List<String> command = new ArrayList<>(); check.path("args").forEach(n -> command.add(n.asText()
                        .replace("{workspace}", workspace.root().toString()).replace("{suite}", suiteDirectory.toString())));
                ProcessBuilder builder = new ProcessBuilder(command).directory(workspace.root().toFile());
                ShellSupport.sanitizeEnvironment(builder.environment());
                var run = ProcessIO.run(builder, null, Duration.ofNanos(Math.min(remaining, secondsNanos(20))), 4096);
                if (run.timedOut() || run.exitCode() != 0) failures.add("独立命令验收失败");
            } else {
                Path file = safe(workspace, check.path("path").asText());
                if (type.equals("file_absent")) { if (Files.exists(file)) failures.add("文件仍然存在：" + check.path("path").asText()); continue; }
                if (!Files.isRegularFile(file) || Files.size(file) > 1_048_576) { failures.add("文件不存在或超限：" + check.path("path").asText()); continue; }
                String actual = Files.readString(file);
                String expected = check.path("value").asText();
                boolean pass = switch (type) {
                    case "file_equals" -> actual.equals(expected);
                    case "file_contains" -> actual.contains(expected);
                    default -> throw new IllegalArgumentException("未知验收类型：" + type);
                };
                if (!pass) failures.add("文件断言失败：" + check.path("path").asText());
            }
        }
        return failures;
    }
    private static Path safe(Workspace workspace, String relative) throws IOException {
        if (relative.isBlank() || Path.of(relative).isAbsolute()) throw new IOException("要求工作区相对路径");
        Path path = workspace.resolve(relative);
        if (!workspace.contains(path)) throw new IOException("路径越界");
        return path;
    }
    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
