package com.clicoding.tool.impl;

import com.clicoding.tool.FileSupport;
import com.clicoding.tool.JsonArgs;
import com.clicoding.tool.JsonSchema;
import com.clicoding.tool.Tool;
import com.clicoding.tool.ToolResult;
import com.clicoding.tool.Workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * read_file —— 读取文本文件内容，带行号返回。
 *
 * <p>这是最基础也最重要的工具：<b>没有它，模型就只能靠猜</b>。
 * Agent 能"看到"项目代码，全靠这个工具把文件内容搬进上下文。
 *
 * <p>Day 6 起，路径解析改为经由 {@link Workspace} 统一处理 ——
 * 三个文件工具（read/write/edit）必须对"同一个路径字符串指向哪里"
 * 有一致的理解，否则会出现"读的是 A 文件、改的是 B 文件"这种诡异问题。
 */
public final class ReadFileTool implements Tool {

    /** 默认最多读取的行数。这个数字是容量和实用性之间的平衡：
     *  太小（比如 100 行）模型看不到完整文件，要反复调用；
     *  太大则一次就把上下文吃掉一大块 */
    private static final int DEFAULT_LIMIT = 2000;

    private static final int MAX_LIMIT = 10_000;

    /** 单行超过这个长度就截断。压缩过的 JS、base64 数据可能一行几十万字符 */
    private static final int MAX_LINE_LENGTH = 2000;

    private final Workspace workspace;

    public ReadFileTool(Workspace workspace) {
        this.workspace = workspace;
    }

    @Override
    public String name() {
        return "read_file";
    }

    @Override
    public String description() {
        // 最后一句关于行号的说明很重要：不说的话，模型经常会把行号
        // 一起复制进 edit_file 的 old_string，导致永远匹配不上。
        // 详情见 EditFileTool#notFoundMessage 里的第一个诊断
        return """
                读取指定文件的文本内容，返回带行号的结果。
                用于查看源码、配置文件、日志等文本文件。
                默认最多读取前 2000 行，可用 offset 和 limit 参数分段读取大文件。

                注意：
                - 行号只用于定位参考，【不属于文件内容】。用 edit_file 时请勿把行号一起复制。
                - 不能读取二进制文件。
                - 修改文件请用 edit_file（小改动）或 write_file（整体重写），不要用本工具。""";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return JsonSchema.object()
                .string("path", "文件路径。可以是相对于当前工作目录的相对路径，也可以是绝对路径", true)
                .integer("offset", "从第几行开始读（从 1 开始计数），用于分段读取大文件")
                .integer("limit", "最多读取多少行，默认 2000")
                .build();
    }

    /** 只读工具，不会修改任何东西 —— 权限系统据此允许它免审批执行 */
    @Override
    public boolean isReadOnly() {
        return true;
    }

    /**
     * 上报要读取的路径。
     *
     * <p><b>只读工具也必须上报</b>：单凭 {@code isReadOnly()} 放行会留下一个漏洞 ——
     * {@code read_file("../.ssh/id_rsa")} 属于只读操作，却读到了工作目录外的敏感文件，
     * 而同样的事情改用 bash 却会弹审批。
     * 路径上报让权限层有机会对"越界读取"单独把关。
     */
    @Override
    public List<String> targetPaths(Map<String, Object> arguments) {
        String path = JsonArgs.str(arguments, "path");
        return path == null || path.isBlank() ? List.of() : List.of(path);
    }

    @Override
    public ToolResult execute(Map<String, Object> arguments) throws IOException {
        String rawPath = JsonArgs.str(arguments, "path");
        if (rawPath == null || rawPath.isBlank()) {
            return ToolResult.error("缺少必需参数 path");
        }

        Path path = workspace.resolve(rawPath);
        if (!Files.exists(path)) {
            // 【设计要点】不抛异常，而是返回可读的错误。
            // 模型看到"文件不存在"后，通常会自己调整路径重试 ——
            // 这就是 Agent 的自我纠错能力，前提是我们把错误信息给它看
            return ToolResult.error("文件不存在：" + path
                    + "\n提示：请先确认路径拼写是否正确。");
        }
        if (Files.isDirectory(path)) {
            return ToolResult.error(workspace.display(path)
                    + " 是一个目录，不是文件，无法用 read_file 读取。");
        }

        long size = Files.size(path);
        if (size == 0) {
            return ToolResult.ok("(文件为空)");
        }

        if (FileSupport.looksBinary(path)) {
            return ToolResult.error("这是二进制文件（大小 " + size + " 字节），无法作为文本读取。");
        }

        int offset = Math.max(1, JsonArgs.intValue(arguments, "offset", 1));
        int limit = JsonArgs.intClamped(arguments, "limit", DEFAULT_LIMIT, 1, MAX_LIMIT);
        int from = offset - 1;

        // 【P2 修复】惰性读取，不再先把整个文件读进内存。
        // 多读一行（limit + 1）用于判断"后面还有没有内容"——
        // 这样就不必为了显示"共 N 行"而先遍历整个文件
        List<String> page = FileSupport.readLines(path, from, limit + 1);

        if (page.isEmpty()) {
            long total = FileSupport.countLines(path);
            return ToolResult.error("offset=" + offset + " 超出了文件总行数 "
                    + total + "，请调整参数。");
        }

        boolean hasMore = page.size() > limit;
        List<String> shown = hasMore ? page.subList(0, limit) : page;

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < shown.size(); i++) {
            // 【关键设计】行号前缀不是给人看的，是给模型看的 ——
            // 后续 edit_file 要求模型提供"原文精确文本"，有了行号定位会准得多。
            // 用制表符分隔而不是空格，便于模型解析（也便于我们的诊断代码识别）
            sb.append(from + i + 1).append('\t').append(clip(shown.get(i))).append('\n');
        }

        if (hasMore) {
            // 明确告知"还有更多"，否则模型会以为这就是全部内容（隐性问题显性化）。
            // 总行数只在真的要提示时才去统计 —— 大文件上遍历一遍并不便宜
            sb.append("\n...(后续仍有内容，已显示到第 ")
                    .append(from + shown.size()).append(" 行，可用 offset 参数继续读取)");
        }

        if (workspace.isOutside(path)) {
            sb.append("\n\n注意：该路径在工作目录之外。");
        }

        return ToolResult.ok(sb.toString());
    }

    private static String clip(String line) {
        if (line.length() <= MAX_LINE_LENGTH) {
            return line;
        }
        return line.substring(0, MAX_LINE_LENGTH) + "...(本行过长已截断)";
    }
}
