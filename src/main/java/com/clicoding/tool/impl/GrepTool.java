package com.clicoding.tool.impl;

import com.clicoding.tool.FileSupport;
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
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * grep —— 按内容正则搜索文件。
 *
 * <p><b>这是"探索陌生代码库"最常用的工具</b>：想知道某个函数在哪被调用、
 * 某个常量定义在哪、某个 TODO 有多少个 —— 都靠它。
 *
 * <h3>【最重要的实现细节】用 find() 而不是 matches()</h3>
 *
 * <p>{@link java.util.regex.Matcher} 有两个方法，语义完全不同：
 * <pre>
 *   matches()  —— 要求【整行完全匹配】模式
 *   find()     —— 行内【任意位置】出现该模式即可
 * </pre>
 * grep 的语义显然是后者。这看着像常识，但如果写成 {@code matches()}，
 * 症状会非常隐蔽：模型给个 {@code public void} 去搜，永远返回空结果 ——
 * 因为它要求整行恰好就是 "public void"，而那种行根本不存在。
 *
 * <p>模型拿不到结果，只会以为"项目里没有这个"，然后换别的关键词继续搜，
 * 一直搜不到，最后放弃或者开始猜。<b>整个过程没有一处报错。</b>
 *
 * <h3>性能上的三层过滤</h3>
 * <ol>
 *   <li><b>遍历时跳过噪音目录</b>（{@code .git} / {@code target} / {@code node_modules}）——
 *       不然一个前端项目要扫几万个文件</li>
 *   <li><b>按扩展名快速排除二进制</b>—— 零成本，挡掉图片、jar、class</li>
 *   <li><b>超过 5MB 的文件直接跳过</b>—— 大日志文件会让单次 grep 卡住好几秒</li>
 * </ol>
 * 再说一次：这些不是"优化"，而是<b>能不能用</b>的问题。
 */
public final class GrepTool implements Tool {

    private static final int DEFAULT_MAX_RESULTS = 100;
    private static final int HARD_MAX_RESULTS = 500;

    /** 匹配行的展示长度上限。有些文件是压缩过的一行几万字符，不打码会刷屏 */
    private static final int MAX_LINE_LENGTH = 300;

    private final Workspace workspace;

    public GrepTool(Workspace workspace) {
        this.workspace = workspace;
    }

    @Override
    public String name() {
        return "grep";
    }

    @Override
    public String description() {
        return """
                按【文件内容】做正则搜索，返回匹配的 文件:行号:内容。
                用于：找某个函数/变量在哪定义、在哪被引用、某个 TODO 在哪。

                与 glob 的分工：本工具搜【内容】，glob 找【文件名】。
                如果你只是想知道某个文件在哪，请用 glob。

                参数说明：
                - pattern 是【正则表达式】，不是普通文本。特殊字符（. * + ? ( ) [ ]）需要转义。
                - glob 用来限定文件类型，如 *.java、*.md（可选，但强烈建议给，
                  否则会在所有文本文件里搜，又慢又杂）。
                - 默认不区分大小写。

                示例：搜索 Java 文件里所有 TODO
                  pattern = "TODO"
                  glob = "*.java"

                会自动跳过 .git、target、node_modules 等目录、二进制文件和超过 5 MiB 的文件。
                单行最多搜索前 65536 字符，超长行和 IO 故障会标记结果不完整。""";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return JsonSchema.object()
                .string("pattern", "正则表达式，如 TODO、public\\s+void\\s+\\w+", true)
                .string("glob", "限定文件名模式，如 *.java、*.md。建议提供以缩小范围")
                .string("path", "搜索起点目录，默认为当前工作目录")
                .bool("case_sensitive", "是否区分大小写，默认 false")
                .integer("max_results", "最多返回多少条匹配行，默认 100，上限 500")
                .build();
    }

    @Override
    public boolean isReadOnly() {
        return true;
    }

    /** 上报搜索起点。注意 grep 会沿目录树读大量文件，越界起点的影响面比 read_file 更大 */
    @Override
    public List<String> targetPaths(Map<String, Object> arguments) {
        String path = JsonArgs.str(arguments, "path");
        return path == null || path.isBlank() ? List.of(".") : List.of(path);
    }

    @Override
    public ToolResult execute(Map<String, Object> arguments) throws IOException {
        String rawPattern = JsonArgs.str(arguments, "pattern");
        if (rawPattern == null || rawPattern.isBlank()) {
            return ToolResult.error("缺少必需参数 pattern");
        }

        String rawPath = JsonArgs.str(arguments, "path");
        Path start = (rawPath == null || rawPath.isBlank())
                ? workspace.root()
                : workspace.resolve(rawPath);

        if (!Files.isDirectory(start)) {
            return ToolResult.error("搜索起点不是目录或不存在：" + workspace.display(start));
        }

        Pattern regex;
        try {
            regex = Pattern.compile(rawPattern,
                    JsonArgs.bool(arguments, "case_sensitive") ? 0 : Pattern.CASE_INSENSITIVE);
        } catch (PatternSyntaxException e) {
            return ToolResult.error("正则表达式不合法：" + rawPattern
                    + "\n" + e.getMessage()
                    + "\n提示：如果要搜索的是普通文本，请把 . * + ? ( ) [ ] 等字符转义"
                    + "（前面加反斜杠）。");
        }

        String glob = JsonArgs.str(arguments, "glob");
        if (glob != null && !glob.isBlank() && ScanRules.matcherOrNull(glob.trim()) == null)
            return ToolResult.error("glob 模式不合法：" + glob);
        List<PathMatcher> fileFilters = buildFileFilters(glob);
        int maxResults = JsonArgs.intClamped(
                arguments, "max_results", DEFAULT_MAX_RESULTS, 1, HARD_MAX_RESULTS);

        SearchOutcome searched = search(start, regex, fileFilters, maxResults);
        List<String> hits = searched.hits();

        if (hits.isEmpty()) {
            return ToolResult.ok(noMatchMessage(rawPattern, arguments, start) + searched.warning());
        }

        boolean truncated = hits.size() > maxResults;
        if (truncated) {
            hits = new ArrayList<>(hits.subList(0, maxResults));
        }

        StringBuilder sb = new StringBuilder();
        for (String hit : hits) {
            sb.append(hit).append('\n');
        }
        sb.append("\n共 ").append(hits.size()).append(" 条匹配");
        if (truncated) {
            sb.append("（已达上限 ").append(maxResults)
                    .append("，结果不完整。请用更精确的 pattern 或缩小 glob 范围）");
        }
        return ToolResult.ok(sb + searched.warning());
    }

    // ------------------------------------------------------------------

    /**
     * 遍历 + 搜索。
     *
     * <p>整个链是<b>惰性</b>的：{@code Files.walk} 逐个产出路径，
     * 中间的过滤和 {@code flatMap} 都是按需拉取，
     * 最后的 {@code limit} 一旦满足就会停止向上游要数据。
     * 所以在一个大项目里，"前 100 条匹配"可能只扫了 3 个文件就返回了。
     */
    /** 搜索的完整性随结果返回，避免共享可变字段污染并发调用。 */
    private record SearchOutcome(List<String> hits, List<String> problems) {
        String warning() { return problems.isEmpty() ? "" : "\n[结果不完整] " + String.join("；", problems); }
    }

    private SearchOutcome search(Path start, Pattern regex, List<PathMatcher> fileFilters,
                                 int maxResults) throws IOException {
        List<String> hits = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        problems.addAll(ScanRules.walkFiles(start, file -> {
            if (fileFilters != null && !matchesFileFilter(fileFilters, start, file)) return true;
            try {
                if (!ScanRules.isSearchableStrict(file)) return true;
                try (var reader = FileSupport.openReader(file)) {
                String line;
                int number = 0;
                while ((line = com.clicoding.os.BoundedReader.readLine(reader, 65_536, false)) != null) {
                    number++;
                    if (line.endsWith("[本行过长已截断]") && problems.size() < 20)
                        problems.add(file + ":" + number + " 长行仅搜索前 65536 字符");
                    if (regex.matcher(line).find()) hits.add(relativize(start, file).toString().replace('\\','/')
                            + ":" + number + ": " + clip(line));
                    if (hits.size() > maxResults) return false;
                }
                }
            } catch (IOException e) {
                if (problems.size() < 20) problems.add(file + "：" + e.getMessage());
            }
            return !Thread.currentThread().isInterrupted();
        }));
        return new SearchOutcome(hits, problems);
    }

    private static List<PathMatcher> buildFileFilters(String glob) {
        if (glob == null || glob.isBlank()) {
            return null;
        }
        String trimmed = glob.trim();
        if (ScanRules.matcherOrNull(trimmed) == null) {
            return null;
        }
        return ScanRules.globMatchers(trimmed);
    }

    /**
     * 判断文件是否匹配 {@code glob} 过滤条件。
     *
     * <p><b>【修复 R2-P1-3】文件名和相对路径都要试。</b>
     *
     * <p>原本只把 {@code file.getFileName()} 交给匹配器，于是带路径的写法全部失效：
     * <pre>
     *   glob=*.java           → 命中        ✅
     *   glob=**&#47;*.java        → 空结果    ❌
     *   glob=src&#47;**&#47;*.java    → 空结果    ❌
     * </pre>
     * 而这个参数名和 {@link GlobTool} 完全一样 —— 后者<b>正在教模型</b>
     * "递归要用双星号"。模型刚学会的姿势，换个工具就静默失败，
     * 而且返回的四条诊断（正则没转义 / 内容不存在 / glob 太窄 / 起点不对）
     * <b>没有一条</b>指向真正原因。
     *
     * <p>两个都试，两种写法就都能工作 —— 代价只是多一次廉价的匹配尝试。
     */
    private static boolean matchesFileFilter(List<PathMatcher> matchers, Path start, Path file) {
        Path name = file.getFileName();
        Path relative;
        try {
            relative = start.toAbsolutePath().normalize()
                    .relativize(file.toAbsolutePath().normalize());
        } catch (IllegalArgumentException e) {
            // 不同盘符之间无法相对化（Windows 上 C: 和 D:），只认文件名那一路
            relative = null;
        }

        for (PathMatcher matcher : matchers) {
            if (name != null && matcher.matches(name)) {
                return true;
            }
            if (relative != null && matcher.matches(relative)) {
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
            Path name = path.getFileName();
            return name != null ? name : path;
        }
    }

    /** 行太长就截断 —— 压缩过的一行可能有几万字符 */
    private static String clip(String line) {
        String trimmed = line.strip();
        return trimmed.length() <= MAX_LINE_LENGTH
                ? trimmed
                : trimmed.substring(0, MAX_LINE_LENGTH) + "...(本行过长已截断)";
    }

    /**
     * 没找到匹配时的诊断。
     *
     * <p>和 Day 4 的工具一样：<b>空结果是最需要解释的一种结果</b>。
     * 因为"找不到"既可能是真的没有，也可能是搜索姿势不对 ——
     * 而模型分不清这两者，只会反复换关键词重试。
     *
     * <p>这里列出的四条原因，正好对应四种最常见的"姿势错误"。
     */
    private static String noMatchMessage(String pattern, Map<String, Object> arguments, Path start) {
        Object glob = arguments.get("glob");
        StringBuilder sb = new StringBuilder();
        sb.append("没有找到匹配 \"").append(pattern).append("\" 的内容。\n");
        if (glob != null) {
            sb.append("（限定文件名：").append(glob).append("）\n");
        }
        sb.append("\n可能的原因：\n");
        sb.append("1. 正则里的特殊字符没有转义 —— 搜代码片段时很常见。\n");
        sb.append("   例如搜 \"list.add(x)\" 里的括号和点都需要转义：list\\.add\\(x\\)\n");
        sb.append("2. 项目里确实没有这段内容 —— 换个关键词试试（比如只搜函数名）。\n");
        if (glob != null) {
            sb.append("3. glob 限定太窄（").append(glob)
                    .append("）—— 去掉它再搜一次试试。\n");
        } else {
            sb.append("3. 内容可能在非文本文件里，或者被自动跳过的目录中"
                    + "（.git / target / node_modules）。\n");
        }
        sb.append("4. 搜索起点不对（当前是 ").append(start)
                .append("）—— 可以用 list_dir 确认目录结构。\n");
        return sb.toString();
    }

}
