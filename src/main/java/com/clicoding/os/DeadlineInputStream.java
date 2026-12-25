package com.clicoding.os;

import java.io.*;
import java.time.Duration;

/** HttpClient 返回流之后仍执行读取期限，防止响应头已到达而正文永久阻塞。 */
public final class DeadlineInputStream extends FilterInputStream {
    private final Thread deadline;
    public DeadlineInputStream(InputStream input, Duration timeout) {
        super(input);
        Thread owner = Thread.currentThread();
        long expires = System.nanoTime() + timeout.toNanos();
        deadline = Thread.ofVirtual().start(() -> {
            try {
                while (System.nanoTime() < expires && !owner.isInterrupted()) Thread.sleep(50);
                input.close();
            }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            catch (IOException ignored) {}
        });
    }
    @Override public void close() throws IOException {
        deadline.interrupt();
        super.close();
    }
}
