package com.clicoding.cli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 框线几何的测试。
 *
 * <p>只测几何（宽度 / 折行 / 围框），不测颜色与渲染 ——
 * {@link Output} 的配色按项目约定不进测试；这里要守住的是
 * <b>「框线是否等宽」</b>这一条硬事实，否则中文摘要会把权限卡片撑歪。
 */
class BoxTest {

    @Test
    @DisplayName("可见宽度：ASCII 一列、中文两列、ANSI 零列")
    void displayWidthCountsAsciiCjkAndAnsi() {
        assertEquals(5, Box.displayWidth("hello"));
        assertEquals(4, Box.displayWidth("你好"));
        assertEquals(4, Box.displayWidth("a你b"));   // 1 + 2 + 1
        // 红色 + 两个字母 + 复位：可见部分只有 2 列
        assertEquals(2, Box.displayWidth("\u001B[31mhi\u001B[0m"));
        assertEquals(0, Box.displayWidth(""));
        assertEquals(0, Box.displayWidth(null));
    }

    @Test
    @DisplayName("折行保留显式换行，空白行原样保留")
    void wrapKeepsExplicitNewlines() {
        List<String> lines = Box.wrap("a\n\nb", 20);
        assertEquals(List.of("a", "", "b"), lines);
    }

    @Test
    @DisplayName("折行不撕开全角字符")
    void wrapNeverSplitsWideCharacters() {
        // 每个中文占 2 列，宽度 4 时一行正好两个字
        List<String> lines = Box.wrap("你好世界", 4);
        assertEquals(List.of("你好", "世界"), lines);
    }

    @Test
    @DisplayName("折行优先在空格处断，避免撕开英文单词")
    void wrapPrefersBreakingAtSpaces() {
        List<String> lines = Box.wrap("alpha beta gamma", 10);
        // "alpha beta" 正好 10 列；"gamma" 独立成行
        assertEquals(List.of("alpha beta", "gamma"), lines);
    }

    @Test
    @DisplayName("围框各行可见宽度相等 —— 全角内容也不许把框撑歪")
    void frameKeepsEveryLineSameDisplayWidth() {
        List<String> body = List.of("创建新文件 src/Main.java（120 行）", "⚠ 该操作涉及【工作目录之外】的路径：");
        List<String> lines = Box.frame(body, "⚠ 需要确认 · write_file", 50);

        assertEquals(body.size() + 2, lines.size()); // 上 + 正文 + 下
        for (String line : lines) {
            assertEquals(50, Box.displayWidth(line), "框线宽度不一致：" + line);
        }
        // 上边框嵌标题、下边框纯横线
        assertTrue(lines.get(0).startsWith("┌─ ⚠ 需要确认 · write_file"));
        assertTrue(lines.get(lines.size() - 1).startsWith("└"));
        assertTrue(lines.get(lines.size() - 1).endsWith("┘"));
    }

    @Test
    @DisplayName("空正文也画出一行，框不塌")
    void frameHandlesEmptyBody() {
        List<String> lines = Box.frame(List.of(), "", 30);
        assertEquals(3, lines.size());
        for (String line : lines) {
            assertEquals(30, Box.displayWidth(line));
        }
    }
}
