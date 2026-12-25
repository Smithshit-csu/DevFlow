package com.clicoding.tool.impl;

import com.clicoding.tool.ToolResult;
import com.clicoding.tool.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * move_file 的测试。
 *
 * <p>重点在<b>覆盖保护</b>：移动配合静默覆盖，等于凭空删掉一个文件，
 * 而且不留痕迹。这是本工具最重要的行为，必须有测试钉住。
 */
class MoveFileToolTest {

    @TempDir
    Path tempDir;

    private Workspace workspace;

    @BeforeEach
    void setUp() {
        workspace = new Workspace(tempDir);
    }

    @Test
    @DisplayName("重命名文件")
    void renamesFile() throws Exception {
        write("old.txt", "内容");

        ToolResult result = move("old.txt", "new.txt");

        assertTrue(result.success(), result.content());
        assertFalse(Files.exists(tempDir.resolve("old.txt")), "源文件应已不存在");
        assertEquals("内容", Files.readString(tempDir.resolve("new.txt")));
    }

    @Test
    @DisplayName("移动到不存在的子目录时自动建目录")
    void createsParentDirectories() throws Exception {
        write("a.txt", "内容");

        ToolResult result = move("a.txt", "deep/nested/b.txt");

        assertTrue(result.success(), result.content());
        assertEquals("内容", Files.readString(tempDir.resolve("deep/nested/b.txt")));
    }

    // ------------------------------------------------------------------
    // 覆盖保护（本工具的核心价值）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("【核心】目标已存在时默认拒绝，且两边文件都不动")
    void refusesToOverwriteByDefault() throws Exception {
        write("source.txt", "源内容");
        write("target.txt", "目标原有内容");

        ToolResult result = move("source.txt", "target.txt");

        // 这是本工具存在的最大理由：mv 会静默覆盖，
        // 而"移动一个文件"看起来无害，实际可能悄悄毁掉另一个文件
        assertFalse(result.success(), "默认不该覆盖已有文件");
        assertTrue(result.content().contains("overwrite"), result.content());
        // 两边都必须原封不动
        assertEquals("源内容", Files.readString(tempDir.resolve("source.txt")));
        assertEquals("目标原有内容", Files.readString(tempDir.resolve("target.txt")));
    }

    @Test
    @DisplayName("显式 overwrite=true 才允许覆盖")
    void allowsOverwriteWhenExplicit() throws Exception {
        write("source.txt", "源内容");
        write("target.txt", "目标原有内容");

        ToolResult result = move("source.txt", "target.txt", true);

        assertTrue(result.success(), result.content());
        assertEquals("源内容", Files.readString(tempDir.resolve("target.txt")));
        assertFalse(Files.exists(tempDir.resolve("source.txt")));
        // 覆盖了东西必须在结果里说清楚 —— 用户有权知道自己丢了什么
        assertTrue(result.content().contains("覆盖"), result.content());
    }

    // ------------------------------------------------------------------
    // 边界与拒绝
    // ------------------------------------------------------------------

    @Test
    @DisplayName("源不存在时给出可读错误")
    void reportsMissingSource() throws Exception {
        ToolResult result = move("nope.txt", "target.txt");

        assertFalse(result.success());
        assertTrue(result.content().contains("不存在"), result.content());
    }

    @Test
    @DisplayName("源和目标相同时拒绝执行")
    void rejectsSamePath() throws Exception {
        write("a.txt", "内容");

        ToolResult result = move("a.txt", "a.txt");

        assertFalse(result.success());
        assertTrue(result.content().contains("相同"), result.content());
    }

    @Test
    @DisplayName("拒绝把目录移进它自己的子目录")
    void refusesMovingDirectoryIntoItself() throws Exception {
        Files.createDirectories(tempDir.resolve("parent/child"));

        ToolResult result = move("parent", "parent/child/parent");

        // 这个操作在文件系统层面是非法的，但各平台的报错信息五花八门 ——
        // 不如提前拦下来给一句人话
        assertFalse(result.success());
        assertTrue(result.content().contains("子目录"), result.content());
    }

    @Test
    @DisplayName("目标是已存在的目录时，拒绝而不是猜「移进去」")
    void refusesAmbiguousDirectoryTarget() throws Exception {
        write("a.txt", "内容");
        Files.createDirectories(tempDir.resolve("dest"));

        ToolResult result = move("a.txt", "dest");

        // mv 的语义是"移进这个目录"，但结果路径要靠拼 —— 容易让人意外
        assertFalse(result.success());
        assertTrue(result.content().contains("完整的目标文件路径"), result.content());
    }

    @Test
    @DisplayName("支持移动整个目录")
    void movesDirectories() throws Exception {
        write("srcdir/a.txt", "a");
        write("srcdir/b.txt", "b");

        ToolResult result = move("srcdir", "dstdir");

        assertTrue(result.success(), result.content());
        assertEquals("a", Files.readString(tempDir.resolve("dstdir/a.txt")));
        assertEquals("b", Files.readString(tempDir.resolve("dstdir/b.txt")));
        assertFalse(Files.exists(tempDir.resolve("srcdir")));
        assertTrue(result.content().contains("目录"), result.content());
    }

    @Test
    @DisplayName("标记为有副作用 —— 移动本质上是「删除 + 重建」")
    void isMarkedAsNotReadOnly() {
        assertFalse(new MoveFileTool(workspace).isReadOnly());
        assertEquals("move_file", new MoveFileTool(workspace).name());
    }

    // ------------------------------------------------------------------

    private ToolResult move(String source, String target) throws Exception {
        Map<String, Object> args = new HashMap<>();
        args.put("source", source);
        args.put("destination", target);
        return new MoveFileTool(workspace).execute(args);
    }

    private ToolResult move(String source, String target, boolean overwrite) throws Exception {
        Map<String, Object> args = new HashMap<>();
        args.put("source", source);
        args.put("destination", target);
        args.put("overwrite", overwrite);
        return new MoveFileTool(workspace).execute(args);
    }

    private void write(String relative, String content) throws IOException {
        Path path = tempDir.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }
}
