package com.clicoding.memory;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static java.nio.file.StandardOpenOption.*;

/** 有界项目记忆快照：锁覆盖读改写，原子替换，删除不保留条目历史或备份。 */
public final class MemoryStore {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper().disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private final Path directory;
    private final String workspace;
    private Snapshot memory;
    public MemoryStore(Path directory, Path workspace) throws IOException {
        this.directory = directory;
        this.workspace = workspace.toRealPath().toString();
        this.memory = new Snapshot(1, this.workspace, 0, List.of());
    }
    public Path file() { return directory == null ? null : directory.resolve("memory.json"); }
    public synchronized List<MemoryEntry> list() throws IOException { return read().entries(); }
    public synchronized MemoryEntry get(String key) throws IOException {
        String normalized = key(key);
        return read().entries().stream().filter(e -> e.key().equals(normalized)).findFirst()
                .orElseThrow(() -> new IOException("记忆不存在：" + normalized));
    }
    public synchronized MemoryEntry save(String key, String kind, String content, List<String> tags, boolean pinned,
                                          int expectedRevision, String source, String session) throws IOException {
        String normalized = key(key);
        return mutate(state -> {
            var previous = state.entries().stream().filter(e -> e.key().equals(normalized)).findFirst().orElse(null);
            if (expectedRevision == 0 && previous != null) {
                if (previous.kind().equals(kind) && previous.content().equals(content) && previous.tags().equals(tags) && previous.pinned() == pinned)
                    return new Change<>(state, previous);
                throw new IOException("记忆已存在，请读取 revision 后 update：" + normalized);
            }
            if (expectedRevision < 0 || expectedRevision != (previous == null ? 0 : previous.revision()))
                throw new IOException("记忆修订冲突，请重新读取：" + normalized);
            if (previous == null && state.entries().size() >= 500) throw new IOException("记忆最多 500 条，请先遗忘过时条目");
            String now = Instant.now().toString();
            var entry = new MemoryEntry(previous == null ? UUID.randomUUID().toString() : previous.id(), normalized, kind,
                    content, tags, pinned, previous == null ? 1 : previous.revision() + 1,
                    previous == null ? now : previous.createdAt(), now, source, session);
            validate(entry);
            List<MemoryEntry> entries = new ArrayList<>(state.entries());
            entries.removeIf(e -> e.key().equals(normalized)); entries.add(entry);
            return new Change<>(new Snapshot(1, workspace, state.version() + 1, List.copyOf(entries)), entry);
        });
    }
    public synchronized void forget(String key, int expectedRevision) throws IOException {
        String normalized = key(key);
        mutate(state -> {
            var entry = state.entries().stream().filter(e -> e.key().equals(normalized)).findFirst()
                    .orElseThrow(() -> new IOException("记忆不存在：" + normalized));
            if (expectedRevision != entry.revision()) throw new IOException("记忆修订冲突，请重新读取");
            return new Change<>(new Snapshot(1, workspace, state.version() + 1,
                    state.entries().stream().filter(e -> !e.key().equals(normalized)).toList()), null);
        });
    }
    private <T> T mutate(Mutation<T> mutation) throws IOException {
        if (directory == null) { Change<T> next = mutation.apply(memory); memory = next.snapshot(); return next.result(); }
        Files.createDirectories(directory);
        try (FileChannel lock = FileChannel.open(directory.resolve("memory.lock"), CREATE, WRITE, LinkOption.NOFOLLOW_LINKS)) {
            java.nio.channels.FileLock lease;
            try { lease = lock.tryLock(); } catch (java.nio.channels.OverlappingFileLockException e) { throw new IOException("记忆正在更新，请重试", e); }
            if (lease == null) throw new IOException("记忆正在另一进程更新，请重试");
            try (lease) {
                Snapshot current = read();
                Change<T> next = mutation.apply(current);
                if (!next.snapshot().equals(current)) write(next.snapshot());
                return next.result();
            }
        }
    }
    private Snapshot read() throws IOException {
        if (directory == null) return memory;
        if (!Files.exists(file(), LinkOption.NOFOLLOW_LINKS)) return new Snapshot(1, workspace, 0, List.of());
        try (FileChannel channel = FileChannel.open(file(), READ, LinkOption.NOFOLLOW_LINKS)) {
            if (channel.size() > MAX_BYTES) throw new IOException("记忆文件超过 4 MiB");
            ByteBuffer bytes = ByteBuffer.allocate((int) channel.size());
            while (bytes.hasRemaining() && channel.read(bytes) >= 0) { /* 有界读取完整快照。 */ }
            Snapshot snapshot = JSON.readValue(bytes.array(), Snapshot.class);
            if (snapshot == null || snapshot.schemaVersion() != 1 || !workspace.equals(snapshot.workspace()) || snapshot.version() < 0
                    || snapshot.entries() == null || snapshot.entries().size() > 500) throw new IOException("记忆格式或项目归属不匹配");
            Set<String> keys = new HashSet<>(), ids = new HashSet<>();
            for (var entry : snapshot.entries()) {
                validate(entry);
                if (!keys.add(entry.key()) || !ids.add(entry.id())) throw new IOException("记忆包含重复标识");
            }
            return snapshot;
        } catch (IllegalArgumentException | NullPointerException e) { throw new IOException("记忆文件损坏，未覆盖原文件", e); }
    }
    private void write(Snapshot snapshot) throws IOException {
        byte[] bytes = JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(snapshot);
        if (bytes.length > MAX_BYTES) throw new IOException("记忆总量超过 4 MiB，未保存");
        Path temporary = Files.createTempFile(directory, ".memory-", ".tmp");
        try {
            try { Files.setPosixFilePermissions(temporary, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")); }
            catch (UnsupportedOperationException ignored) { /* Windows 使用当前用户目录访问控制。 */ }
            try (FileChannel channel = FileChannel.open(temporary, WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(temporary, file(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }
    public static String key(String key) {
        if (key == null || !key.matches("[\\p{L}\\p{N}][\\p{L}\\p{N}_./-]{0,63}")) throw new IllegalArgumentException("记忆 key 必须为 1~64 字符的字母、数字及 _./-");
        return key.toLowerCase(Locale.ROOT);
    }
    private static void validate(MemoryEntry entry) {
        if (entry == null || !entry.key().equals(key(entry.key())) || entry.id() == null || !entry.id().matches("[a-f0-9-]{36}")
                || entry.kind() == null || !Set.of("preference", "fact", "decision", "pitfall").contains(entry.kind())
                || entry.content() == null || entry.content().isBlank() || entry.content().length() > 2000
                || entry.content().codePoints().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\t')
                || entry.tags().size() > 8 || entry.tags().stream().anyMatch(t -> t == null || t.isBlank() || t.length() > 32 || t.codePoints().anyMatch(Character::isISOControl))
                || entry.revision() < 1 || entry.source() == null || !Set.of("user", "agent").contains(entry.source())
                || entry.sessionId() == null || entry.sessionId().length() > 128) throw new IllegalArgumentException("记忆字段无效或超限");
        try { Instant.parse(entry.createdAt()); Instant.parse(entry.updatedAt()); }
        catch (java.time.DateTimeException | NullPointerException e) { throw new IllegalArgumentException("记忆时间戳无效", e); }
    }
    /** 磁盘格式有独立版本，后续变更不得静默解释旧格式。 */
    public record Snapshot(int schemaVersion, String workspace, long version, List<MemoryEntry> entries) {
        public Snapshot { entries = entries == null ? null : List.copyOf(entries); }
    }
    private record Change<T>(Snapshot snapshot, T result) {}
    @FunctionalInterface private interface Mutation<T> { Change<T> apply(Snapshot state) throws IOException; }
}
