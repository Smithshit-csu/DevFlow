package com.clicoding.os;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.*;
import java.time.Duration;
import java.util.*;

/** 命令在独立副本中运行，成功才合并；持久化快照用于中断恢复及显式回滚。 */
public final class RecoverableCommands implements CommandExecutor {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long MAX_BYTES = 512L * 1024 * 1024;
    private static final long STORE_LIMIT = 2L * 1024 * 1024 * 1024;
    private static final int MAX_ENTRIES = 50_000;
    private final Path workspace;
    private final Path store;
    private final DockerSandbox docker;

    public RecoverableCommands(Path workspace, Path store, DockerSandbox docker) throws IOException {
        this.workspace = workspace.toRealPath();
        this.store = store.toAbsolutePath().normalize();
        this.docker = docker;
        if (this.store.startsWith(this.workspace)) throw new IOException("快照目录必须位于工作区之外");
        Files.createDirectories(this.store);
        if (this.store.getFileSystem().supportedFileAttributeViews().contains("posix"))
            Files.setPosixFilePermissions(this.store, PosixFilePermissions.fromString("rwx------"));
    }

    public static Path defaultStore(Path workspace) throws IOException {
        try {
            String key = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(workspace.toRealPath().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            return Path.of(System.getProperty("user.home"), ".clicoding", "snapshots", key);
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    @Override public String environment() { return docker.environment() + " 命令在副本中执行，成功后合并文件变更。"; }

    /** 清理与恢复持有同一把跨进程锁，避免误停正在执行的同项目命令。 */
    public void recover() throws IOException, InterruptedException {
        try (var channel = lockChannel(); var lock = acquire(channel)) {
            var entries = journals();
            var roots = new ArrayList<Path>();
            roots.add(workspace);
            for (Path entry : entries) roots.add(entry.resolve("candidate"));
            docker.cleanupWorkspaces(roots);
            for (Path entry : entries) {
                String state = state(entry);
                if (state.equals("APPLYING") || state.equals("ROLLING_BACK")) {
                    restore(entry);
                    mark(entry, "ROLLED_BACK");
                    System.err.println("[恢复] 已回滚中断的文件应用：" + entry.getFileName());
                } else if (state.equals("RUNNING") || state.equals("PREPARING")) {
                    mark(entry, "FAILED");
                    System.err.println("[恢复] 已结束中断命令，原工作区保留：" + entry.getFileName());
                }
            }
        }
    }

    @Override public ProcessIO.Result run(Path root, String command, Duration timeout, int cap, boolean merge, Writer tee)
            throws IOException, InterruptedException {
        if (!root.toRealPath().equals(workspace)) throw new IOException("快照执行器的工作区不匹配");
        try (var channel = lockChannel(); var lock = acquire(channel)) {
            ensureRecovered();
            if (size(store) > STORE_LIMIT) throw new IOException("快照总额度达到 2 GiB，请先归档历史快照：" + store);
            Path entry = Files.createDirectory(store.resolve(UUID.randomUUID().toString()));
            mark(entry, "PREPARING");
            try {
                copyTree(workspace, entry.resolve("before"));
                copyTree(entry.resolve("before"), entry.resolve("candidate"));
                mark(entry, "RUNNING");
                ProcessIO.Result result = docker.run(entry.resolve("candidate"), command, timeout, cap, merge, tee);
                if (result.timedOut() || result.exitCode() != 0) {
                    mark(entry, "FAILED");
                    return note(result, "命令失败，工作区变更已丢弃；快照 " + entry.getFileName());
                }
                // 用户编辑器与其他文件工具可同时写入，合并前对整个基线进行核验。
                if (!tree(workspace).equals(tree(entry.resolve("before"))))
                    throw new IOException("执行期间工作区已被修改，未应用命令变更；副本保留在 " + entry);
                validateTypes(entry);
                mark(entry, "APPLYING");
                apply(entry.resolve("candidate"), entry.resolve("before"));
                mark(entry, "COMMITTED");
                return note(result, "文件变更已应用；可用 --rollback=" + entry.getFileName() + " 回滚");
            } catch (IOException | InterruptedException e) {
                String current = state(entry);
                if (current.equals("APPLYING")) {
                    try {
                        docker.cleanupWorkspace(entry.resolve("candidate"));
                        restore(entry);
                        mark(entry, "ROLLED_BACK");
                    } catch (Exception recovery) { e.addSuppressed(recovery); }
                } else if (!current.equals("COMMITTED")) mark(entry, "FAILED");
                throw e;
            }
        }
    }

    /** 回滚前校验当前文件，用户后续编辑与其他任务变更会使操作停止。 */
    public void rollback(String id) throws IOException, InterruptedException {
        if (!id.matches("[a-f0-9-]{36}")) throw new IOException("快照 ID 无效");
        try (var channel = lockChannel(); var lock = acquire(channel)) {
            ensureRecovered();
            Path entry = store.resolve(id);
            if (!state(entry).equals("COMMITTED")) throw new IOException("只能回滚已提交快照");
            validateRestore(entry);
            mark(entry, "ROLLING_BACK");
            restore(entry);
            mark(entry, "ROLLED_BACK");
        }
    }

    private void ensureRecovered() throws IOException {
        for (Path entry : journals()) {
            if (Set.of("PREPARING", "RUNNING", "APPLYING", "ROLLING_BACK").contains(state(entry)))
                throw new IOException("存在中断快照，请重启以恢复：" + entry.getFileName());
        }
    }

    private void validateTypes(Path entry) throws IOException {
        var before = tree(entry.resolve("before"));
        var after = tree(entry.resolve("candidate"));
        for (String name : before.keySet())
            if (after.containsKey(name) && before.get(name).directory != after.get(name).directory)
                throw new IOException("首版回滚暂不支持文件与目录互换：" + name + "；变更副本保留在 " + entry);
    }

    private void validateRestore(Path entry) throws IOException {
        var before = tree(entry.resolve("before"));
        var after = tree(entry.resolve("candidate"));
        var actual = tree(workspace);
        for (String name : changed(before, after)) {
            var value = actual.get(name);
            if (!Objects.equals(value, before.get(name)) && !Objects.equals(value, after.get(name)))
                throw new IOException("回滚冲突，文件已有其他修改：" + name + "；快照保留在 " + entry);
        }
    }

    private void restore(Path entry) throws IOException {
        validateRestore(entry);
        apply(entry.resolve("before"), entry.resolve("candidate"));
    }

    /** 删除和写入只处理两个版本之间变化的路径，重复执行可收敛到相同状态。 */
    private void apply(Path desiredRoot, Path oldRoot) throws IOException {
        var desired = tree(desiredRoot);
        var old = tree(oldRoot);
        var paths = changed(desired, old);
        for (String name : paths.stream().sorted(Comparator.reverseOrder()).toList())
            if (!desired.containsKey(name)) Files.deleteIfExists(workspace.resolve(name));
        for (String name : paths.stream().sorted().toList()) {
            var value = desired.get(name);
            if (value == null) continue;
            Path target = workspace.resolve(name);
            if (value.directory) Files.createDirectories(target);
            else {
                Files.createDirectories(target.getParent());
                Path temp = Files.createTempFile(target.getParent(), ".clicoding-restore-", ".tmp");
                try {
                    Files.copy(desiredRoot.resolve(name), temp, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                    force(temp);
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } finally { Files.deleteIfExists(temp); }
            }
        }
        for (String name : paths.stream().sorted(Comparator.reverseOrder()).toList())
            if (desired.containsKey(name) && desired.get(name).directory
                    && workspace.getFileSystem().supportedFileAttributeViews().contains("posix"))
                Files.setPosixFilePermissions(workspace.resolve(name), Files.getPosixFilePermissions(desiredRoot.resolve(name)));
    }

    private static Set<String> changed(Map<String, Fingerprint> a, Map<String, Fingerprint> b) {
        var result = new HashSet<>(a.keySet());
        result.addAll(b.keySet());
        result.removeIf(name -> Objects.equals(a.get(name), b.get(name)));
        return result;
    }

    /** 不跟随链接，遇到链接或特殊文件时在命令开始前停止，保证快照覆盖范围明确。 */
    private static Map<String, Fingerprint> tree(Path root) throws IOException {
        Map<String, Fingerprint> entries = new TreeMap<>();
        long bytes = 0;
        try (var paths = Files.walk(root)) {
            var iterator = paths.iterator();
            while (iterator.hasNext()) {
                Path path = iterator.next();
                if (path.equals(root)) continue;
                var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attrs.isDirectory() && !attrs.isRegularFile()) throw new IOException("快照暂不支持链接或特殊文件：" + path);
                bytes += attrs.size();
                if (bytes > MAX_BYTES || entries.size() >= MAX_ENTRIES) throw new IOException("单次快照超过 512 MiB 或 50000 个条目");
                String hash = attrs.isDirectory() ? "" : hash(path);
                String mode = root.getFileSystem().supportedFileAttributeViews().contains("posix")
                        ? Files.getPosixFilePermissions(path).toString() : "";
                entries.put(root.relativize(path).toString(), new Fingerprint(attrs.isDirectory(), hash, mode));
            }
        }
        return entries;
    }

    private static String hash(Path path) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(path)) {
                byte[] buffer = new byte[65536];
                for (int n; (n = input.read(buffer)) >= 0;) digest.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static void copyTree(Path from, Path to) throws IOException {
        var inventory = tree(from);
        Files.createDirectories(to);
        for (var item : inventory.entrySet()) {
            Path target = to.resolve(item.getKey());
            if (item.getValue().directory) Files.createDirectories(target);
            else {
                Files.createDirectories(target.getParent());
                Files.copy(from.resolve(item.getKey()), target, StandardCopyOption.COPY_ATTRIBUTES);
                force(target);
            }
        }
        if (from.getFileSystem().supportedFileAttributeViews().contains("posix"))
            for (String name : inventory.keySet().stream().sorted(Comparator.reverseOrder()).toList())
                if (inventory.get(name).directory)
                    Files.setPosixFilePermissions(to.resolve(name), Files.getPosixFilePermissions(from.resolve(name)));
        if (!tree(to).equals(inventory) || !tree(from).equals(inventory)) throw new IOException("快照期间文件发生变化");
    }

    private List<Path> journals() throws IOException {
        try (var entries = Files.list(store)) {
            return entries.filter(p -> p.getFileName().toString().matches("[a-f0-9-]{36}")).sorted().toList();
        }
    }
    private String state(Path entry) throws IOException {
        Path file = entry.resolve("state.json");
        return Files.exists(file) ? JSON.readTree(file.toFile()).path("state").asText() : "PREPARING";
    }
    private void mark(Path entry, String state) throws IOException {
        Path temp = entry.resolve("state.tmp");
        JSON.writeValue(temp.toFile(), Map.of("workspace", workspace.toString(), "state", state));
        force(temp);
        Files.move(temp, entry.resolve("state.json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
    private FileChannel lockChannel() throws IOException {
        return FileChannel.open(store.resolve("workspace.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    }
    private static FileLock acquire(FileChannel channel) throws IOException {
        // Windows 的进程退出通知可能早于内核释放文件锁，短暂重试覆盖立即重启。
        for (int attempt = 0; attempt < 40; attempt++) {
            try {
                FileLock lock = channel.tryLock();
                if (lock != null) return lock;
            } catch (OverlappingFileLockException ignored) { }
            try { Thread.sleep(50); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("等待项目文件锁时取消");
            }
        }
        throw new IOException("当前项目已有命令或恢复操作正在运行");
    }
    private static long size(Path root) throws IOException {
        long total = 0;
        try (var paths = Files.walk(root)) {
            var iterator = paths.iterator();
            while (iterator.hasNext()) {
                Path path = iterator.next();
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) total += Files.size(path);
                if (total > STORE_LIMIT) return total;
            }
        }
        return total;
    }
    private static void force(Path file) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) { channel.force(true); }
    }
    private static ProcessIO.Result note(ProcessIO.Result result, String text) {
        return new ProcessIO.Result(result.exitCode(), result.stdout() + "\n[快照] " + text + "\n",
                result.stderr(), result.timedOut(), result.truncated());
    }
    /** 文件摘要用于发现并发编辑，并保留 POSIX 执行权限。 */
    private record Fingerprint(boolean directory, String hash, String mode) { }
}
