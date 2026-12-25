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
 * edit_file —— 对文件做精确的字符串替换。
 *
 * <p><b>这是整个工具集里最能体现"防呆设计"的一个。</b>
 *
 * <p><b>为什么不让模型直接重写整个文件？</b>
 * 因为对大文件来说，那样有三个致命问题：
 * <ol>
 *   <li><b>贵</b>：改一行要重发整个文件（几千 token），edit 只传差异</li>
 *   <li><b>易错</b>：模型重写时可能"顺手"改动它没打算改的地方</li>
 *   <li><b>不可审计</b>：diff 里看不出哪一处是本次意图，哪一处是重写带来的漂移</li>
 * </ol>
 *
 * <p><b>核心机制：原文精确匹配 + 唯一性检查。</b>
 *
 * <p>做法是让模型提供"要被替换的原文"，我们去找。<b>关键在于找到之后怎么办</b>：
 * <pre>
 *   找到 0 处  → 报错，并给出诊断（为什么不匹配）
 *   找到 1 处  → 替换 ✅
 *   找到多份   → 【报错】，要求模型提供更多上下文
 * </pre>
 *
 * <p><b>为什么"找到多份"必须报错，而不能随便挑一个替换？</b>
 *
 * <p>假设模型想改方法 A 里的 {@code return null;}，但文件里 3 个方法都有这行。
 * 如果工具"聪明地"选了第一处，结果是<b>改错了地方，而且不报错</b> ——
 * 用户的代码被静默改坏，可能要过很久才发现。
 *
 * <p>这又是一条贯穿本项目的原则：<b>不确定的时候，宁可失败得响亮，
 * 也不要猜一个"看起来合理"的答案。</b>
 * （和 Day 3 的保守兜底、Day 4 的工具失败返回 error 是同一条原则。）
 *
 * <p>让模型多提供几行上下文以消除歧义，成本很低（多几十个 token）；
 * 而改错地方的成本，可能是一次难以复现的生产事故。
 */
public final class EditFileTool implements Tool {

    private final Workspace workspace;

    public EditFileTool(Workspace workspace) {
        this.workspace = workspace;
    }

    @Override
    public String name() {
        return "edit_file";
    }

    @Override
    public String description() {
        return """
                对已有文件做精确的字符串替换：把 old_string 替换成 new_string。

                要求 old_string 在文件中【唯一出现】，否则会报错 —— 这是为了防止改错位置。
                如果确实需要替换所有出现，把 replace_all 设为 true。

                old_string 必须与文件内容【完全一致】，包括缩进、空行和标点。
                正确做法：先用 read_file 读取文件，从返回内容中【原样复制】要修改的片段
                （注意去掉每行开头的行号和制表符，行号仅供你定位参考，不属于文件内容）。

                只改文件的一小部分时用本工具；要整体重写文件请用 write_file。""";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return JsonSchema.object()
                .string("path", "要修改的文件路径", true)
                .string("old_string", "要被替换的原文，必须与文件中已有的内容完全一致", true)
                .string("new_string", "替换后的新文本；传空字符串表示删除该片段", true)
                .bool("replace_all", "是否替换所有出现。默认 false —— 仅在 old_string 唯一出现时才替换")
                .build();
    }

    /** 有副作用 —— 权限系统会要求用户审批 */
    @Override
    public boolean isReadOnly() {
        return false;
    }

    /** 上报要修改的路径 */
    @Override
    public List<String> targetPaths(Map<String, Object> arguments) {
        String path = JsonArgs.str(arguments, "path");
        return path == null || path.isBlank() ? List.of() : List.of(path);
    }

    /**
     * 权限确认界面的摘要。
     *
     * <p>把"改了什么"摊开给用户看 —— 编辑是最需要人工复核的操作，
     * 因为它的意图（"改这一处"）和实际效果（"改动后的文件长什么样"）
     * 之间存在差距，而这个差距只有人看得出来。
     */
    @Override
    public String describeAction(Map<String, Object> arguments) {
        String rawPath = JsonArgs.str(arguments, "path");
        String oldString = JsonArgs.str(arguments, "old_string");
        String newString = JsonArgs.str(arguments, "new_string");
        if (rawPath == null || rawPath.isBlank()) {
            return "修改文件（路径缺失）";
        }

        long oldLines = oldString == null ? 0 : oldString.lines().count();
        long newLines = newString == null ? 0 : newString.lines().count();
        String action = newString == null || newString.isEmpty() ? "删除片段" : "替换片段";

        return "修改文件 " + rawPath + "：" + action
                + "（" + oldLines + " 行 → " + newLines + " 行）\n  "
                + firstLine(oldString) + "\n  ↓\n  " + firstLine(newString);
    }

    private static String firstLine(String text) {
        if (text == null || text.isEmpty()) {
            return "(空)";
        }
        String line = text.lines().findFirst().orElse("(空)").strip();
        return line.length() <= 80 ? line : line.substring(0, 80) + "…";
    }

    @Override
    public ToolResult execute(Map<String, Object> arguments) throws IOException {
        String rawPath = JsonArgs.str(arguments, "path");
        String oldString = JsonArgs.str(arguments, "old_string");
        String newString = JsonArgs.str(arguments, "new_string");
        boolean replaceAll = JsonArgs.bool(arguments, "replace_all");

        // ---- 参数校验 ----
        if (rawPath == null || rawPath.isBlank()) {
            return ToolResult.error("缺少必需参数 path");
        }
        if (oldString == null || oldString.isEmpty()) {
            return ToolResult.error("old_string 不能为空。"
                    + "如果要创建文件或整体重写，请使用 write_file。");
        }
        if (newString == null) {
            newString = "";
        }
        if (oldString.equals(newString)) {
            return ToolResult.error("old_string 与 new_string 相同，不需要修改。");
        }

        // ---- 文件检查 ----
        Path target = workspace.resolve(rawPath);
        if (!Files.exists(target)) {
            return ToolResult.error("文件不存在：" + workspace.display(target)
                    + "\n提示：创建新文件请用 write_file。");
        }
        if (Files.isDirectory(target)) {
            return ToolResult.error(workspace.display(target) + " 是一个目录，不是文件。");
        }
        if (FileSupport.looksBinary(target)) {
            return ToolResult.error(workspace.display(target)
                    + " 是二进制文件，无法做文本替换。");
        }

        String displayPath = workspace.display(target);

        // ---- 读取并归一化换行符 ----
        //
        // 必须归一化：Windows 上文件多是 CRLF，而模型产出的文本几乎总是 LF。
        // 直接拿 LF 的 old_string 去 CRLF 内容里找，永远找不到 ——
        // 而且报错只会说"找不到"，真正的原因完全看不出来。
        // 【P1 修复】用统一的读取入口，自动适配 UTF-8 / 系统本地编码（GBK 等）。
        // 之前硬编码 UTF-8，遇到 GBK 文件会抛 MalformedInputException，
        // 而模型看到的只是"工具执行异常：MalformedInputException" ——
        // 既不知道原因也不知道怎么绕
        String original = FileSupport.readText(target);
        String lineEnding = FileSupport.detectLineEnding(original);
        String content = FileSupport.normalizeToLf(original);
        String oldNormalized = FileSupport.normalizeToLf(oldString);
        String newNormalized = FileSupport.normalizeToLf(newString);

        // ---- 查找与唯一性检查 ----
        int occurrences = FileSupport.countOccurrences(content, oldNormalized);

        if (occurrences == 0) {
            return ToolResult.error(notFoundMessage(displayPath, content, oldNormalized));
        }
        if (occurrences > 1 && !replaceAll) {
            return ToolResult.error(ambiguousMessage(displayPath, occurrences, oldNormalized));
        }

        // ---- 执行替换 ----
        // 注意用 replace(CharSequence, CharSequence) 而不是 replaceAll(正则, 正则)：
        // 前者是字面量替换。要替换的文本里可能含 ( ) . * 等正则元字符，
        // 用正则版本会匹配错误甚至抛异常
        String replaced = replaceAll
                ? content.replace(oldNormalized, newNormalized)
                : replaceFirst(content, oldNormalized, newNormalized);

        // ---- 写回（恢复原换行符风格）----
        FileSupport.writeAtomically(target, FileSupport.toLineEnding(replaced, lineEnding));

        return ToolResult.ok(describe(displayPath, occurrences, replaceAll,
                oldNormalized, newNormalized, replaced, workspace.isOutside(target)));
    }

    // ------------------------------------------------------------------
    // 替换运算
    // ------------------------------------------------------------------

    /**
     * 只替换第一处出现。
     *
     * <p>JDK 没有提供"字面量替换首个"的方法 —— {@code String.replaceFirst}
     * 的参数是<b>正则表达式</b>。所以这里手写一个。
     */
    private static String replaceFirst(String text, String target, String replacement) {
        int index = text.indexOf(target);
        if (index < 0) {
            return text;
        }
        return text.substring(0, index) + replacement + text.substring(index + target.length());
    }

    // ------------------------------------------------------------------
    // 结果与诊断信息
    // ------------------------------------------------------------------

    private static String describe(String path, int occurrences, boolean replaceAll,
                                   String oldString, String newString, String replaced,
                                   boolean outside) {
        long oldLines = oldString.lines().count();
        long newLines = newString.isEmpty() ? 0 : newString.lines().count();

        StringBuilder sb = new StringBuilder();
        sb.append("已修改 ").append(path);
        if (occurrences > 1) {
            sb.append("（替换了 ").append(occurrences).append(" 处）");
        } else {
            sb.append("（").append(oldLines).append(" 行 → ").append(newLines).append(" 行）");
        }
        sb.append("\n文件现在共 ").append(replaced.lines().count()).append(" 行。");

        if (outside) {
            sb.append("\n注意：该路径在工作目录之外。");
        }
        return sb.toString();
    }

    /**
     * "找不到"的诊断信息。
     *
     * <p><b>为什么值得专门写这么一段？</b>
     * 因为"找不到要替换的文本"这句报错<b>本身没有任何行动指引</b> ——
     * 模型只能盲目重试，大概率还是失败，白白浪费好几轮。
     *
     * <p>而失败的常见原因其实就那么几种。把它们列出来，
     * 模型往往<b>一次就能改对</b>。这是"错误信息质量直接影响 Agent 效率"
     * 的一个具体体现 —— <b>好的错误信息是给模型的提示词。</b>
     *
     * <p>三种诊断按嫌疑从大到小排列：
     * <ol>
     *   <li><b>带了行号</b> —— 模型从 read_file 的输出里复制时忘了去掉。
     *       这是最常见的，因为我们的 read_file 确实返回了行号</li>
     *   <li><b>空白差异</b> —— 缩进用了空格而文件里是 Tab（或反过来）</li>
     *   <li><b>内容已变化</b> —— 文件被别的东西改过了</li>
     * </ol>
     */
    private static String notFoundMessage(String path, String content, String oldString) {
        StringBuilder sb = new StringBuilder();
        sb.append("在 ").append(path).append(" 中找不到要替换的文本。\n\n");

        // 诊断一：是不是把 read_file 的行号一起复制进来了？
        if (looksNumbered(oldString)) {
            sb.append("★ 最可能的原因：old_string 里带有行号前缀。\n");
            sb.append("   read_file 返回的行号只用于定位参考，不属于文件内容，请去掉每行开头的")
                    .append("\"数字 + 制表符\"后再试。\n");
            return sb.toString();
        }

        // 诊断二：忽略所有空白后能否匹配？
        String squeezedContent = content.replaceAll("\\s+", "");
        String squeezedOld = oldString.replaceAll("\\s+", "");
        if (!squeezedOld.isEmpty() && squeezedContent.contains(squeezedOld)) {
            sb.append("★ 最可能的原因：文本内容对得上，但【空白字符不一致】——\n");
            sb.append("   缩进用了空格而原文是 Tab（或反过来），或者空行数量不同。\n");
            sb.append("   建议：用 read_file 重新读取，从结果中精确复制。\n");
            return sb.toString();
        }

        // 诊断三：首行还在不在？用来区分"内容变了"和"完全找错文件"
        String firstLine = oldString.lines().findFirst().orElse("").strip();
        if (!firstLine.isEmpty() && content.contains(firstLine)) {
            sb.append("★ 最可能的原因：old_string 的首行能找到，但整体不匹配 ——\n");
            sb.append("   说明中间某几行与文件当前内容有出入，文件可能已被修改过。\n");
        } else {
            sb.append("★ 可能原因：文件内容已变化，或 old_string 与文件内容差异较大。\n");
        }
        sb.append("   建议：用 read_file 重新读取 ").append(path).append("，确认当前内容后再编辑。\n");
        return sb.toString();
    }

    /**
     * "找到多处"的诊断信息。
     *
     * <p>报错的同时必须给出<b>两条可行路径</b>，否则模型可能陷入
     * "反复重试同样的调用"（正好触发 Day 5 的循环检测）。
     */
    private static String ambiguousMessage(String path, int occurrences, String oldString) {
        long lines = oldString.lines().count();
        return "old_string 在 " + path + " 中出现了 " + occurrences
                + " 次，无法确定要修改哪一处。\n\n"
                + "两种解决方式（任选其一）：\n"
                + "1. 【推荐】扩大 old_string 的范围，把它前后的几行也包括进来，"
                + "让这段文本在整个文件中唯一。当前 old_string 有 " + lines + " 行。\n"
                + "2. 如果确实要替换全部 " + occurrences
                + " 处，把 replace_all 参数设为 true。";
    }

    /**
     * 判断文本是否像是"带行号的文件内容"。
     *
     * <p>特征：至少一行的开头是"数字 + 制表符"。这正是 read_file 的输出格式。
     */
    private static boolean looksNumbered(String text) {
        return text.lines()
                .filter(line -> !line.isBlank())
                .limit(3)
                .anyMatch(line -> line.matches("^\\s*\\d+\\t.*"));
    }

    // ------------------------------------------------------------------

}
