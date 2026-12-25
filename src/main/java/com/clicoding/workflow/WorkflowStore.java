package com.clicoding.workflow;

import com.clicoding.tool.Workspace;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import static java.nio.file.StandardOpenOption.*;

/** 按工作区保存有界 JSONL 状态事件；先落盘后发布状态，恢复时保留已完成步骤。 */
public final class WorkflowStore {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private final Path directory;
    private final Workspace workspace;
    private final Map<String, WorkflowRun> memory = new LinkedHashMap<>();

    public WorkflowStore(Path directory, Workspace workspace) {
        this.directory = directory;
        this.workspace = workspace;
    }
    public Path directory() { return directory; }
    public Path file(String id) { validId(id); return directory == null ? null : directory.resolve(id + ".jsonl"); }

    /** 同一工作流不能同时被两个 CLI 执行；锁覆盖执行与所有状态写入。 */
    public Lease lease(String id) throws IOException {
        validId(id);
        if (directory == null) return new Lease(null, null);
        Files.createDirectories(directory);
        FileChannel channel = FileChannel.open(directory.resolve(id + ".lock"), CREATE, WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) throw new IOException("工作流正在另一进程中运行");
            return new Lease(channel, lock);
        } catch (IOException | RuntimeException e) {
            channel.close(); throw new IOException("无法锁定工作流：" + e.getMessage(), e);
        }
    }

    /** 资源边界显式交给执行器，避免只在写一行时加锁造成重复副作用。 */
    public record Lease(FileChannel channel, FileLock lock) implements AutoCloseable {
        @Override public void close() throws IOException {
            try { if (lock != null) lock.release(); } finally { if (channel != null) channel.close(); }
        }
    }

    public synchronized void append(String event, WorkflowRun run) throws IOException {
        validate(run);
        WorkflowRun previous = directory == null ? memory.get(run.id()) : readIfExists(run.id());
        int expected = previous == null ? 1 : previous.version() + 1;
        if (run.version() != expected) throw new IOException("工作流版本已变化，请重新 resume");
        if (previous != null && !previous.plan().equals(run.plan())) throw new IOException("运行中的计划不能被替换；请创建新计划");
        if (directory != null) {
            Files.createDirectories(directory);
            byte[] line = (PlanValidator.JSON.writeValueAsString(new Event(event, run)) + "\n").getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(file(run.id()), CREATE, READ, WRITE, LinkOption.NOFOLLOW_LINKS)) {
                byte[] old = bytes(channel);
                int complete = completeLength(old);
                if ((long) complete + line.length > MAX_BYTES) throw new IOException("工作流记录已达到 4 MiB 限额，请创建新计划");
                // 崩溃留下的半行不能和新事件拼接；完整行始终经过 read 的版本检查。
                channel.truncate(complete); channel.position(complete);
                ByteBuffer buffer = ByteBuffer.wrap(line);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
        }
        memory.put(run.id(), run);
        if (memory.size() > 100) memory.remove(memory.keySet().iterator().next());
    }

    public synchronized WorkflowRun read(String id) throws IOException {
        validId(id);
        if (directory == null) {
            WorkflowRun run = memory.get(id);
            if (run == null) throw new IOException("未找到工作流：" + id);
            return run;
        }
        try (FileChannel channel = FileChannel.open(file(id), READ, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = bytes(channel);
            String content = new String(data, 0, completeLength(data), StandardCharsets.UTF_8);
            WorkflowRun last = null;
            for (String line : content.split("\n")) {
                if (line.isBlank()) continue;
                Event event = PlanValidator.JSON.readValue(line, Event.class);
                WorkflowRun run = event.run();
                validate(run);
                if (!run.id().equals(id) || run.version() != (last == null ? 1 : last.version() + 1)
                        || (last != null && !last.plan().equals(run.plan())))
                    throw new IOException("工作流记录顺序或计划被修改");
                last = run;
            }
            if (last == null) throw new IOException("工作流没有完整记录");
            return last;
        } catch (IllegalArgumentException | NullPointerException e) { throw new IOException("工作流记录损坏", e); }
    }

    public synchronized List<WorkflowRun> list() throws IOException {
        if (directory == null) return List.copyOf(memory.values());
        if (!Files.exists(directory)) return List.of();
        List<WorkflowRun> result = new ArrayList<>();
        try (Stream<Path> files = Files.list(directory)) {
            for (Path file : files.filter(p -> p.getFileName().toString().matches("[a-f0-9-]{36}\\.jsonl")).sorted().limit(100).toList())
                result.add(read(file.getFileName().toString().replace(".jsonl", "")));
        }
        result.sort(Comparator.comparing(WorkflowRun::updatedAt).reversed());
        return List.copyOf(result);
    }

    private WorkflowRun readIfExists(String id) throws IOException {
        return Files.exists(file(id), LinkOption.NOFOLLOW_LINKS) ? read(id) : null;
    }
    private void validate(WorkflowRun run) throws IOException {
        try {
            validId(run.id()); PlanValidator.validate(run.plan(), workspace);
            if (!workspace.root().toString().equals(run.workspace()) || run.status() == null || run.version() < 1
                    || run.sessionId() == null || run.updatedAt() == null || run.steps().size() != run.plan().steps().size())
                throw new IllegalArgumentException("工作区或状态不匹配");
            for (int i = 0; i < run.steps().size(); i++) {
                var step = run.steps().get(i);
                if (!step.id().equals(run.plan().steps().get(i).id()) || step.status() == null || step.attempts() < 0
                        || step.summary() == null || step.summary().length() > 4000 || step.evidence().size() > 4
                        || step.evidence().stream().anyMatch(s -> s.length() > 6000))
                    throw new IllegalArgumentException("步骤状态无效");
                if (step.status() == WorkflowRun.StepStatus.PASSED && run.plan().steps().get(i).dependsOn().stream()
                        .anyMatch(d -> run.step(d).status() != WorkflowRun.StepStatus.PASSED))
                    throw new IllegalArgumentException("已完成步骤的依赖尚未完成");
            }
            long running = run.steps().stream().filter(s -> s.status() == WorkflowRun.StepStatus.RUNNING).count();
            boolean blocked = run.steps().stream().anyMatch(s -> s.status() == WorkflowRun.StepStatus.BLOCKED);
            boolean completed = run.steps().stream().allMatch(s -> s.status() == WorkflowRun.StepStatus.PASSED);
            boolean consistent = switch (run.status()) {
                case READY -> running == 0 && !blocked && !completed;
                case RUNNING -> running == 1 && !blocked;
                case BLOCKED -> running == 0 && blocked;
                case COMPLETED -> running == 0 && completed;
            };
            if (!consistent) throw new IllegalArgumentException("总体状态与步骤状态不一致");
        } catch (IllegalArgumentException | NullPointerException e) { throw new IOException("工作流无效：" + e.getMessage(), e); }
    }
    private static byte[] bytes(FileChannel channel) throws IOException {
        if (channel.size() > MAX_BYTES) throw new IOException("工作流记录超过 4 MiB");
        ByteBuffer buffer = ByteBuffer.allocate((int) channel.size());
        channel.position(0);
        while (buffer.hasRemaining() && channel.read(buffer) >= 0) { /* 读取有界文件。 */ }
        return buffer.array();
    }
    private static int completeLength(byte[] data) {
        for (int i = data.length - 1; i >= 0; i--) if (data[i] == '\n') return i + 1;
        return 0;
    }
    private static void validId(String id) {
        if (id == null || !id.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))
            throw new IllegalArgumentException("工作流 ID 格式错误");
    }
    /** 每行保留事件名和完整快照，便于直接查看和确定性恢复。 */
    public record Event(String event, WorkflowRun run) {}
}
