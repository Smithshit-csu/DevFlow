package com.clicoding.os;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 覆盖失败隔离、提交回滚、并发冲突以及进程丢失后的持久化恢复。 */
class RecoverableCommandsTest {
    @TempDir Path temp;
    Path work;
    Path store;

    private RecoverableCommands executor(int code, boolean timeout, boolean concurrent) throws Exception {
        work = Files.createDirectory(temp.resolve("workspace"));
        store = temp.resolve("snapshots");
        Files.writeString(work.resolve("existing"), "before");
        return new RecoverableCommands(work, store, new DockerSandbox("local:image",
                (root, config, args, input, deadline, cap, merge, tee) -> {
                    if (args.get(0).equals("image")) return ok("sha256:" + "a".repeat(64) + " linux {}");
                    if (args.get(1).equals("start")) {
                        Files.delete(root.resolve("existing"));
                        Files.writeString(root.resolve("new"), "after");
                        if (concurrent) Files.writeString(work.resolve("existing"), "user edit");
                        return new ProcessIO.Result(code, "output", "", timeout, false);
                    }
                    return ok("");
                }));
    }
    private ProcessIO.Result run(RecoverableCommands executor) throws Exception {
        return executor.run(work, "modify", Duration.ofSeconds(10), 1000, true, null);
    }
    private Path journal() throws Exception {
        try (var paths = Files.list(store)) { return paths.filter(Files::isDirectory).findFirst().orElseThrow(); }
    }

    @Test void failureAndTimeoutNeverModifyOriginal() throws Exception {
        var executor = executor(7, false, false);
        assertEquals(7, run(executor).exitCode());
        assertEquals("before", Files.readString(work.resolve("existing")));
        assertFalse(Files.exists(work.resolve("new")));
    }
    @Test void timeoutDiscardsChanges() throws Exception {
        var executor = executor(-1, true, false);
        assertTrue(run(executor).timedOut());
        assertEquals("before", Files.readString(work.resolve("existing")));
    }
    @Test void successCanBeRolledBackIncludingCreatedAndDeletedFiles() throws Exception {
        var executor = executor(0, false, false);
        assertEquals(0, run(executor).exitCode());
        assertFalse(Files.exists(work.resolve("existing")));
        assertEquals("after", Files.readString(work.resolve("new")));
        executor.rollback(journal().getFileName().toString());
        assertEquals("before", Files.readString(work.resolve("existing")));
        assertFalse(Files.exists(work.resolve("new")));
    }
    @Test void concurrentEditsBlockPublication() throws Exception {
        var executor = executor(0, false, true);
        assertThrows(IOException.class, () -> run(executor));
        assertEquals("user edit", Files.readString(work.resolve("existing")));
        assertFalse(Files.exists(work.resolve("new")));
    }
    @Test void laterEditsBlockRollback() throws Exception {
        var executor = executor(0, false, false);
        run(executor);
        Files.writeString(work.resolve("new"), "later edit");
        assertThrows(IOException.class, () -> executor.rollback(journal().getFileName().toString()));
        assertEquals("later edit", Files.readString(work.resolve("new")));
    }
    @Test void interruptedPublicationIsRecoveredAndRecoveryIsIdempotent() throws Exception {
        var executor = executor(0, false, false);
        run(executor);
        Path entry = journal();
        Files.writeString(entry.resolve("state.json"), "{\"state\":\"APPLYING\"}");
        executor.recover();
        executor.recover();
        assertEquals("before", Files.readString(work.resolve("existing")));
        assertFalse(Files.exists(work.resolve("new")));
    }
    @Test void interruptedExecutionKeepsOriginalAndStopsContainer() throws Exception {
        var executor = executor(7, false, false);
        run(executor);
        Path entry = journal();
        Files.writeString(entry.resolve("state.json"), "{\"state\":\"RUNNING\"}");
        executor.recover();
        assertTrue(Files.readString(entry.resolve("state.json")).contains("FAILED"));
        assertEquals("before", Files.readString(work.resolve("existing")));
    }
    @Test void recoveryWaitsForRecentlyExitedProcessLock() throws Exception {
        var executor = executor(0, false, false);
        var channel = java.nio.channels.FileChannel.open(store.resolve("workspace.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        var lock = channel.lock();
        Thread release = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(150);
                lock.close();
                channel.close();
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        try { executor.recover(); }
        finally { release.join(); channel.close(); }
        assertEquals("before", Files.readString(work.resolve("existing")));
    }
    private static ProcessIO.Result ok(String value) {
        return new ProcessIO.Result(0, value, "", false, false);
    }
}
