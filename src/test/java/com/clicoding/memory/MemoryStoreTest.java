package com.clicoding.memory;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/** 真实临时文件验证跨实例复用、原子更新、遗忘、项目隔离和损坏保护。 */
class MemoryStoreTest {
    @TempDir Path root;
    private MemoryStore store;
    @BeforeEach void setup() throws Exception { store = new MemoryStore(root.resolve("data"), root); }
    @Test void survivesNewInstancesAndPreservesProvenance() throws Exception {
        var entry = save("build.test", "使用 mvn test 验证项目");
        var loaded = new MemoryStore(root.resolve("data"), root).get("BUILD.TEST");
        assertEquals(entry, loaded); assertEquals("session-a", loaded.sessionId()); assertEquals("user", loaded.source());
    }
    @Test void preventsSilentOverwriteAndRejectsStaleRevisions() throws Exception {
        var first = save("build.test", "old");
        assertEquals(first, save("build.test", "old"));
        assertThrows(IOException.class, () -> save("build.test", "different"));
        var second = store.save("build.test", "decision", "new", List.of("build"), true, first.revision(), "agent", "session-b");
        assertEquals(first.id(), second.id()); assertEquals(first.createdAt(), second.createdAt()); assertEquals(2, second.revision());
        assertThrows(IOException.class, () -> store.save("build.test", "fact", "stale", List.of(), false, 1, "user", "c"));
        assertEquals("new", store.get("build.test").content());
    }
    @Test void forgetRemovesContentFromActiveSnapshotAndDoesNotCreateBackup() throws Exception {
        var entry = save("obsolete", "unique-removed-fact");
        store.forget("obsolete", entry.revision());
        assertTrue(new MemoryStore(root.resolve("data"), root).list().isEmpty());
        assertFalse(Files.readString(store.file()).contains("unique-removed-fact"));
        try (var files = Files.list(root.resolve("data"))) {
            assertEquals(Set.of("memory.json", "memory.lock"), files.map(p -> p.getFileName().toString()).collect(java.util.stream.Collectors.toSet()));
        }
        assertThrows(IOException.class, () -> store.get("obsolete"));
    }
    @Test void rejectsDifferentWorkspaceIdentity() throws Exception {
        save("fact", "project-a");
        Path other = Files.createDirectory(root.resolve("other"));
        assertThrows(IOException.class, () -> new MemoryStore(root.resolve("data"), other).list());
    }
    @Test void corruptSnapshotIsNeverOverwrittenBySaveOrForget() throws Exception {
        save("fact", "original");
        String corrupt = "{not-valid-json"; Files.writeString(store.file(), corrupt);
        assertThrows(IOException.class, () -> store.list());
        assertThrows(IOException.class, () -> save("new", "new-data"));
        assertThrows(IOException.class, () -> store.forget("fact", 1));
        assertEquals(corrupt, Files.readString(store.file()));
    }
    @Test void rejectsBadTimestampDuplicatesAndOversizedFiles() throws Exception {
        var entry = save("fact", "original");
        String valid = Files.readString(store.file());
        Files.writeString(store.file(), valid.replace(entry.createdAt(), "bad-time"));
        assertThrows(IOException.class, () -> store.list());
        Files.writeString(store.file(), valid.substring(0, valid.lastIndexOf('}')) + ",\"schemaVersion\":1}");
        assertThrows(IOException.class, () -> store.list());
        Files.writeString(store.file(), "x".repeat(4 * 1024 * 1024 + 1));
        assertThrows(IOException.class, () -> store.list());
    }
    @Test void boundsEntriesContentAndControlCharacters() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> save("bad", "x".repeat(2001)));
        assertThrows(IllegalArgumentException.class, () -> save("bad", "escape\u001B[2J"));
        assertThrows(IllegalArgumentException.class, () -> save("../bad", "text"));
        MemoryStore bounded = new MemoryStore(null, root);
        for (int i = 0; i < 500; i++) bounded.save("key" + i, "fact", "v", List.of(), false, 0, "user", "s");
        assertThrows(IOException.class, () -> bounded.save("extra", "fact", "v", List.of(), false, 0, "user", "s"));
        assertEquals(500, bounded.list().size());
    }
    @Test void lockConflictsFailQuicklyAndLeaveOldData() throws Exception {
        save("fact", "old");
        try (FileChannel channel = FileChannel.open(root.resolve("data/memory.lock"), StandardOpenOption.WRITE);
             var lock = channel.lock()) {
            assertThrows(IOException.class, () -> save("other", "new"));
        }
        assertEquals(1, store.list().size());
    }
    @Test void concurrentWritersCannotBothUpdateSameRevision() throws Exception {
        save("fact", "old");
        MemoryStore other = new MemoryStore(root.resolve("data"), root);
        AtomicInteger successful = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (MemoryStore candidate : List.of(store, other)) threads.add(Thread.ofVirtual().start(() -> {
            try { start.await(); candidate.save("fact", "fact", "updated", List.of(), false, 1, "user", "s"); successful.incrementAndGet(); }
            catch (IOException expected) { /* 锁冲突或修订冲突都应阻止重复更新。 */ }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }));
        start.countDown(); for (Thread thread : threads) thread.join();
        assertEquals(1, successful.get()); assertEquals(2, store.get("fact").revision());
    }
    private MemoryEntry save(String key, String content) throws IOException {
        return store.save(key, "fact", content, List.of(), false, 0, "user", "session-a");
    }
}
