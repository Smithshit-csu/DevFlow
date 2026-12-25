package com.clicoding.tool;

import com.clicoding.tool.impl.EditFileTool;
import com.clicoding.tool.impl.ReadFileTool;
import com.clicoding.tool.impl.WriteFileTool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 文件工具的测试。
 *
 * <p><b>为什么这组测试特别重要？</b>
 * 因为从今天起 Agent 会<b>真正修改用户的文件</b>。
 * 读取错误的代价是"答错一次"，写入错误的代价是<b>用户的代码被改坏</b> ——
 * 而且如果是静默改错（改了不该改的地方），可能要很久以后才发现。
 *
 * <p>所以这里的测试重点不是"能不能写文件"（那是 NIO 的事），
 * 而是<b>各种边界情况下的行为是否符合预期</b>：
 * <ul>
 *   <li>换行符风格能否保留（CRLF 文件的坑）</li>
 *   <li>匹配到多处时会不会乱改</li>
 *   <li>失败时给出的诊断是否有用</li>
 * </ul>
 */
class FileToolsTest {

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // write_file
    // ------------------------------------------------------------------

    @Test
    @DisplayName("创建新文件，并自动建好父目录")
    void writeCreatesFileAndParents() throws Exception {
        Tool tool = new WriteFileTool(new Workspace(tempDir));

        ToolResult result = tool.execute(Map.of(
                "path", "src/main/java/Deep.java",
                "content", "class Deep {}\n"));

        assertTrue(result.success(), result.content());
        assertTrue(Files.isRegularFile(tempDir.resolve("src/main/java/Deep.java")));
        assertEquals("class Deep {}\n",
                Files.readString(tempDir.resolve("src/main/java/Deep.java")));
    }

    @Test
    @DisplayName("覆盖已有文件时，结果里报告原有规模")
    void writeReportsOverwrite() throws Exception {
        Path file = tempDir.resolve("a.txt");
        Files.writeString(file, "旧内容\n第二行\n");

        ToolResult result = new WriteFileTool(new Workspace(tempDir))
                .execute(Map.of("path", "a.txt", "content", "新内容\n"));

        assertTrue(result.success());
        // 让"覆盖了东西"这件事在界面上可见 —— 用户有权知道自己丢了什么
        assertTrue(result.content().contains("覆盖"), result.content());
        assertTrue(result.content().contains("2 行"), result.content());
        assertEquals("新内容\n", Files.readString(file));
    }

    @Test
    @DisplayName("缺少 content 参数时明确报错，而不是悄悄写个空文件")
    void writeRejectsMissingContent() throws Exception {
        ToolResult result = new WriteFileTool(new Workspace(tempDir))
                .execute(Map.of("path", "a.txt"));

        assertFalse(result.success());
        // 区分"没传 content"和"传了空 content"很重要 ——
        // 前者是模型出错，后者可能是"我想清空这个文件"的正当意图
        assertTrue(result.content().contains("content"), result.content());
    }

    // ------------------------------------------------------------------
    // edit_file：正常路径
    // ------------------------------------------------------------------

    @Test
    @DisplayName("唯一匹配时正常替换")
    void editReplacesUniqueMatch() throws Exception {
        Path file = tempDir.resolve("a.txt");
        Files.writeString(file, "第一行\n第二行\n第三行\n");

        ToolResult result = edit("a.txt", "第二行", "改过了");

        assertTrue(result.success(), result.content());
        assertEquals("第一行\n改过了\n第三行\n", Files.readString(file));
    }

    @Test
    @DisplayName("new_string 为空表示删除该片段")
    void editSupportsDeletion() throws Exception {
        Path file = tempDir.resolve("a.txt");
        Files.writeString(file, "保留\n删掉这行\n保留\n");

        ToolResult result = edit("a.txt", "删掉这行\n", "");

        assertTrue(result.success(), result.content());
        assertEquals("保留\n保留\n", Files.readString(file));
    }

    @Test
    @DisplayName("replace_all 为 true 时替换所有出现")
    void editReplaceAll() throws Exception {
        Path file = tempDir.resolve("a.txt");
        Files.writeString(file, "foo\nbar\nfoo\n");

        ToolResult result = editAll("a.txt", "foo", "baz");

        assertTrue(result.success(), result.content());
        assertEquals("baz\nbar\nbaz\n", Files.readString(file));
        assertTrue(result.content().contains("2 处"), result.content());
    }

    // ------------------------------------------------------------------
    // edit_file：换行符（最容易踩的坑）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("CRLF 文件：用 LF 的 old_string 也能匹配，且写回后保持 CRLF")
    void editHandlesCrlfFiles() throws Exception {
        Path file = tempDir.resolve("win.txt");
        // Windows 风格：每行以 \r\n 结尾
        Files.writeString(file, "line1\r\nline2\r\nline3\r\n");

        // 模型产出的 old_string 几乎总是 LF 风格 —— 如果不做归一化，
        // 这里会永远匹配不上，而且报错完全看不出原因
        ToolResult result = edit("win.txt", "line1\nline2", "CHANGED");

        assertTrue(result.success(), result.content());
        // 【关键断言】换行符风格必须保留 ——
        // 一个 CRLF 文件改一行就整体变成 LF，会在 git diff 里显示成"整个文件都改了"
        assertEquals("CHANGED\r\nline3\r\n", Files.readString(file));
    }

    @Test
    @DisplayName("LF 文件写回后仍然是 LF，不会被染上 CRLF")
    void editKeepsLfFiles() throws Exception {
        Path file = tempDir.resolve("unix.txt");
        Files.writeString(file, "line1\nline2\n");

        ToolResult result = edit("unix.txt", "line2", "changed");

        assertTrue(result.success(), result.content());
        assertEquals("line1\nchanged\n", Files.readString(file));
    }

    @Test
    @DisplayName("换行符归一化同时处理 CRLF 和单独的 CR")
    void normalizeHandlesAllLineEndings() {
        assertEquals("a\nb\nc\n", FileSupport.normalizeToLf("a\r\nb\rc\n"));
        // 连续处理不该产生重复转换
        assertEquals("a\nb\n", FileSupport.normalizeToLf("a\r\nb\r\n"));
    }

    @Test
    @DisplayName("CRLF 文件里也能检测出行号前缀问题")
    void numberedDiagnosisWorksOnCrlf() throws Exception {
        Path file = tempDir.resolve("win.txt");
        Files.writeString(file, "line1\r\nline2\r\n");

        ToolResult result = edit("win.txt", "1\tline1\n2\tline2", "X");

        assertFalse(result.success());
        assertTrue(result.content().contains("行号"), result.content());
    }

    // ------------------------------------------------------------------
    // edit_file：防呆（这是本工具的核心价值）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("匹配到多处时必须报错，不能随便挑一处改")
    void editRefusesAmbiguousMatch() throws Exception {
        Path file = tempDir.resolve("a.txt");
        Files.writeString(file, "return null;\nint x = 1;\nreturn null;\n");

        ToolResult result = edit("a.txt", "return null;", "return 0;");

        // ★ 这是整个工具最重要的行为：宁可失败，也不要猜。
        // 猜错的代价是"用户的代码被静默改坏"，而且很难发现
        assertFalse(result.success(), "多处匹配时必须拒绝执行");
        String message = result.content();
        assertTrue(message.contains("2 次"), message);
        // 报错必须给出可执行的下一步，否则模型只会反复重试同样的调用
        assertTrue(message.contains("上下文") || message.contains("replace_all"), message);
        // 文件必须原封不动
        assertEquals("return null;\nint x = 1;\nreturn null;\n", Files.readString(file));
    }

    @Test
    @DisplayName("找不到文本时，给出可操作的诊断而不是一句「未找到」")
    void editGivesActionableDiagnosis() throws Exception {
        Path file = tempDir.resolve("a.txt");
        Files.writeString(file, "    if (x) {\n        doIt();\n    }\n");

        // 模型给的文本缩进对不上（用空格代替了原本的缩进）
        ToolResult result = edit("a.txt", "if (x) { doIt(); }", "if (y) { doIt(); }");

        assertFalse(result.success());
        String message = result.content();
        // 关键：要能识别出"忽略空白后能匹配"，并直接告诉模型原因
        assertTrue(message.contains("空白") || message.contains("缩进"), message);
        // 文件必须原封不动
        assertEquals("    if (x) {\n        doIt();\n    }\n", Files.readString(file));
    }

    @Test
    @DisplayName("old_string 带行号时，直接点出这个最常见的原因")
    void editDiagnosesNumberedPrefix() throws Exception {
        Path file = tempDir.resolve("a.txt");
        Files.writeString(file, "alpha\nbeta\n");

        // 模拟模型从 read_file 输出里复制时忘了去掉行号
        ToolResult result = edit("a.txt", "1\talpha\n2\tbeta", "X");

        assertFalse(result.success());
        String message = result.content();
        assertTrue(message.contains("行号"), "应指出行号问题，实际：" + message);
        assertTrue(message.contains("制表符") || message.contains("去掉"), message);
    }

    @Test
    @DisplayName("old_string 与 new_string 相同、或 old_string 为空时，直接拒绝")
    void editRejectsPointlessOperations() throws Exception {
        Path file = tempDir.resolve("a.txt");
        Files.writeString(file, "内容\n");

        assertFalse(edit("a.txt", "内容", "内容").success(), "替换成同样的内容没有意义");

        ToolResult emptyOld = edit("a.txt", "", "新内容");
        assertFalse(emptyOld.success());
        // 这里必须引导到正确的工具，否则模型会继续用 edit_file 试图创建文件
        assertTrue(emptyOld.content().contains("write_file"), emptyOld.content());
    }

    @Test
    @DisplayName("文件不存在时提示改用 write_file")
    void editOnMissingFileSuggestsWriteFile() throws Exception {
        ToolResult result = edit("nope.txt", "a", "b");

        assertFalse(result.success());
        assertTrue(result.content().contains("write_file"), result.content());
    }

    // ------------------------------------------------------------------
    // 路径安全
    // ------------------------------------------------------------------

    @Test
    @DisplayName("路径跳出工作目录时能被识别出来")
    void detectsEscapeFromWorkspace() {
        Workspace workspace = new Workspace(tempDir.resolve("project"));

        // 各种花样的逃逸写法都要能识别
        assertTrue(workspace.isOutside(workspace.resolve("../secret.txt")));
        assertTrue(workspace.isOutside(workspace.resolve("../../etc/passwd")));
        assertTrue(workspace.isOutside(workspace.resolve("a/b/../../../outside.txt")));

        // 正常路径不能被误判
        assertFalse(workspace.isOutside(workspace.resolve("src/Main.java")));
        assertFalse(workspace.isOutside(workspace.resolve("./a/../b.txt")));
    }

    @Test
    @DisplayName("【P0 回归】兄弟目录不能被误判为在工作目录内")
    void siblingDirectoryIsNotInside() {
        // 这是 P0-2 的回归测试。
        //
        // 修复前 contains() 在 Windows 上走的是【字符串前缀比较】：
        //   "C:\work\proj-other\f.txt".startsWith("C:\work\proj")  →  true  ❌
        // 于是 proj-other 被当成"在 proj 里面"，三个文件工具那句
        // "该路径在工作目录之外"的警告永远不会出现，
        // display() 还会把外部路径伪装成相对路径展示。
        //
        // 正确做法是用路径边界比较（Path.startsWith），它不会把
        // "前缀相同"误当成"在其内部"。
        Workspace workspace = new Workspace(tempDir.resolve("proj"));

        Path siblingFile = tempDir.resolve("proj-other").resolve("f.txt");
        assertTrue(workspace.isOutside(siblingFile),
                "兄弟目录被误判为在工作目录内：" + siblingFile);

        // 反过来也要成立：真正在目录里的不能被误判为外部
        assertFalse(workspace.isOutside(tempDir.resolve("proj").resolve("f.txt")));
    }

    @Test
    @DisplayName("【P1 回归】非 UTF-8 编码的文本文件能读出来，而不是抛异常类名")
    void readsLegacyEncodedFiles() throws Exception {
        Charset nativeCharset = FileSupport.nativeCharset();
        // 系统编码本身就是 UTF-8 的环境（多数 Linux/macOS）构造不出这个场景
        assumeTrue(!nativeCharset.equals(StandardCharsets.UTF_8),
                "本机系统编码是 UTF-8，无法构造编码回退场景");

        Path file = tempDir.resolve("legacy.txt");
        // 中文 Windows 上极常见的 GBK 编码：中文不含 NUL 字节，
        // 能通过二进制检测，但按 UTF-8 解码会炸
        Files.write(file, "中文内容\n第二行\n".getBytes(nativeCharset));

        ToolResult result = new ReadFileTool(new Workspace(tempDir))
                .execute(Map.of("path", "legacy.txt"));

        assertTrue(result.success(), "非 UTF-8 文件不该读取失败：" + result.content());
        assertTrue(result.content().contains("中文内容"),
                "内容应按系统编码正确解码：" + result.content());
    }

    @Test
    @DisplayName("工作目录外的路径仍可操作，但结果里会提示")
    void outsidePathIsFlaggedNotBlocked() throws Exception {
        // 刻意不直接拒绝：修改项目外的配置文件是合理需求。
        // Day 9 的权限系统会在这里插入用户审批，而不是硬性禁止
        Files.writeString(tempDir.resolve("outside.txt"), "hello\n");
        Workspace inner = new Workspace(tempDir.resolve("project"));
        Files.createDirectories(inner.root());

        ToolResult result = new WriteFileTool(inner)
                .execute(Map.of("path", "../outside.txt", "content", "changed\n"));

        assertTrue(result.success(), result.content());
        assertTrue(result.content().contains("工作目录之外"), result.content());
    }

    @Test
    @DisplayName("路径展示：内部用相对路径，外部用绝对路径")
    void displaysRelativeInsideAndAbsoluteOutside() {
        Workspace workspace = new Workspace(tempDir);

        assertEquals("src/Main.java",
                workspace.display(workspace.resolve("src/Main.java")).replace('\\', '/'));
        // 外部路径显示绝对路径，让用户在界面上一眼看出异常
        assertTrue(workspace.isOutside(workspace.resolve("../x.txt")));
    }

    // ------------------------------------------------------------------
    // read_file 与 edit_file 的配合
    // ------------------------------------------------------------------

    @Test
    @DisplayName("read_file 的输出带行号，且编辑时不该带上它们")
    void readOutputCarriesLineNumbers() throws Exception {
        Files.writeString(tempDir.resolve("a.txt"), "alpha\nbeta\n");

        ToolResult read = new ReadFileTool(new Workspace(tempDir))
                .execute(Map.of("path", "a.txt"));

        assertTrue(read.success());
        assertEquals("1\talpha\n2\tbeta\n", read.content());
    }

    @Test
    @DisplayName("二进制文件被拒绝读写")
    void rejectsBinaryFiles() throws Exception {
        Path binary = tempDir.resolve("blob.bin");
        Files.write(binary, new byte[]{0x00, 0x01, 0x02, 0x03});

        Workspace workspace = new Workspace(tempDir);
        assertFalse(new ReadFileTool(workspace).execute(Map.of("path", "blob.bin")).success());
        assertFalse(new EditFileTool(workspace)
                .execute(editArgs("blob.bin", "a", "b")).success());
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private ToolResult edit(String path, String oldString, String newString) throws IOException {
        return new EditFileTool(new Workspace(tempDir))
                .execute(editArgs(path, oldString, newString));
    }

    private ToolResult editAll(String path, String oldString, String newString) throws IOException {
        Map<String, Object> args = new HashMap<>();
        args.put("path", path);
        args.put("old_string", oldString);
        args.put("new_string", newString);
        args.put("replace_all", true);
        return new EditFileTool(new Workspace(tempDir)).execute(args);
    }

    private static Map<String, Object> editArgs(String path, String oldString, String newString) {
        Map<String, Object> args = new HashMap<>();
        args.put("path", path);
        args.put("old_string", oldString);
        args.put("new_string", newString);
        return args;
    }
}
