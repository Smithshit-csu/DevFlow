package com.clicoding.os;

import java.io.*;

/** 逐行读取时在分配前限制单行，避免先读入超长行后才截断。 */
public final class BoundedReader {
    private BoundedReader() {}
    public static String readLine(BufferedReader reader, int limit, boolean rejectOverflow) throws IOException {
        StringBuilder text = new StringBuilder(Math.min(limit, 4096));
        boolean found = false, clipped = false;
        int c;
        while ((c = reader.read()) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("读取已取消");
            found = true;
            if (c == '\n') break;
            if (c == '\r') {
                reader.mark(1);
                if (reader.read() != '\n') reader.reset();
                break;
            }
            if (text.length() < limit) text.append((char)c);
            else if (rejectOverflow) throw new IOException("单行超过读取上限 " + limit);
            else clipped = true;
        }
        return !found ? null : text + (clipped ? "...[本行过长已截断]" : "");
    }
}
