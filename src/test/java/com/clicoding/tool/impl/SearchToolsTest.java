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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * list_dir / glob / grep 三个搜索类工具的测试。
 *
 * <p><b>为什么这三个放一起测？</b>
 * 因为它们共享同一套遍历规则（{@code ScanRules}），
 * 有大量<b>交叉行为</b>需要一起验证：三者对同一个目录树，
 * 给出的"可见范围"必须一致 —— 如果一个跳过了 {@code target/}
 * 而另一个没跳，模型就会对项目结构形成矛盾的认识。
 *
 * <p>测试用的目录树刻意造了 {@code target/} 和二进制文件，
 * 正是为了钉住这些边界。
 */
class SearchToolsTest {

    @TempDir
    Path tempDir;

    private Workspace workspace;

    @BeforeEach
    void setUp() throws IOException {
        workspace = new Workspace(tempDir);
        write("src/Main.java", "public class Main {\n    // TODO: implement\n}\n");
        write("src/util/Helper.java", "public class Helper {\n    // TODO: refactor\n}\n");
        write("docs/README.md", "# 文档\n\nTODO list here\n");
        write("pom.xml", "<project></project>\n");
        // 噪音目录：内容不该出现在任何搜索结果里
        write("target/classes/Main.class", "fake class bytes");
        write("node_modules/pkg/index.js", "// TODO in node_modules\n");
        // 二进制文件：扩展名不在白名单，且内容含 NUL
        Path binary = tempDir.resolve("logo.png");
        Files.write(binary, new byte[]{0x00, 0x01, 0x02, 'T', 'O', 'D', 'O'});
    }

    // ------------------------------------------------------------------
    // list_dir
    // ------------------------------------------------------------------

    @Test
    @DisplayName("列出目录：目录在前、文件在后，带大小")
    void listsDirectory() throws Exception {
        ToolResult result = new ListDirTool(workspace).execute(Map.of());

        assertTrue(result.success(), result.content());
        String out = result.content();
        assertTrue(out.contains("src/"), out);
        assertTrue(out.contains("docs/"), out);
        assertTrue(out.contains("pom.xml"), out);
        // 目录带斜杠后缀是给人（和模型）区分目录与文件的视觉线索
        assertTrue(out.contains("target/"), "目录本身应可见：" + out);
    }

    @Test
    @DisplayName("depth 控制展开层数")
    void respectsDepth() throws Exception {
        ToolResult one = new ListDirTool(workspace).execute(Map.of("depth", 1));
        assertFalse(one.content().contains("Main.java"),
                "depth=1 不该展开 src 的内容：" + one.content());

        ToolResult two = new ListDirTool(workspace).execute(Map.of("depth", 2));
        assertTrue(two.content().contains("Main.java"),
                "depth=2 应展开一层：" + two.content());
        assertFalse(two.content().contains("Helper.java"),
                "depth=2 不该展开到 util/ 里面：" + two.content());
    }

    @Test
    @DisplayName("噪音目录可见但不展开 —— 「知道它在那儿」和「翻遍它」是两件事")
    void ignoredDirsVisibleButNotExpanded() throws Exception {
        ToolResult result = new ListDirTool(workspace).execute(Map.of("depth", 3));

        assertTrue(result.content().contains("target/"),
                "应该看得到 target 目录存在：" + result.content());
        assertFalse(result.content().contains("Main.class"),
                "但不该展开它里面的构建产物：" + result.content());
    }

    @Test
    @DisplayName("路径不存在或不是目录时给出指引")
    void handlesBadPath() throws Exception {
        ToolResult missing = new ListDirTool(workspace).execute(Map.of("path", "nope"));
        assertFalse(missing.success());

        ToolResult isFile = new ListDirTool(workspace).execute(Map.of("path", "pom.xml"));
        assertFalse(isFile.success());
        // 报错要指向正确的工具，否则模型可能反复重试
        assertTrue(isFile.content().contains("read_file"), isFile.content());
    }

    // ------------------------------------------------------------------
    // glob
    // ------------------------------------------------------------------

    @Test
    @DisplayName("双星号递归匹配所有层级")
    void globRecursesWithDoubleStar() throws Exception {
        ToolResult result = glob(Map.of("pattern", "**/*.java"));

        assertTrue(result.success(), result.content());
        assertTrue(result.content().contains("src/Main.java"), result.content());
        assertTrue(result.content().contains("src/util/Helper.java"), result.content());
        assertTrue(result.content().contains("共 2 个匹配"), result.content());
    }

    @Test
    @DisplayName("不含路径的简单模式也递归 —— *.java 等价于 **/*.java")
    void simplePatternAlsoRecurses() throws Exception {
        // Java 的 glob 里 "*.java" 严格来说只匹配当前目录。
        // 但对使用者（和模型）来说，"找所有 java 文件"才是本意，
        // 所以实现里对不含分隔符的模式额外按文件名匹配了一次
        ToolResult result = glob(Map.of("pattern", "*.java"));

        assertTrue(result.content().contains("src/util/Helper.java"),
                "简单模式应当递归：" + result.content());
    }

    @Test
    @DisplayName("单星号不跨目录层级")
    void singleStarDoesNotCrossDirectories() throws Exception {
        // 这条守的是 glob 语义本身 —— 如果实现把 * 当成 ** 用，
        // 模型就无法表达"只找这一层"这个需求了
        ToolResult result = glob(Map.of("pattern", "src/*.java"));

        assertTrue(result.content().contains("src/Main.java"), result.content());
        assertFalse(result.content().contains("Helper.java"),
                "src/*.java 不该匹配子目录里的文件：" + result.content());
    }

    @Test
    @DisplayName("glob 会跳过 target / node_modules")
    void globSkipsNoiseDirectories() throws Exception {
        ToolResult result = glob(Map.of("pattern", "**/*"));

        assertFalse(result.content().contains("node_modules"), result.content());
        assertFalse(result.content().contains("Main.class"), result.content());
    }

    @Test
    @DisplayName("没匹配到时给出的是诊断，不是一句「未找到」")
    void globGivesDiagnosis() throws Exception {
        ToolResult result = glob(Map.of("pattern", "**/*.kt"));

        assertTrue(result.success(), "没找到文件不是错误");
        assertTrue(result.content().contains("没有找到"), result.content());
        // 关键：要提示"* 不递归"这个最常见的误解
        assertTrue(result.content().contains("递归") || result.content().contains("**"),
                result.content());
    }

    @Test
    @DisplayName("非法 glob 模式报错，不抛异常")
    void globHandlesInvalidPattern() throws Exception {
        ToolResult result = glob(Map.of("pattern", "src/[unclosed"));

        assertFalse(result.success());
        assertTrue(result.content().contains("不合法"), result.content());
    }

    // ------------------------------------------------------------------
    // grep
    // ------------------------------------------------------------------

    @Test
    @DisplayName("【核心】用 find 而非 matches —— 行内部分匹配也算命中")
    void grepMatchesSubstringNotWholeLine() throws Exception {
        // 如果实现用了 matches()，这里会失败：
        // 它要求整行恰好是 "TODO"，而实际行是 "    // TODO: implement"
        ToolResult result = grep(Map.of("pattern", "TODO", "glob", "*.java"));

        assertTrue(result.success(), result.content());
        assertTrue(result.content().contains("TODO: implement"), result.content());
        assertTrue(result.content().contains("TODO: refactor"), result.content());
    }

    @Test
    @DisplayName("结果带 文件:行号:内容，行号准确")
    void grepReportsLineNumbers() throws Exception {
        ToolResult result = grep(Map.of("pattern", "TODO", "glob", "Main.java"));

        // Main.java 第 2 行才是 TODO
        assertTrue(result.content().contains("src/Main.java:2:"),
                "行号应当是 2：" + result.content());
    }

    @Test
    @DisplayName("glob 参数限制文件类型")
    void grepRespectsGlobFilter() throws Exception {
        ToolResult javaOnly = grep(Map.of("pattern", "TODO", "glob", "*.java"));
        assertTrue(javaOnly.content().contains("Main.java"), javaOnly.content());
        assertFalse(javaOnly.content().contains("README.md"), javaOnly.content());

        ToolResult mdOnly = grep(Map.of("pattern", "TODO", "glob", "*.md"));
        assertTrue(mdOnly.content().contains("README.md"), mdOnly.content());
        assertFalse(mdOnly.content().contains("Main.java"), mdOnly.content());
    }

    @Test
    @DisplayName("【R2-P1-3 回归】grep 的 glob 支持带路径的写法，与 glob 工具语义一致")
    void grepGlobAcceptsPathPatterns() throws Exception {
        // 修复前只把文件名交给匹配器，于是带路径的写法全部静默返回空结果：
        //   glob=*.java        → 命中      ✅
        //   glob=**/*.java     → 空结果    ❌
        //   glob=src/**/*.java → 空结果    ❌
        //
        // 而参数名和 glob 工具完全一样 —— 后者正在教模型"递归要用双星号"，
        // 模型刚学会的姿势换个工具就失效，且诊断信息里没有一条指向真正原因
        for (String pattern : List.of("**/*.java", "src/**/*.java", "src/*.java")) {
            ToolResult result = grep(Map.of("pattern", "TODO", "glob", pattern));
            assertTrue(result.content().contains("Main.java"),
                    "glob=" + pattern + " 应当命中，实际：" + result.content());
        }
    }

    @Test
    @DisplayName("【R2-P2-1 回归】bin / out 不再被无条件跳过")
    void binAndOutAreSearchable() throws Exception {
        // 修复前这两个名字在忽略清单里，而大量项目把启动脚本、模板、
        // 辅助程序放在 bin/ 下 —— 误伤的 symptom 是"模型找不到明明存在的文件"，
        // 而且它根本不会知道东西被工具藏起来了
        write("bin/Helper.java", "class Helper { // TODO in bin }\n");
        write("out/Generated.java", "class Generated { // TODO in out }\n");

        ToolResult result = grep(Map.of("pattern", "TODO", "glob", "*.java"));

        assertTrue(result.content().contains("bin/Helper.java"),
                "bin 目录可能装源码，不该被跳过：" + result.content());
        assertTrue(result.content().contains("out/Generated.java"),
                "out 目录不该被跳过：" + result.content());
    }

    @Test
    @DisplayName("默认不区分大小写")
    void grepIsCaseInsensitiveByDefault() throws Exception {
        ToolResult result = grep(Map.of("pattern", "todo", "glob", "*.java"));
        assertTrue(result.content().contains("TODO"), result.content());

        Map<String, Object> sensitive = new HashMap<>();
        sensitive.put("pattern", "todo");
        sensitive.put("glob", "*.java");
        sensitive.put("case_sensitive", true);
        ToolResult strict = new GrepTool(workspace).execute(sensitive);
        assertTrue(strict.content().contains("没有找到"), strict.content());
    }

    @Test
    @DisplayName("grep 跳过噪音目录和二进制文件")
    void grepSkipsNoiseAndBinary() throws Exception {
        // node_modules 里确实有 TODO，但不该被搜到
        ToolResult result = grep(Map.of("pattern", "TODO"));

        assertFalse(result.content().contains("node_modules"), result.content());
        assertFalse(result.content().contains("logo.png"), result.content());
    }

    @Test
    @DisplayName("正则特殊字符需要转义 —— 不转义时的诊断要说清这一点")
    void grepDiagnosesUnescapedRegex() throws Exception {
        // 搜代码片段 "list.add(x)" 而没转义括号和点
        ToolResult result = grep(Map.of("pattern", "list.add(x)", "glob", "*.java"));

        // (x) 是正则分组，能编译；匹配不到才是问题
        assertTrue(result.content().contains("没有找到"), result.content());
        assertTrue(result.content().contains("转义"), "诊断应指出转义问题：" + result.content());
    }

    @Test
    @DisplayName("非法正则直接报错并提示转义")
    void grepHandlesInvalidRegex() throws Exception {
        ToolResult result = grep(Map.of("pattern", "[unclosed", "glob", "*.java"));

        assertFalse(result.success());
        assertTrue(result.content().contains("不合法"), result.content());
        assertTrue(result.content().contains("转义"), result.content());
    }

    @Test
    @DisplayName("max_results 生效且结果不完整时明确标注")
    void grepRespectsMaxResults() throws Exception {
        write("many.txt", "hit\n".repeat(50));

        Map<String, Object> args = new HashMap<>();
        args.put("pattern", "hit");
        args.put("glob", "*.txt");
        args.put("max_results", 10);
        ToolResult result = new GrepTool(workspace).execute(args);

        assertTrue(result.content().contains("共 10 条匹配"), result.content());
        assertTrue(result.content().contains("不完整") || result.content().contains("上限"),
                "结果被截断时必须说明：" + result.content());
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private ToolResult glob(Map<String, Object> args) throws Exception {
        return new GlobTool(workspace).execute(args);
    }

    private ToolResult grep(Map<String, Object> args) throws Exception {
        return new GrepTool(workspace).execute(args);
    }

    private void write(String relative, String content) throws IOException {
        Path path = tempDir.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }
}
