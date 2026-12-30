package com.clicoding.os;

import com.clicoding.tool.BoundedOutputBuffer;
import java.io.*;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 子进程的输入、双流与退出共用截止时间，保证超时和中断都会清理管道及后代。 */
public final class ProcessIO {
    private ProcessIO() {}

    /** 有界执行快照；timedOut 包含进程退出但管道仍未结束的情况。 */
    public record Result(int exitCode, String stdout, String stderr, boolean timedOut, boolean truncated) {}

    public static Result run(ProcessBuilder builder, String input, Duration timeout, int cap)
            throws IOException, InterruptedException {
        return run(builder, input, timeout, cap, null);
    }

    /** 可选 tee 接收原始 stdout；进程展示缓冲与历史存储拥有独立额度。 */
    public static Result run(ProcessBuilder builder, String input, Duration timeout, int cap, Writer tee)
            throws IOException, InterruptedException {
        return run(builder, input, timeout, cap, tee, ShellSupport.OUTPUT_CHARSET);
    }

    static Result run(ProcessBuilder builder, String input, Duration timeout, int cap, Writer tee, Charset charset)
            throws IOException, InterruptedException {
        Process process = builder.start();
        long deadline = System.nanoTime() + timeout.toNanos();
        var out = new BoundedOutputBuffer(cap);
        var err = new BoundedOutputBuffer(cap);
        Set<ProcessHandle> children = new HashSet<>();
        Thread stdout = Thread.ofVirtual().start(() -> drain(process.getInputStream(), out, tee, charset));
        Thread stderr = Thread.ofVirtual().start(() -> drain(process.getErrorStream(), err, null, charset));
        Thread stdin = Thread.ofVirtual().start(() -> {
            try (var writer = new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8)) {
                if (input != null) writer.write(input);
            } catch (IOException ignored) { /* 提前退出、不读取输入是合法命令行为。 */ }
        });
        boolean timedOut = false;
        try {
            while (process.isAlive() && System.nanoTime() < deadline) {
                process.descendants().forEach(children::add);
                process.waitFor(Math.max(1, Math.min(50,
                        TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))), TimeUnit.MILLISECONDS);
            }
            for (Thread thread : List.of(stdin, stdout, stderr)) {
                long left = deadline - System.nanoTime();
                if (left > 0) thread.join(Duration.ofNanos(left));
            }
            timedOut = process.isAlive() || stdin.isAlive() || stdout.isAlive() || stderr.isAlive();
            return new Result(process.isAlive() ? -1 : process.exitValue(), out.toString(), err.toString(),
                    timedOut, out.truncated() || err.truncated());
        } finally {
            // 中断标记可能已设置，清理阶段短暂清除并在最后恢复。
            boolean interrupted = Thread.interrupted();
            if (process.isAlive() || timedOut || stdin.isAlive() || stdout.isAlive() || stderr.isAlive()) {
                children.forEach(ProcessHandle::destroyForcibly);
                ShellSupport.killQuietly(process);
            }
            close(process.getOutputStream());
            close(process.getInputStream());
            close(process.getErrorStream());
            for (Thread thread : List.of(stdin, stdout, stderr)) {
                thread.interrupt();
                try { thread.join(1000); } catch (InterruptedException e) { interrupted = true; }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void drain(InputStream stream, BoundedOutputBuffer buffer, Writer tee, Charset charset) {
        try (var reader = new InputStreamReader(stream, charset)) {
            char[] chunk = new char[4096];
            int count;
            while ((count = reader.read(chunk)) >= 0) {
                buffer.append(chunk, 0, count);
                if (tee != null) try { tee.write(chunk, 0, count); } catch (IOException ignored) { /* 存储故障不能停止排空管道。 */ }
            }
        } catch (IOException ignored) { /* 超时关闭流后保留现有快照。 */ }
    }

    private static void close(Closeable stream) {
        try { stream.close(); } catch (IOException ignored) {}
    }
}
