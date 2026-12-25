package com.clicoding.tool.impl;

import com.clicoding.tool.FileSupport;
import com.clicoding.tool.JsonArgs;
import com.clicoding.tool.JsonSchema;
import com.clicoding.tool.ScanRules;
import com.clicoding.tool.Tool;
import com.clicoding.tool.ToolResult;
import com.clicoding.tool.Workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * list_dir —— 列出目录内容。
 *
 * <p><b>为什么不直接用 bash 的 {@code dir} / {@code ls}？</b>
 *
 * <p>因为 shell 的输出是<b>给人看的</b>，不是给模型看的：
 * <pre>
 *   驱动器 F 中的卷是 Study
 *   卷的序列号是 16C8-8CC1
 *   F:\JavaStudy\CliCoding\src 的目录
 *   2026/09/19  16:46    &lt;DIR&gt;          .
 *   2026/09/14  10:30    &lt;DIR&gt;          main
 *                  0 个文件              0 字节
 *                  4 个目录 10,657,062,912 可用字节
 * </pre>
 * 大量篇幅花在卷标、时间戳、可用空间上 —— 这些对"理解项目结构"毫无价值，
 * 却每一轮都要占 token。
 *
 * <p>专用工具能输出<b>恰好是模型需要的那点信息</b>：名字、是不是目录、多大。
 * 而且格式稳定 —— 模型不需要为 Windows 和 Linux 学两套解析规则。
 *
 * <p><b>这是"专用工具 vs 通用 shell"的核心权衡</b>：
 * shell 更灵活，但输出格式对模型不友好且平台相关；
 * 专用工具输出干净、跨平台一致，代价是能力受限。
 * 实践中的经验是：<b>高频且格式固定的操作做成专用工具，长尾需求留给 bash。</b>
 */
public final class ListDirTool implements Tool {

    private static final int DEFAULT_DEPTH = 1;
    private static final int MAX_DEPTH = 3;

    private final Workspace workspace;

    public ListDirTool(Workspace workspace) {
        this.workspace = workspace;
    }

    @Override
    public String name() {
        return "list_dir";
    }

    @Override
    public String description() {
        return """
                列出目录内容，返回一层或几层的结构。
                用于：了解项目布局、确认某个目录下有什么、看看模块划分。

                输出格式：目录以 "/" 结尾，文件带大小。目录排在文件前面。

                注意：
                - 默认只列一层（depth=1），可用 depth 参数展开到最多 3 层。
                - 会自动跳过 .git、target、node_modules、build 等目录 ——
                  这些是构建产物或依赖，不是源码。确实需要查看它们时请用 bash。
                - 单个目录超过 200 项时只显示前 200 项。

                如果已经知道要找什么文件名或内容，用 glob / grep 更直接。""";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return JsonSchema.object()
                .string("path", "目录路径，默认为当前工作目录")
                .integer("depth", "展开层数，默认 1，最大 3")
                .build();
    }

    @Override
    public boolean isReadOnly() {
        return true;
    }

    /** 上报要列举的目录。缺省时是工作目录本身，不算越界 */
    @Override
    public List<String> targetPaths(Map<String, Object> arguments) {
        String path = JsonArgs.str(arguments, "path");
        return path == null || path.isBlank() ? List.of(".") : List.of(path);
    }

    @Override
    public ToolResult execute(Map<String, Object> arguments) throws IOException {
        String rawPath = JsonArgs.str(arguments, "path");
        Path dir = (rawPath == null || rawPath.isBlank())
                ? workspace.root()
                : workspace.resolve(rawPath);

        if (!Files.exists(dir)) {
            return ToolResult.error("目录不存在：" + dir);
        }
        if (!Files.isDirectory(dir)) {
            return ToolResult.error(workspace.display(dir)
                    + " 是一个文件，不是目录。查看文件内容请用 read_file。");
        }

        int depth = JsonArgs.intClamped(arguments, "depth", DEFAULT_DEPTH, 1, MAX_DEPTH);

        StringBuilder sb = new StringBuilder();
        sb.append(workspace.display(dir)).append("  (depth=").append(depth).append(")\n");

        Counter counter = new Counter();
        appendEntries(sb, dir, "", depth, counter);

        sb.append("\n共 ").append(counter.dirs).append(" 个目录，")
                .append(counter.files).append(" 个文件");
        if (counter.truncated) {
            sb.append("（部分目录条目过多，已截断）");
        }

        if (workspace.isOutside(dir)) {
            sb.append("\n注意：该路径在工作目录之外。");
        }
        return ToolResult.ok(sb.toString());
    }

    /**
     * 递归展开目录。
     *
     * <p>忽略规则在<b>展开子目录时</b>判断，而不是在列出条目时 ——
     * 这样用户能看到 {@code target/} 这个目录<b>存在</b>（有助于理解项目结构），
     * 只是不展开它里面的上千个 class 文件。
     * <b>"知道它在那儿"和"翻遍它"是两件事。</b>
     */
    private void appendEntries(StringBuilder sb, Path dir, String indent,
                               int remainingDepth, Counter counter) throws IOException {
        List<Path> entries = listSorted(dir);
        if (entries.size() > ScanRules.MAX_ENTRIES_PER_DIR) {
            entries = entries.subList(0, ScanRules.MAX_ENTRIES_PER_DIR);
            counter.truncated = true;
        }

        for (Path entry : entries) {
            boolean isDir = Files.isDirectory(entry);
            if (isDir) {
                counter.dirs++;
                sb.append(indent).append(entry.getFileName()).append("/\n");
                // 只在还有深度余额、且不是噪音目录时才继续展开
                if (remainingDepth > 1 && !ScanRules.isIgnoredDirName(entry)) {
                    appendEntries(sb, entry, indent + "  ", remainingDepth - 1, counter);
                }
            } else {
                counter.files++;
                sb.append(indent).append(entry.getFileName())
                        .append("  ").append(FileSupport.humanSize(sizeOf(entry))).append("\n");
            }
        }
    }

    /** 目录在前、文件在后，各自按名字排序 —— 顺序稳定，便于模型对比两次输出 */
    private static List<Path> listSorted(Path dir) throws IOException {
        List<Path> entries = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.forEach(entries::add);
        }
        entries.sort(Comparator
                .comparing((Path p) -> !Files.isDirectory(p))
                .thenComparing(p -> p.getFileName().toString().toLowerCase()));
        return entries;
    }

    private static long sizeOf(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0;
        }
    }

    /** 递归过程中的计数器 */
    private static final class Counter {
        int dirs;
        int files;
        boolean truncated;
    }
}
