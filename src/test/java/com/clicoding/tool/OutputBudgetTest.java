package com.clicoding.tool;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 长日志必须保留结尾结论，且读取缓冲和返回内容均有界。 */
class OutputBudgetTest {
    @Test void toolResultKeepsBothEndsWithinTheLimit() {
        String result = ToolResult.error("BEGIN" + "x".repeat(50000) + "BUILD FAILURE").content();
        assertTrue(result.startsWith("BEGIN"));
        assertTrue(result.endsWith("BUILD FAILURE"));
        assertTrue(result.contains("省略"));
        assertTrue(result.length() <= ToolResult.MAX_OUTPUT_CHARS);
    }

    @Test void bufferRollsTailAndPreservesShortOutputExactly() {
        BoundedOutputBuffer buffer = new BoundedOutputBuffer(100);
        char[] first = "BEGIN".toCharArray(); buffer.append(first, 0, first.length);
        assertEquals("BEGIN", buffer.toString());
        char[] chunk = "x".repeat(4096).toCharArray();
        for (int i = 0; i < 100; i++) buffer.append(chunk, 0, chunk.length);
        char[] last = "FAILURE".toCharArray(); buffer.append(last, 0, last.length);
        assertTrue(buffer.truncated());
        assertTrue(buffer.toString().startsWith("BEGIN"));
        assertTrue(buffer.toString().endsWith("FAILURE"));
        assertTrue(buffer.toString().length() < 150);
    }
}
