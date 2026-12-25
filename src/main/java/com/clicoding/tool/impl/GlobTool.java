package com.clicoding.tool.impl;

import com.clicoding.tool.JsonArgs;
import com.clicoding.tool.JsonSchema;
import com.clicoding.tool.ScanRules;
import com.clicoding.tool.Tool;
import com.clicoding.tool.ToolResult;
import com.clicoding.tool.Workspace;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * glob —— 按文件名模式查找文件。
 *
 * <p><b>它和 grep 的分工是本工具集里最常被混淆的一对</b>：
 * <pre>
 *   glob  —— 找<b>文件</b>：名字叫什么？（"所有测试类在哪？"）
 *   grep  —— 找<b>内容</b>：哪个文件里有这段文本？（"谁用了这个函数？"）
 * </pre>
 * 两者的描述里都明确写了这个分工 —— 因为实践中最常见的失效模式，
 * 就是模型拿着 grep 去干 glob 的活（用正则去匹配文件路径）。
 *
 * <h3>Java 的 glob 语法要点</h3>
 * <table border="1">
 *   <tr><th>写法</th><th>含义</th></tr>
 *   <tr><td>{@code *}</td><td>匹配任意字符，<b>但不跨越目录分隔符</b></td></tr>
 *   <tr><td>{@code **}</td><td>匹配任意字符，<b>跨越目录分隔符</b></td></tr>
 *   <tr><td>{@code ?}</td><td>匹配单个字符</td></tr>
 *   <tr><td>{@code {a,b}}</td><td>匹配 a 或 b（分组）</td></tr>
 *   <tr><td>{@code [abc]}</td><td>匹配字符集合中的一个</td></tr>
 * </table>
 *
 * <p><b>最容易搞混的是单星号和双星号：</b>
 * 单星号不跨越目录分隔符，双星号会。
 * 也就是说在 {@code src} 下找 java 文件时，用单星号只能匹配它的直接子文件，
 * 要递归到更深的子目录必须换成双星号版本。
 *
 * <p>这是从 shell 带过来的习惯差异（bash 里默认同样不递归），
 * 所以工具描述里专门给了几个常用模式的例子。
 *
 * <p><b>【写代码时的坑】上面这些具体模式示例没有写在 Javadoc 里。</b>
 * 因为 glob 的递归写法（双星号紧跟斜杠）里含有 {@code *} + {@code /}
 * 这个组合 —— 而那正是 Javadoc 注释的结束符。
 * 直接写在注释里会<b>提前终止注释块</b>，导致一大段说明变成代码，
 * 报出的却是"语法错误"这种完全指错方向的提示。
 * 同样的坑还有正则里的 {@code *} + {@code /}、以及 Windows 路径里的反斜杠加小写 u
 * （那是 Unicode 转义）。<b>注释不是法外之地。</b>
 */
public final class GlobTool implements Tool {

    private static final int DEFAULT_MAX_RESULTS = 200;
    private static final int HARD_MAX_RESULTS = 1000;

    private final Workspace workspace;

    public GlobTool(Workspace workspace) {
        this.workspace = workspace;
    }

    @Override
    public String name() {
        return "glob";
    }

    @Override
    public String description() {
        return """
                按【文件名模式】查找文件，返回匹配的文件路径列表。
                用于：找出某类文件（如所有测试类、所有配置文件）在哪。

                与 grep 的分工：本工具找【文件】，grep 找【文件内容】。
                如果你想知道"哪些文件里出现了某段代码"，请用 grep。

                常用模式：
                  **/*.java        所有 java 文件（递归所有层级）
                  src/**/*.java    只要 src 下的
                  *.md             按文件名匹配，不限制目录层级
                  **/Test*.java    所有以 Test 开头的 java 文件

                注意 * 和 ** 的区别：* 不跨越目录分隔符，** 会。
                路径用 / 分隔（Windows 上也用 /）。

                会自动跳过 .git、target、node_modules 等目录。""";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return JsonSchema.object()
                .string("pattern", "glob 模式，如 **/*.java", true)
                .string("path", "搜索起点目录，默认为当前工作目录")
                .integer("max_results", "最多返回多少条，默认 200，上限 1000")
                .build();
    }

    @Override
    public boolean isReadOnly() {
        return true;
    }

    /** 上报搜索起点。越界的搜索起点会让整个搜索都发生在工作目录之外 */
    @Override
    public List<String> targetPaths(Map<String, Object> arguments) {
        String path = JsonArgs.str(arguments, "path");
        return path == null || path.isBlank() ? List.of(".") : List.of(path);
    }

    @Override
    public ToolResult execute(Map<String, Object> arguments) throws IOException {
        String pattern = JsonArgs.str(arguments, "pattern");
        if (pattern == null || pattern.isBlank()) {
            return ToolResult.error("缺少必需参数 pattern");
        }
        pattern = pattern.trim().replace('\\', '/');

        String rawPath = JsonArgs.str(arguments, "path");
        Path start = (rawPath == null || rawPath.isBlank())
                ? workspace.root()
                : workspace.resolve(rawPath);

        if (!Files.exists(start)) {
            return ToolResult.error("搜索起点不存在：" + workspace.display(start));
        }
        if (!Files.isDirectory(start)) {
            return ToolResult.error(workspace.display(start) + " 不是目录。");
        }

        // 先校验合法性（给出可读报错），再展开成一组匹配器 ——
        // 展开是因为 Java 的 `**/` 至少要匹配一层目录，与直觉不符，
        // 详见 ScanRules.globMatchers 的说明
        if (ScanRules.matcherOrNull(pattern) == null) {
            return ToolResult.error("glob 模式不合法：" + pattern
                    + "\n提示：路径分隔符请用 /，如 src/**/*.java");
        }
        List<PathMatcher> matchers = ScanRules.globMatchers(pattern);

        int maxResults = JsonArgs.intClamped(
                arguments, "max_results", DEFAULT_MAX_RESULTS, 1, HARD_MAX_RESULTS);

        // 不含分隔符的模式（如 *.md）额外按文件名匹配 ——
        // 这样它等价于 **/*.md，能递归所有层级，符合大多数人的直觉
        boolean alsoMatchFileName = pattern.indexOf('/') < 0;

        Collected collected = collect(start, matchers, alsoMatchFileName, maxResults);
        List<Path> matches = collected.paths();

        if (matches.isEmpty()) {
            return ToolResult.ok(noMatchMessage(pattern, start) + collected.warning());
        }

        boolean truncated = matches.size() > maxResults;
        if (truncated) {
            matches = new ArrayList<>(matches.subList(0, maxResults));
        }
        matches.sort(Comparator.comparing(p -> start.relativize(p).toString()));

        StringBuilder sb = new StringBuilder();
        for (Path path : matches) {
            sb.append(start.relativize(path).toString().replace('\\', '/')).append('\n');
        }
        sb.append("\n共 ").append(matches.size()).append(" 个匹配");
        if (truncated) {
            sb.append("（已达到上限 ").append(maxResults)
                    .append("，结果可能不完整。请用更精确的模式缩小范围）");
        }

        if (workspace.isOutside(start)) {
            sb.append("\n注意：搜索起点在工作目录之外。");
        }
        return ToolResult.ok(sb + collected.warning());
    }

    /**
     * 收集匹配的文件。
     *
     * <p>用 {@code limit(maxResults + 1)} 而不是把整棵树走完再截断 ——
     * <b>多取一个</b>是为了区分"恰好有 maxResults 个"和"还有更多"。
     *
     * <p>{@link Files#walk} 返回的是<b>惰性流</b>，配合 limit 能真正提前
     * 停止遍历。在一个 {@code node_modules} 有几万文件的目录里，
     * 这个差别是"几十毫秒"和"好几秒"。
     */
    /** 保存访问失败，部分结果必须显式标记。 */
    private record Collected(List<Path> paths, List<String> problems) {
        String warning() { return problems.isEmpty() ? "" : "\n[结果不完整] " + String.join("；", problems); }
    }

    private Collected collect(Path start, List<PathMatcher> matchers,
                              boolean alsoMatchFileName, int maxResults) throws IOException {
        List<Path> paths = new ArrayList<>();
        List<String> problems = ScanRules.walkFiles(start, file -> {
            if (matches(matchers, start, file, alsoMatchFileName)) paths.add(file);
            return paths.size() <= maxResults;
        });
        return new Collected(paths, problems);
    }

    private static boolean matches(List<PathMatcher> matchers, Path start, Path path,
                                   boolean alsoMatchFileName) {
        Path relative = relativize(start, path);
        Path fileName = relative.getFileName();

        for (PathMatcher matcher : matchers) {
            if (matcher.matches(relative)) {
                return true;
            }
            // 只对"不含分隔符的简单模式"做文件名兜底：
            // 对 src/**/*.java 这种含路径的模式，拿文件名去匹配必然失败，试了也是白试
            if (alsoMatchFileName && fileName != null && matcher.matches(fileName)) {
                return true;
            }
        }
        return false;
    }

    private static Path relativize(Path start, Path path) {
        try {
            return start.toAbsolutePath().normalize()
                    .relativize(path.toAbsolutePath().normalize());
        } catch (IllegalArgumentException e) {
            // 不同盘符之间无法相对化（Windows 上 C: 和 D:），退回文件名
            Path name = path.getFileName();
            return name != null ? name : path;
        }
    }

    private static String noMatchMessage(String pattern, Path start) {
        return "没有找到匹配 \"" + pattern + "\" 的文件（搜索起点："
                + start + "）。\n\n"
                + "常见原因：\n"
                + "1. 模式写得太窄 —— 试试放宽，比如 **/*.java 而不是 src/main/**/Xxx*.java\n"
                + "2. 忘了递归 —— * 不跨越目录层级，要递归得用 **，如 **/*.md\n"
                + "3. 文件在自动跳过的目录里（.git、target、node_modules 等）——\n"
                + "   确实需要搜索它们的话，请改用 bash 工具。\n"
                + "4. 路径不对 —— 可以先用 list_dir 确认目录结构。";
    }

}
