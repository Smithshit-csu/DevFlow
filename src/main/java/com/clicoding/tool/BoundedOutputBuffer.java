package com.clicoding.tool;

/** 有界命令日志缓冲：保留开头与滚动尾部，读满后仍持续排空进程管道。 */
public final class BoundedOutputBuffer {
    private final int headLimit;
    private final int tailLimit;
    private final StringBuilder head = new StringBuilder();
    private final StringBuilder tail = new StringBuilder();
    private long total;

    public BoundedOutputBuffer(int limit) {
        if (limit < 2) throw new IllegalArgumentException("输出上限至少为 2");
        headLimit = limit / 2;
        tailLimit = limit - headLimit;
    }

    public synchronized void append(char[] data, int offset, int length) {
        total += length;
        int first = Math.min(length, headLimit - head.length());
        head.append(data, offset, first);
        int remaining = length - first;
        if (remaining >= tailLimit) {
            tail.setLength(0);
            tail.append(data, offset + length - tailLimit, tailLimit);
        } else {
            int discard = Math.max(0, tail.length() + remaining - tailLimit);
            if (discard > 0) tail.delete(0, discard);
            tail.append(data, offset + first, remaining);
        }
    }

    public synchronized boolean truncated() { return total > headLimit + tailLimit; }

    @Override public synchronized String toString() {
        return head + (truncated() ? "\n[中间日志已省略，保留首尾]\n" : "") + tail;
    }
}
