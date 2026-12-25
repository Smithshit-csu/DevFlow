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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * move_file —— 移动或重命名文件（也支持目录）。
 *
 * <p><b>为什么需要一个专门的工具，bash 的 {@code mv} 不够吗？</b>
 *
 * <p>够，但不好。三个理由：
 * <ol>
 *   <li><b>覆盖保护</b>：{@code mv} 默认会<b>静默覆盖</b>目标文件，
 *       用户的代码就这么没了。这里默认<b>拒绝覆盖</b>，要覆盖必须显式说明</li>
 *   <li><b>路径校验</b>：走统一的 {@link Workspace}，
 *       和工作目录外的操作会给出提示（Day 9 会在这里接审批）</li>
 *   <li><b>跨平台一致</b>：{@code mv} 在 Windows 的 cmd 里根本不存在
 *       （得用 {@code move}），模型经常记错</li>
 * </ol>
 *
 * <p><b>面试点：为什么"静默覆盖"是最危险的默认行为？</b>
 * 因为它把一次<b>破坏性操作</b>伪装成了<b>幂等操作</b>。
 * 重命名一个文件看起来无害，但如果目标位置恰好有个同名文件，
 * 结果就是"一个文件消失了，另一个文件的内容变了" ——
 * 而这两种后果都不会有任何提示。
 *
 * <p>这和 Day 6 的"多处匹配必须报错"是同一条原则：
 * <b>当存在歧义时，宁可失败得响亮，也不要替用户猜。</b>
 */
public final class MoveFileTool implements Tool {

    private final Workspace workspace;

    public MoveFileTool(Workspace workspace) {
        this.workspace = workspace;
    }

    @Override
    public String name() {
        return "move_file";
    }

    @Override
    public String description() {
        return """
                移动或重命名文件/目录。把 source 移到 destination。

                用于：重命名文件、调整目录结构、整理文件位置。

                重要：
                - 【默认拒绝覆盖】如果 destination 已存在，操作会失败并提示 ——
                  这是为了防止误删已有文件。确实要覆盖时，显式设置 overwrite=true。
                - 目标目录不存在时会自动创建。
                - 支持目录（连同其中所有内容一起移动）。
                - 单纯复制不删除请用 bash 的 copy/cp 命令，本工具是"移动"。

                删除文件请用 bash 工具（本工具集不提供删除，那是破坏性最强的操作）。""";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return JsonSchema.object()
                .string("source", "源路径（文件或目录）", true)
                .string("destination", "目标路径", true)
                .bool("overwrite", "目标已存在时是否覆盖，默认 false")
                .build();
    }

    /**
     * 有副作用 —— 而且移动是"删除 + 创建"的组合，比单纯的写入更危险。
     * <b>移动一个用户的文件，本质上等于删掉它并在别处重建。</b>
     */
    @Override
    public boolean isReadOnly() {
        return false;
    }

    /**
     * 上报源和目标<b>两个</b>路径。
     *
     * <p>移动是唯一同时触及两处的操作：<b>任何一端越界都值得用户知道</b> ——
     * "把项目里的文件挪到项目外"和"把外面的文件挪进来"是两种不同的意图，
     * 都必须让用户在审批时看得见。
     */
    @Override
    public List<String> targetPaths(Map<String, Object> arguments) {
        List<String> paths = new ArrayList<>(2);
        String source = JsonArgs.str(arguments, "source");
        String destination = JsonArgs.str(arguments, "destination");
        if (source != null && !source.isBlank()) {
            paths.add(source);
        }
        if (destination != null && !destination.isBlank()) {
            paths.add(destination);
        }
        return paths;
    }

    /** 权限确认界面的摘要：把"从哪到哪"和是否覆盖说清楚 */
    @Override
    public String describeAction(Map<String, Object> arguments) {
        String source = JsonArgs.str(arguments, "source");
        String destination = JsonArgs.str(arguments, "destination");
        boolean overwrite = JsonArgs.bool(arguments, "overwrite");

        StringBuilder sb = new StringBuilder();
        sb.append("移动 ").append(source).append("  →  ").append(destination);
        if (overwrite) {
            sb.append("\n【注意】已设置 overwrite=true，目标若存在会被覆盖");
        }
        return sb.toString();
    }

    @Override
    public ToolResult execute(Map<String, Object> arguments) throws IOException {
        String rawSource = JsonArgs.str(arguments, "source");
        String rawTarget = JsonArgs.str(arguments, "destination");
        boolean overwrite = JsonArgs.bool(arguments, "overwrite");

        if (rawSource == null || rawSource.isBlank()) {
            return ToolResult.error("缺少必需参数 source");
        }
        if (rawTarget == null || rawTarget.isBlank()) {
            return ToolResult.error("缺少必需参数 destination");
        }

        Path source = workspace.resolve(rawSource);
        Path target = workspace.resolve(rawTarget);

        if (!Files.exists(source)) {
            return ToolResult.error("源路径不存在：" + workspace.display(source));
        }
        if (source.equals(target)) {
            return ToolResult.error("源路径和目标路径相同，无需移动。");
        }
        // 把目录移进它自己的子目录里 —— 这个操作在文件系统层面是非法的，
        // 但不同平台的报错信息五花八门，不如提前拦下来给一句人话
        if (Files.isDirectory(source) && target.startsWith(source)) {
            return ToolResult.error("不能把目录移动到它自己的子目录里："
                    + workspace.display(source) + " → " + workspace.display(target));
        }

        boolean targetExists = Files.exists(target);

        // 【保护一】源是文件、目标是已存在的目录 —— 这是<b>语义歧义</b>，不是覆盖风险。
        //
        // shell 的 mv 在这种情况下会"移进那个目录"，但那个行为要靠拼路径才能确定
        // 最终位置，而且目标目录里若已有同名文件就会静默覆盖。
        // 直接拒绝，要求把完整目标路径写清楚。
        //
        // 注意这一条必须排在下面的"目标已存在"之前 ——
        // 否则目录存在会先触发覆盖提示，用户看到的是"要覆盖 dest 吗？"，
        // 而他真正想表达的是"移进 dest"。**报错说错原因，比不报错还糟。**
        if (Files.isDirectory(target) && !Files.isDirectory(source)) {
            return ToolResult.error("目标是已存在的目录：" + workspace.display(target)
                    + "\n请写出完整的目标文件路径（例如 " + workspace.display(target)
                    + "/" + source.getFileName() + "），避免歧义。");
        }

        // 【保护二】目标已存在时默认拒绝，而不是静默覆盖
        if (targetExists && !overwrite) {
            return ToolResult.error("目标已存在：" + workspace.display(target) + "\n\n"
                    + "为防止误删已有内容，本工具默认不覆盖。请确认后二选一：\n"
                    + "1. 改用别的目标路径（推荐先确认目标的现有内容）\n"
                    + "2. 确实要覆盖时，设置 overwrite=true");
        }

        long sizeBytes = Files.isRegularFile(source) ? Files.size(source) : -1;

        Path parent = target.getParent();
        if (parent != null && !Files.exists(parent)) {
            Files.createDirectories(parent);
        }

        try {
            if (overwrite) {
                Files.move(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.move(source, target);
            }
        } catch (IOException e) {
            // 跨文件系统移动（比如从 C: 到 D:）在有些平台上会直接抛异常。
            // Files.move 在多数情况下会自动降级为"复制 + 删除"，
            // 但遇到它处理不了的情况（权限、目标被占用），给一句人能读懂的话
            return ToolResult.error("移动失败：" + e.getMessage()
                    + "\n提示：如果源和目标不在同一个磁盘分区，"
                    + "可以先用 bash 复制再删除。");
        }

        return ToolResult.ok(describe(workspace, source, target, targetExists, sizeBytes));
    }

    private static String describe(Workspace workspace, Path source, Path target,
                                   boolean targetExisted, long sizeBytes) {
        StringBuilder sb = new StringBuilder();
        sb.append("已移动 ").append(workspace.display(source))
                .append("  →  ").append(workspace.display(target));

        if (targetExisted) {
            sb.append("\n（覆盖了原有的同名目标）");
        }
        if (sizeBytes >= 0) {
            sb.append("\n文件大小 ").append(FileSupport.humanSize(sizeBytes)).append("。");
        } else {
            sb.append("\n（移动的是目录）");
        }

        // 两端任一出界都要提示 —— 跨边界的移动尤其值得注意，
        // 因为用户可能没意识到 Agent 把文件挪到项目外面去了
        if (workspace.isOutside(source) || workspace.isOutside(target)) {
            sb.append("\n注意：源或目标在工作目录之外。");
        }
        return sb.toString();
    }

}
