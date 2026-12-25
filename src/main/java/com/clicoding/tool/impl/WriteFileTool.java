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
 * write_file —— 写入文件（创建或整体覆盖）。
 *
 * <p><b>Day 6 起，Agent 开始有破坏性了。</b>
 * 之前的 read_file 最多是"看错"，现在是"改错"。
 * 所以这个工具的设计重点不在"怎么写"，而在<b>怎么让危险可见</b>：
 * <ul>
 *   <li>描述里明确写出"会完全覆盖"，让模型知道风险</li>
 *   <li>{@code isReadOnly()} 返回 false，Day 9 的权限系统会据此要求审批</li>
 *   <li>覆盖时在结果里报告"原文件有多少内容被替换掉了"</li>
 *   <li>路径跑出工作目录时主动提示</li>
 * </ul>
 *
 * <p><b>为什么需要它，而不是只用 edit_file？</b>
 * 两者是互补的：
 * <table>
 *   <tr><th>场景</th><th>用哪个</th><th>原因</th></tr>
 *   <tr><td>创建新文件</td><td>write_file</td><td>没有原文可匹配</td></tr>
 *   <tr><td>重写整个文件</td><td>write_file</td><td>edit_file 要求 old_string 唯一，整文件替换很笨</td></tr>
 *   <tr><td>改几行</td><td><b>edit_file</b></td><td>只传差异部分，省 token 且不易误伤</td></tr>
 * </table>
 */
public final class WriteFileTool implements Tool {

    private final Workspace workspace;

    public WriteFileTool(Workspace workspace) {
        this.workspace = workspace;
    }

    @Override
    public String name() {
        return "write_file";
    }

    @Override
    public String description() {
        // 加粗的"完全覆盖"不是装饰：模型如果不清楚这一点，
        // 可能想改一行却调了 write_file，把整个文件冲掉
        return """
                将内容写入指定文件。文件不存在则创建，已存在则【完全覆盖】原有内容。

                适用场景：创建新文件；或者确实需要整体重写一个文件。

                注意：
                - 只修改文件的一小部分时，请使用 edit_file —— 它更安全，也更省 token。
                - 覆盖已有文件会丢失原有内容，调用前请确认你确实要整体重写。
                - 父目录不存在时会自动创建。
                - 写入是原子的：要么完整成功，要么文件保持原样，不会出现写坏的中间状态。""";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return JsonSchema.object()
                .string("path", "文件路径。相对路径基于当前工作目录", true)
                .string("content", "要写入的完整内容", true)
                .build();
    }

    /** 有副作用 —— 权限系统会要求用户审批 */
    @Override
    public boolean isReadOnly() {
        return false;
    }

    /**
     * 上报要写入的路径。
     *
     * <p>写操作本来就要审批，这里上报路径是为了让权限层能<b>区分对待</b>：
     * 越界写入不仅需要授权这个工具，还要用户明确知道"它要写到项目外面去"。
     * 界面上会因此多一行提示。
     */
    @Override
    public List<String> targetPaths(Map<String, Object> arguments) {
        String path = JsonArgs.str(arguments, "path");
        return path == null || path.isBlank() ? List.of() : List.of(path);
    }

    /**
     * 权限确认界面的摘要。
     *
     * <p>特意区分了"创建"和"覆盖" —— 这两件事的风险完全不同：
     * 创建一个新文件几乎无害，而覆盖会<b>丢掉原有内容</b>。
     * 用户在确认框里看到"覆盖"二字，才知道该多看一眼。
     */
    @Override
    public String describeAction(Map<String, Object> arguments) {
        String rawPath = JsonArgs.str(arguments, "path");
        Object content = arguments.get("content");
        if (rawPath == null || rawPath.isBlank()) {
            return "写入文件（路径缺失）";
        }
        long lines = content == null ? 0 : String.valueOf(content).lines().count();
        boolean existed = Files.isRegularFile(workspace.resolve(rawPath));
        return (existed ? "【覆盖】已有文件 " : "创建新文件 ") + rawPath
                + "（" + lines + " 行）";
    }

    @Override
    public ToolResult execute(Map<String, Object> arguments) throws IOException {
        String rawPath = JsonArgs.str(arguments, "path");
        if (rawPath == null || rawPath.isBlank()) {
            return ToolResult.error("缺少必需参数 path");
        }

        Object rawContent = arguments.get("content");
        if (rawContent == null) {
            return ToolResult.error("缺少必需参数 content。"
                    + "如果要清空文件，请显式传空字符串 \"\"。");
        }
        String content = String.valueOf(rawContent);

        Path target = workspace.resolve(rawPath);

        if (Files.isDirectory(target)) {
            return ToolResult.error(workspace.display(target)
                    + " 是一个目录，无法写入。请指定文件路径。");
        }

        boolean existed = Files.isRegularFile(target);
        long oldLines = existed ? countLines(target) : 0;

        // 【P2 修复】覆盖已有文件时保持它的换行符风格。
        //
        // 之前不做处理，和 edit_file 精心保留 CRLF 形成不对称：
        // 用一个 LF 内容整体重写 CRLF 文件，整个文件会在 git diff 里
        // 显示成"全部改动"——真实修改被淹没在噪音里。
        //
        // 注意只在目标文件已存在时才对齐；新建文件一律用调用方给的风格
        // （模型产出的通常是 LF，这是合理的默认）
        if (existed) {
            String lineEnding = FileSupport.detectLineEnding(target);
            content = FileSupport.toLineEnding(FileSupport.normalizeToLf(content), lineEnding);
        }

        // 自动创建父目录：模型经常要新建 src/foo/bar/Xxx.java 这种深层路径，
        // 每次都先要求它创建目录会多一轮往返
        Path parent = target.getParent();
        if (parent != null && !Files.exists(parent)) {
            Files.createDirectories(parent);
        }

        FileSupport.writeAtomically(target, content);

        return ToolResult.ok(describe(workspace, target, existed, oldLines, content));
    }

    private static String describe(Workspace workspace, Path target, boolean existed,
                                   long oldLines, String content) {
        long newLines = content.lines().count();
        StringBuilder sb = new StringBuilder();

        if (existed) {
            sb.append("已覆盖 ").append(workspace.display(target));
            sb.append("（原有 ").append(oldLines).append(" 行 → 现在 ")
                    .append(newLines).append(" 行）");
        } else {
            sb.append("已创建 ").append(workspace.display(target));
            sb.append("（").append(newLines).append(" 行 / ")
                    .append(content.length()).append(" 字符）");
        }

        // 跑出工作目录时主动提示。不直接拒绝，是因为修改项目外的配置
        // 也是合理需求；但必须让用户看见 —— Day 9 会在这里插入审批
        if (workspace.isOutside(target)) {
            sb.append("\n注意：该路径在工作目录之外。");
        }
        return sb.toString();
    }

    /**
     * 统计行数，仅用于"原文件有多少行"的展示。
     *
     * <p>用 {@link FileSupport#countLines} 而不是 {@code Files.readAllLines().size()}：
     * 前者是<b>流式</b>的，不把文件读进内存，也能自动适配 GBK 等本地编码。
     * 后者在大文件上有 OOM 风险，遇到非 UTF-8 文件还会静默返回 0。
     */
    private static long countLines(Path path) {
        try {
            return FileSupport.countLines(path);
        } catch (IOException e) {
            return 0;
        }
    }
}
