package com.clicoding.cli;

import com.clicoding.agent.CompactResult;
import com.clicoding.agent.Conversation;
import com.clicoding.agent.ModelLimits;
import com.clicoding.agent.TokenEstimator;
import com.clicoding.cli.command.CommandRegistry;
import com.clicoding.llm.ToolCall;
import com.clicoding.prompt.SystemPrompt;
import com.clicoding.session.SessionInfo;
import com.clicoding.skill.Skill;
import com.clicoding.skill.SkillStore;
import com.clicoding.tool.Tool;
import com.clicoding.tool.ToolResult;

import java.io.PrintWriter;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.IntSupplier;

/**
 * 终端输出封装。
 *
 * <p><b>为什么不让各处直接 System.out.println？</b>
 * <ul>
 *   <li>颜色/前缀/换行规则散落各处，想统一调整要改几十处（散弹式修改）</li>
 *   <li>无法统一关闭颜色（管道重定向到文件时不想要 ANSI 转义码）</li>
 *   <li>编码问题集中处理：这里统一用 JLine 提供的 writer，它会按终端编码输出，
 *       避免 Windows 下中文乱码</li>
 * </ul>
 *
 * <p><b>ANSI 转义序列</b>以 ESC 字符（\u001B，即十进制的 27）开头，形如 {@code ESC[31m}。
 * 终端看到它不会打印，而是切换当前文字颜色，直到遇到 {@code ESC[0m} 复位。
 * Windows Terminal、VSCode 终端、Git Bash、iTerm 都支持。
 */
public final class Output {

    private static final String ESC = "\u001B[";
    private static final String RESET = ESC + "0m";
    private static final String BOLD = ESC + "1m";
    private static final String DIM = ESC + "2m";
    private static final String RED = ESC + "31m";
    private static final String GREEN = ESC + "32m";
    private static final String YELLOW = ESC + "33m";
    private static final String CYAN = ESC + "36m";
    private static final String GRAY = ESC + "90m";

    /**
     * 橙色 —— 警告与"待决"专用。
     *
     * <p><b>为什么用 256 色而不是 {@code 33m}（黄）？</b>
     * 黄色在浅色终端上几乎不可见，而且它已经被 {@code /context} 的占用条
     * 拿去当"中档阈值"用了 —— 一个色值表达两种语义，读的人会混。
     * 橙色专门留给"需要人注意 / 需要人决定"，语义就是单一的。
     *
     * <p>{@code 38;5;208} 是标准 SGR，不支持的老终端会退化成近似色而不是乱码；
     * {@link #ANSI_PATTERN} 也能正常剥离它（它由数字和分号组成）。
     */
    private static final String ORANGE = ESC + "38;5;173m";

    /** 匹配 ANSI 转义序列，用于在禁用颜色时剥离 */
    private static final String ANSI_PATTERN = "\u001B\\[[;\\d]*m";

    /** 工具结果预览的行数上限。预览是给人看的，给模型的永远是完整内容 */
    private static final int RESULT_PREVIEW_LINES = 4;

    /**
     * 非文件内容类结果的展示行数上限（Day 13 加的）。
     *
     * <p>此前这个分支是"有多少行打多少行"。它在工具的产出都很短时没问题，
     * 但 Day 13 出现了<b>子 Agent 报告</b>这种动辄几千字的输出 ——
     * 一次 task 调用就能把用户前面几屏的内容全部顶走。
     *
     * <p>注意<b>截断的只是展示</b>：模型拿到的永远是完整内容。
     * 这条边界在这个类里反复出现（见 {@link #toolResult} 的说明）——
     * <b>屏幕是给人扫的，上下文是给模型读的，两者的容量差着几个数量级，
     * 用同一份数据就该用两种呈现策略。</b>
     */
    private static final int RESULT_REPORT_LINES = 5;


    /** 单行参数展示的最大宽度，超出的部分缩略 */
    private static final int MAX_ARG_DISPLAY = 60;

    /** 会话列表里的时间格式。带上系统时区，显示的是用户本地时间 */
    private static final DateTimeFormatter SESSION_TIME =
            DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private final PrintWriter writer;
    private final boolean colorEnabled;

    /**
     * 终端宽度的<b>现取</b>来源。
     *
     * <p>不构造时快照：用户拖着窗口改大小之后，卡片宽度要跟着变 ——
     * 快照会让框要么撑出屏幕、要么缩在角落里。用 {@link java.util.function.IntSupplier}
     * 每次画卡片时现取，拿到多少算多少。
     */
    private final IntSupplier widthSupplier;

    /**
     * 流式输出用：标记当前是否处于"行首"。
     *
     * <p>因为增量片段是任意切分的，一个 chunk 可能以 {@code \n} 结尾，
     * 下一个 chunk 才是新行的开头。必须跨 chunk 记住这个状态，
     * 才能在每行行首正确补上 首行角色标记与续行缩进。
     *
     * <p>注意：这让 {@code Output} 变成了<b>有状态</b>的对象。
     * 单线程使用没问题，Day 13 引入并发输出时需要重新考虑。
     */
    private boolean atLineStart = true;
    private boolean assistantVisible;
    private boolean assistantFirstLine = true;
    // 一批只读调用会先全部上报、再按序返回，队列保证标题与结果对应。
    private final Deque<String> pendingTools = new ArrayDeque<>();
    private final Deque<ToolDisplay> toolHistory = new ArrayDeque<>();
    private int nextToolId = 1;

    /** 仅存最近 20 个已完成结果，避免展示层变成无限增长的第二份会话。 */
    private record ToolDisplay(int id, String title, ToolResult result) { }


    /**
     * 输出的互斥锁 —— <b>所有对 {@code writer} 和 {@code atLineStart} 的访问都在它里面</b>
     * （第六轮审查 R6-P1-1）。
     *
     * <p><b>为什么 Day 13 之后必须加锁？</b> 因为输出不再只来自一个线程：
     * <ul>
     *   <li>主线程：打印模型回复、工具调用、工具结果</li>
     *   <li><b>子 Agent 的虚拟线程</b>：打印自己的进度（Day 13 新增）</li>
     * </ul>
     *
     * <p>没有锁的话有两处会坏：
     * <ol>
     *   <li>{@code atLineStart} 是<b>跨调用</b>的状态（流式输出的一个 chunk 可能
     *       以换行结尾、下一个 chunk 才是新行开头）。两个线程交替读写它，
     *       行首的 {@code │ } 前缀就会出现在错误的位置</li>
     *   <li>{@code PrintWriter} 本身同步单个方法调用，但
     *       <b>"拼一个完整行"和"写出去"是两步</b> —— 它不保证这两步之间不被打断</li>
     * </ol>
     *
     * <p><b>锁的粒度是"一次完整的打印"</b>，而不是单个字符：
     * 代价是终端慢的时候其他线程要等 —— 但它们本来也只能往同一个终端写，
     * 排队是应该的。
     */
    private final Object outputLock = new Object();

    public Output(PrintWriter writer, boolean colorEnabled) {
        this(writer, colorEnabled, () -> 80);
    }

    /**
     * @param widthSupplier 终端可见列数的现取来源（卡片折行与围框用）
     */
    public Output(PrintWriter writer, boolean colorEnabled, IntSupplier widthSupplier) {
        this.writer = writer;
        this.colorEnabled = colorEnabled;
        this.widthSupplier = widthSupplier == null ? () -> 80 : widthSupplier;
    }

    // ------------------------------------------------------------------
    // 语义化输出方法：调用方表达"这是什么类型的消息"，而不是"用什么颜色"。
    // 好处是将来想改配色方案，只动这个类。
    // ------------------------------------------------------------------

    /**
     * 启动横幅。
     *
     * <p>展示工具数、轮数上限和<b>权限模式</b> ——
     * 这三样共同定义了"Agent 能做什么、能做到什么程度"，
     * 用户应该在第一时间看到，而不是等到某次操作被拒绝了才发现。
     */
    public void banner(String provider, String model, int toolCount, int maxRounds,
                       String permissionMode) {
        List<String> body = new ArrayList<>();
        int width = Math.max(12, Math.min(78, currentWidth() - 2));
        for (String line : List.of("CliCoding  /  编程工作台", model + " · " + provider,
                Path.of("").toAbsolutePath().normalize().toString(),
                toolCount + " 个工具 · 最多 " + maxRounds + " 轮 · " + permissionMode)) {
            body.addAll(Box.wrap(line, Math.max(1, width - 6)));
        }
        blank();
        printBlock(Box.frame(body, "", width));
        print(GRAY + "  /help 命令   /details 工具详情   Ctrl+D 退出" + RESET);
        if ("auto".equals(permissionMode)) {
            warn("auto 模式已启用，写入与命令执行将自动放行");
        }
        blank();
    }

    private static String describePermission(String mode) {
        return switch (mode) {
            case "auto" -> "（全部放行 —— 请确认环境可信）";
            case "read-only" -> "（只读，不会修改任何东西）";
            default -> "（写操作会先问你）";
        };
    }

    /**
     * Agent 循环的轮次分隔。
     *
     * <p>为什么要把内部轮次显示给用户？因为一次提问可能触发十几次工具调用，
     * 不显示进度的话，用户面对刷屏的输出会失去方向感 ——
     * <b>看不出 Agent 是在推进还是卡住了</b>。
     * 这行分隔符是"我还在干活"的最小信号。
     */
    public void round(int current, int max) {
        print(ORANGE + "✻ " + RESET + GRAY + "正在思考 · " + current + "/" + max + RESET);
    }

    /**
     * 一次性输出整段助手回复（非流式路径）。
     *
     * <p>复用流式的三个方法，保证两条路径的渲染效果完全一致 ——
     * 否则将来改样式要改两处，迟早不一致。
     */
    public void assistant(String text) {
        assistantStart();
        assistantChunk(text);
        assistantEnd();
    }

    /** 流式回复开始：换行留出间距，重置行首状态 */
    public void assistantStart() {
        synchronized (outputLock) {
            atLineStart = true;
            assistantVisible = false;
            assistantFirstLine = true;
        }
    }

    /**
     * 收到一段增量文本并立即显示。
     *
     * <p>这是"打字机效果"的实现：不缓冲、不等待，
     * 每收到一小段就 {@code flush()} 出去。
     *
     * <p>这里刻意用 {@link PrintWriter#print} 而不是 {@link #print}：
     * 后者会补换行并做 ANSI 剥离，而流式场景下转义序列是<b>跨片段</b>拼出来的，
     * 逐片段剥离会失效。所以颜色在这里手工处理。
     */
    public void assistantChunk(String delta) {
        if (delta == null || delta.isEmpty()) return;
        synchronized (outputLock) {
            String text = safeText(delta);
            if (text.isEmpty()) return;
            if (!assistantVisible) {
                blankLocked();
                assistantVisible = true;
            }
            StringBuilder rendered = new StringBuilder(text.length() + 24);
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (atLineStart) {
                    rendered.append(assistantFirstLine
                            ? (colorEnabled ? ORANGE + "● " + RESET : "● ") : "  ");
                    assistantFirstLine = false;
                    atLineStart = false;
                }
                rendered.append(c);
                if (c == '\n') atLineStart = true;
            }
            writer.print(rendered);
            writer.flush();
        }
    }

    /** 流式回复结束：补上结尾换行 */
    public void assistantEnd() {
        synchronized (outputLock) {
            if (!atLineStart) writer.println();
            if (assistantVisible) blankLocked();
            atLineStart = true;
            assistantVisible = false;
            writer.flush();
        }
    }

    // ------------------------------------------------------------------
    // 工具调用展示
    //
    // 【设计原则】工具调用必须"可见"。
    // Agent 在没人看见的情况下执行命令、改文件，是无法接受的 ——
    // 用户既不知道它在干什么，也不知道出了问题时该怪谁。
    // 把它们打印出来，既是透明度，也是审计线索。
    // ------------------------------------------------------------------

    /**
     * 展示一次工具调用请求。
     *
     * <p>参数在一行内展示，长值做截断 —— 一个 base64 参数能把整个屏幕刷爆。
     */
    public void toolCall(ToolCall call, Map<String, Object> arguments) {
        synchronized (outputLock) {
            String title = toolTitle(call.name(), arguments);
            pendingTools.addLast(title);
            print(ORANGE + "● " + RESET + BOLD + title + RESET);
        }
    }

    /** 内容参数不放进调用标题，避免代码全文和任务提示挤占对话主线。 */
    private String toolTitle(String name, Map<String, Object> args) {
        String label = switch (name) {
            case "read_file" -> "Read";
            case "write_file" -> "Write";
            case "edit_file" -> "Edit";
            case "move_file" -> "Move";
            case "list_dir" -> "List";
            case "glob" -> "Glob";
            case "grep" -> "Search";
            case "bash" -> "Bash";
            case "task" -> "Agent";
            case "skill" -> "Skill";
            default -> name;
        };
        if (args == null || args.isEmpty()) return label;
        List<String> values = new ArrayList<>();
        for (String key : List.of("path", "command", "pattern", "source", "destination",
                "description", "name", "mode", "offset", "limit")) {
            if (args.containsKey(key)) values.add(key + ": " + String.valueOf(args.get(key)));
        }
        String detail = values.isEmpty() ? "" : "(" + String.join(" · ", values) + ")";
        return label + fit(detail, Math.max(8, currentWidth() - label.length() - 4));
    }

    /** 预览控制屏幕密度；编号关联 /details，模型仍收到原工具结果。 */
    public void toolResult(ToolResult result) {
        synchronized (outputLock) {
            String title = pendingTools.isEmpty() ? "Tool" : pendingTools.removeFirst();
            int id = nextToolId++;
            toolHistory.addLast(new ToolDisplay(id, title, result));
            if (toolHistory.size() > 20) toolHistory.removeFirst();
            String[] lines = safeText(result.content()).stripTrailing().split("\n", -1);
            int limit = result.success() ? RESULT_PREVIEW_LINES : RESULT_REPORT_LINES;
            String timing = result.elapsedMillis() <= 0 ? ""
                    : result.elapsedMillis() < 1000 ? " · " + result.elapsedMillis() + "ms"
                    : " · " + String.format("%.1fs", result.elapsedMillis() / 1000.0);
            print((result.success() ? GREEN : RED) + "  ⎿  "
                    + (result.success() ? "完成" : "失败") + RESET + GRAY
                    + " · #" + id + " " + title.split("\\(", 2)[0] + timing + RESET);
            for (int i = 0; i < Math.min(lines.length, limit); i++) {
                print((result.success() ? GRAY : RED) + "     "
                        + fit(lines[i].replace("\t", "  "), Math.max(4, currentWidth() - 6)) + RESET);
            }
            if (lines.length > limit) {
                print(GRAY + "     … 其余 " + (lines.length - limit)
                        + " 行 · /details " + id + RESET);
            }
            printNote(result.note());
        }
    }

    /** 展开最近结果，不重新执行工具；界面折叠不影响回传给模型的数据。 */
    public void toolDetails(String argument) {
        synchronized (outputLock) {
            ToolDisplay selected = toolHistory.peekLast();
            if (argument != null && !argument.isBlank()) {
                try {
                    int id = Integer.parseInt(argument.trim());
                    selected = toolHistory.stream().filter(t -> t.id() == id).findFirst().orElse(null);
                } catch (NumberFormatException e) {
                    warn("用法：/details [编号]，例如 /details 3");
                    return;
                }
            }
            if (selected == null) {
                info("没有对应的工具结果；仅保留最近 20 项，/details 查看最近一项");
                return;
            }
            blankLocked();
            print(BOLD + "  #" + selected.id() + " " + selected.title() + RESET);
            for (String line : safeText(selected.result().content()).split("\n", -1)) {
                for (String wrapped : Box.wrap(line.replace("\t", "    "), Math.max(1, currentWidth() - 4))) {
                    print("  " + wrapped);
                }
            }
            String note = selected.result().note();
            if (note != null && !note.isBlank()) {
                for (String line : Box.wrap(safeText(note).replace("\t", "    "),
                        Math.max(1, currentWidth() - 4))) print(GRAY + "  " + line + RESET);
            }
            blankLocked();
        }
    }

    /** 清空界面缓存，防止切换会话后展开上一个会话的内容。编号不重复使用。 */
    public void clearToolHistory() {
        synchronized (outputLock) {
            pendingTools.clear();
            toolHistory.clear();
        }
    }

    /**
     * 展示工具附注 —— 一行给用户看的元信息，正文之前。
     *
     * <p>首行用 {@code ⤷} 起头（区别于结果的 {@code ✓} / {@code ✗}），
     * 后续行缩进对齐。这个符号是刻意的：它表示"这是过程的一部分"，
     * 而不是一个结论 —— 子 Agent 的统计数字不该看起来像工具的执行结果。
     *
     * <p>{@code null} 和空白都直接跳过，所以绝大多数工具（没有附注）
     * 的输出与 Day 13 之前完全一致。
     */
    private void printNote(String note) {
        if (note == null || note.isBlank()) return;
        String[] lines = safeText(note).split("\n", -1);
        for (int i = 0; i < Math.min(3, lines.length); i++) {
            print(GRAY + "     ↳ " + fit(lines[i], Math.max(4, currentWidth() - 8)) + RESET);
        }
        if (lines.length > 3) print(GRAY + "     … 完整附注见 /details" + RESET);
    }

    /**
     * 子 Agent 的进度行（Day 13，第六轮审查 R6-P3-3）。
     *
     * <p>解决的问题：子 Agent 的过程不显示在终端上（并发时会交错），
     * 于是长任务里用户面对一段<b>完全静止</b>的等待 —— 而他会把静止
     * 理解成"卡死了"，然后按 Ctrl+C。
     *
     * <p>这一行的作用**不是汇报细节**，而是给出"还在动"的最小信号。
     * 所以它只有四个数字：跑了几轮、调了多少次工具、花了多久、以及<b>是哪个任务</b>。
     *
     * <p>{@code label} 在只有一子 Agent 时是多余的，但在两个并行时是
     * <b>唯一的对应依据</b> —— 没有它，两行进度看起来就像同一个任务在跳变。
     *
     * <p>用 {@code ⋯} 而不是 {@code ✓}/{@code ✗}/{@code ⤷}：
     * 那几个符号都表示"某事已经发生"，而这一行说的是"还在进行中"。
     */
    public void subAgentProgress(String label, int rounds, int toolCalls, long elapsedMillis) {
        print(GRAY + "  ⋯ 子 Agent 运行中  ·  " + abbreviate(label)
                + "  ·  " + rounds + " 轮 · " + toolCalls + " 次工具调用 · "
                + String.format("%.1fs", elapsedMillis / 1000.0) + RESET);
    }

    /**
     * 权限确认提示。
     *
     * <p><b>这里的设计要点是"把判断依据完整呈现"</b>：
     * 用户要决定"允不允许"，就必须看到<b>具体要执行什么</b>——
     * 所以 {@code actionSummary} 是主体，工具名只是个标签。
     *
     * <p>不要试图在这里做"风险评级"然后只显示一个红黄绿。
     * 那种抽象会让用户失去判断依据，而人比任何启发式规则都更懂
     * "这条命令在我这台机器上意味着什么"。
     */
    public void permissionRequest(String toolName, String actionSummary) {
        int width = Math.max(12, Math.min(88, currentWidth() - 2));
        int inner = Math.max(1, width - 6);
        List<String> body = new ArrayList<>();
        body.addAll(Box.wrap("需要授权 · " + safeText(toolName), inner));
        body.add("");
        body.addAll(Box.wrap(safeText(actionSummary).replace("\t", "    "), inner));
        body.add("");
        for (String option : List.of("1. 允许这一次  [y]",
                "2. 本次会话允许此工具  [a]（含子 Agent）",
                "3. 拒绝  [n / Enter]", "输入编号后回车；Ctrl+C 取消")) {
            body.addAll(Box.wrap(option, inner));
        }
        blank();
        printBlock(Box.frame(body, "", width));
    }

    private int currentWidth() {
        try {
            int w = widthSupplier.getAsInt();
            return w > 0 ? w : 80;
        } catch (RuntimeException e) {
            return 80;
        }
    }

    /**
     * 一次锁内打完整块 —— 防止子 Agent 的进度行插进卡片中缝。
     *
     * <p>{@link #print} 是"一行一锁"，对单行输出足够；但卡片是十几行的一个整体，
     * 被别的线程插进中间就散架了。持锁时长也就十几次 {@code println}，可接受。
     */
    private void printBlock(List<String> lines) {
        synchronized (outputLock) {
            if (!atLineStart) {
                writer.println();
            }
            for (String line : lines) {
                String rounded = line.replace('┌', '╭').replace('┐', '╮')
                        .replace('└', '╰').replace('┘', '╯');
                writer.println(colorEnabled ? paintFrame(rounded) : stripAnsi(rounded));
            }
            writer.flush();
            atLineStart = true;
        }
    }

    /**
     * 给框线字符上橙色，内容保持原色。
     *
     * <p>只认 {@link Box} 用的那几个几何字符，不碰正文里的同名字符 ——
     * 正文可能是用户路径里的 {@code │}，染色了反而误导。
     */
    private static String paintFrame(String line) {
        if (line.isEmpty()) {
            return line;
        }
        StringBuilder sb = new StringBuilder(line.length() + 16);
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            // 只有边框位（首尾或整行横线）需要上色，这里按"字符本身"粗判：
            // 框线字符是 Box 的专用字形，正文几乎不会出现，染错了也无害
            if (c == '╭' || c == '╮' || c == '╰' || c == '╯' || c == '─' || c == '│') {
                sb.append(ORANGE).append(c).append(RESET);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 提示符串：从 Repl 收编到这里。
    //
    // 【为什么】Repl 里原本硬编码 ANSI，绕过了 colorEnabled ——
    // NO_COLOR / 重定向时其它输出都干净了，只有提示符还在漏色码。
    // 颜色规则要单一出口，提示符也不例外。
    // ------------------------------------------------------------------

    /** 主输入提示符（{@code 你 › }）。JLine 的 readLine 用它 */
    public String inputPrompt() {
        return colorEnabled ? ORANGE + BOLD + "❯ " + RESET : "❯ ";
    }

    /** 每次输入前现取宽度，适应窗口大小变化，不使用清屏重绘破坏滚动历史。 */
    public void inputArea(String model, String mode) {
        blank();
        print(GRAY + "─".repeat(Math.max(1, currentWidth() - 1)) + RESET);
        print(GRAY + "  " + fit(model + " · " + mode + " · /help · /details",
                Math.max(1, currentWidth() - 3)) + RESET);
    }

    /**
     * 权限确认的选项行。
     *
     * <p>文案一字不动 —— {@code [回车/n] 拒绝} 是 R2-P2-2 的修复成果
     * （默认值必须写在界面上），措辞被测试与文档共同引用。
     */
    public String permissionChoicePrompt() {
        return colorEnabled ? ORANGE + "  选择 [默认 3] ❯ " + RESET : "  选择 [默认 3] ❯ ";
    }

    /** 挑历史会话时的提示行 */
    public String resumeChoicePrompt() {
        return colorEnabled
                ? "  选择要恢复的会话" + GRAY + " [回车取消]" + RESET + " › "
                : "  选择要恢复的会话 [回车取消] › ";
    }

    /** 当前权限状态（/permissions 命令） */
    public void permissions(String modeName, Collection<String> sessionAllowed, int toolCount) {
        blank();
        print(BOLD + "  权限设置" + RESET);
        print("  模式        " + CYAN + modeName + RESET);
        print("              " + GRAY + describePermission(modeName) + RESET);
        print("  已注册工具  " + toolCount + " 个");

        if (sessionAllowed.isEmpty()) {
            print("  会话授权    " + GRAY + "（无）" + RESET);
        } else {
            print("  会话授权    " + ORANGE + String.join(", ", sessionAllowed)
                    + RESET + GRAY + "  ← 本次会话内这些工具不再询问" + RESET);
        }

        blank();
        print(GRAY + "  切换模式：/permissions ask|auto|read-only（切到 auto 需追加 --yes，"
                + "或启动时 --permission=…）" + RESET);
        blank();
    }

    /**
     * 切到 auto 的风险卡 —— 两步确认的第一步（{@code /permissions auto} 未带 --yes）。
     *
     * <p>为什么不用交互式 y/N？命令对象不该读终端（同 SessionsCommand 取舍）。
     * 用"打风险卡 + 告知确认命令"的两步式，命令保持无状态、可单测。
     */
    public void permissionSwitchRisk(String targetName) {
        blank();
        print(ORANGE + "  ⚠ 即将切换到 " + targetName + " 模式" + RESET);
        print("    " + ORANGE + "该模式会跳过所有权限确认，包括写文件、执行命令、"
                + "子 Agent 操作" + RESET);
        print("    " + ORANGE + "只适合在可信/可丢弃的环境中使用" + RESET);
        blank();
        print("  确认请执行：" + BOLD + "/permissions " + targetName + " --yes" + RESET);
        print(GRAY + "  当前模式未改变" + RESET);
        blank();
    }

    /**
     * 模式切换确认 —— from → to + 新模式说明 +（如有）被清空的会话授权。
     *
     * <p>清空授权必须告知 —— 静默丢弃用户按过 {@code a} 的授权，
     * 等于悄悄改了他的安全预期。
     */
    public void permissionModeChanged(String fromName, String toName,
                                       Collection<String> clearedGrants) {
        blank();
        print("  权限模式  " + GRAY + fromName + RESET + GRAY + " → " + RESET
                + CYAN + toName + RESET + describePermission(toName));
        if ("auto".equals(toName)) {
            print("  " + ORANGE + "⚠ 全部放行已生效（含子 Agent），用完建议 /permissions ask 切回"
                    + RESET);
        }
        if (!clearedGrants.isEmpty()) {
            print("  " + GRAY + "已清空 " + clearedGrants.size() + " 项会话授权（"
                    + String.join(", ", clearedGrants) + "）—— 切换模式会重置授权，"
                    + "之后可重新按需授权" + RESET);
        }
        blank();
    }

    // ------------------------------------------------------------------
    // 会话历史（Day 10）
    // ------------------------------------------------------------------

    /**
     * 历史会话列表（{@code /sessions} 命令）。
     *
     * <p><b>每条会话占两行</b>，而不是挤成一行。理由是列表要同时承载
     * "什么时候"（帮你按时间回忆）和"聊了什么"（帮你按内容认出它）——
     * 这两样都是选会话时真正会用到的线索，砍掉哪个都会让用户多点几次。
     * 一行塞不下，就老老实实占两行。
     *
     * <p>序号是<b>当场生成的</b>：用户看到的是最新一次列出的顺序，
     * 输入序号时不需要记住 id。id 太长（{@code 20260922-143012-a1b2}），
     * 让人手打一遍是不合理的负担 —— 它主要给脚本和 {@code --resume=} 用。
     */
    public void sessions(List<SessionInfo> sessions, Path dir) {
        blank();
        if (sessions.isEmpty()) {
            print(BOLD + "  历史会话" + RESET);
            print(GRAY + "  本项目没有可恢复的历史会话。" + RESET);
            blank();
            return;
        }

        print(BOLD + "  历史会话" + RESET + GRAY + "  ·  共 " + sessions.size() + " 个" + RESET);
        print(GRAY + "  " + dir + RESET);
        blank();

        int index = 1;
        for (SessionInfo s : sessions) {
            String time = SESSION_TIME.format(s.startedAt());
            String count = String.format("%2d 条", s.messageCount());
            String model = s.model() == null ? "未知模型" : s.model();

            StringBuilder head = new StringBuilder();
            head.append("  ").append(CYAN).append(index).append(")").append(RESET)
                    .append("  ").append(GRAY).append(time).append(RESET)
                    .append("  ").append(count);

            if (s.unfinished()) {
                // 上一次没正常结束 —— 值得标出来。它解释了"为什么这段历史看着戛然而止"，
                // 否则用户会以为是程序丢了数据
                head.append("  ").append(ORANGE).append("中断").append(RESET);
            } else {
                head.append("      ");
            }
            head.append("  ").append(GRAY).append(abbreviate(model)).append(RESET);

            print(head.toString());
            print("      " + (s.preview() == null
                    ? GRAY + "（没有用户消息）" + RESET
                    : s.preview()));

            for (String problem : s.problems()) {
                print("      " + ORANGE + "! " + problem + RESET);
            }
            index++;
        }

        blank();
        print(GRAY + "  恢复：" + RESET + CYAN + "/resume <序号>" + RESET
                + GRAY + "，或启动时 " + RESET + CYAN + "clicoding --resume=<id>" + RESET);
        blank();
    }

    /** 会话已恢复 */
    public void sessionResumed(String fromId, String newId, int messageCount) {
        blank();
        print(GREEN + "  ✓ 已恢复会话" + RESET + GRAY + "  " + fromId + RESET);
        print(GRAY + "  载入 " + messageCount + " 条历史消息，本次记录在新的文件里："
                + newId + RESET);
        print(GRAY + "  继续提问即可，新内容会接着往后记。" + RESET);
        blank();
    }

    /**
     * {@code /sessions --clean} 的展示（Day 15）。
     *
     * <p>预览和结果共用一个方法：两种模式下用户看的都是同一批会话的清单，
     * 差别只在最后一行是"待确认"还是"已删除"。分成两个方法会让清单排版
     * 慢慢长歪 —— 而清理界面最要紧的恰恰是"我删的到底是什么"。
     *
     * <p>预览模式列出每一行（时间 / 条数 / 大小 / 预览），因为删除是不可逆动作，
     * 用户必须看清楚目标；确认模式不再重复清单（刚看过），只报结果。
     *
     * @param sessions 预览时是将被删除的清单；确认时是刚被删除的清单
     * @param bytes    预览时是预计释放；确认时是实际释放（含子 Agent 旁路记录）
     * @param preview  true = 只预览，false = 已删除
     */
    public void sessionCleanup(List<SessionInfo> sessions, long bytes, boolean preview) {
        blank();
        if (preview) {
            print(BOLD + "  待清理的历史会话" + RESET + GRAY + "  ·  共 "
                    + sessions.size() + " 个，约 " + humanSize(bytes) + RESET);
            blank();
            int index = 1;
            for (SessionInfo s : sessions) {
                String time = SESSION_TIME.format(s.startedAt());
                String model = s.model() == null ? "未知模型" : s.model();
                print("  " + CYAN + index + ")" + RESET
                        + "  " + GRAY + time + RESET
                        + "  " + String.format("%2d 条", s.messageCount())
                        + "  " + GRAY + humanSize(s.sizeBytes()) + RESET
                        + "  " + GRAY + abbreviate(model) + RESET);
                print("      " + (s.preview() == null
                        ? GRAY + "（没有用户消息）" + RESET
                        : s.preview()));
                index++;
            }
            blank();
            print(GRAY + "  当前会话不在清理范围内。确认删除以上 " + sessions.size()
                    + " 个会话：" + RESET + CYAN + "/sessions --clean --yes" + RESET);
            blank();
            return;
        }
        print(GREEN + "  ✓ 已删除 " + sessions.size() + " 个历史会话"
                + RESET + GRAY + "，释放 " + humanSize(bytes) + RESET);
        blank();
    }

    /** 体积给人看：B / KB / MB 三档就够，会话文件再大也到不了 GB */
    private static String humanSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format("%.1f KB", bytes / 1024.0);
        }
        return String.format("%.1f MB", bytes / (1024.0 * 1024));
    }

    /**
     * 一次上下文压缩的提示（Day 11）。
     *
     * <p><b>压缩必须可见。</b> 它是<b>有损</b>操作 —— 用户有权知道
     * "我的对话被动了、动了多少"。不说的话，一旦模型之后答得不对劲，
     * 他既不知道原因，也没法判断是不是该重开一段对话。
     *
     * <p>展示的重点是<b>省了多少</b>，而不是摘要内容本身 ——
     * 摘要可能很长，全打印出来会把屏幕刷满，而用户此刻关心的是
     * "还能不能接着聊"。
     */
    public void compact(CompactResult result) {
        blank();

        // 【摘要和瘦身要分开报】因为压缩的收益往往主要来自瘦身 ——
        // 一次 read_file 就是上万 token，而它周边那些对话加起来可能才几百。
        // 混成一句的话，用户会以为"省了 18K"全是摘要的功劳，
        // 下次想优化就不知道该往哪儿使劲。
        StringBuilder what = new StringBuilder();
        if (result.droppedCount() > 0) {
            what.append("较早的 ").append(result.droppedCount()).append(" 条消息已降级为摘要");
            if (result.trimmedCount() > 0) {
                what.append("，另有 ").append(result.trimmedCount()).append(" 条工具输出被瘦身");
            }
        } else {
            // 只瘦身、没丢消息 —— 这其实是个好结果：占用降下来了，
            // 而历史一条没少（原文换成"可重新获取的引用"，需要时重调工具即可）
            what.append(result.trimmedCount()).append(" 条工具输出已瘦身，历史一条没丢");
        }
        print(ORANGE + "  ⟳ 上下文已压缩" + RESET + GRAY + "  ·  " + what + RESET);

        print(GRAY + "    " + ModelLimits.format(result.tokensBefore())
                + " → " + ModelLimits.format(result.tokensAfter())
                + "  省下 " + ModelLimits.format(result.savedTokens())
                + "（原文仍在会话记录里，可用 /sessions 查看）" + RESET);

        // 降级要说出来。两种摘要的质量差距很明显，
        // 不说的话用户会以为"压缩后模型怎么变笨了"是我们没做好
        if (result.degraded()) {
            print(ORANGE + "    ! 模型摘要没能生成，本次用的是规则摘要（内容为流水账，细节请重新获取）"
                    + RESET);
        }
        blank();
    }

    /** 会话已保存（退出时） */
    public void sessionSaved(Path file, int messageCount) {
        print(GRAY + "· 本次会话已保存（" + messageCount + " 条消息）：" + file + RESET);
    }

    /** 会话持久化被关闭时的提示 */
    public void sessionDisabled() {
        print(GRAY + "· 会话记录已关闭（--no-session），本次对话不会写入磁盘" + RESET);
    }

    /** 已注册的工具清单（/tools 命令） */
    public void tools(Collection<Tool> tools) {
        blank();
        print(BOLD + "  已注册工具（" + tools.size() + "）" + RESET);
        for (Tool tool : tools) {
            // 只读工具用绿色标记 —— 这类工具不会修改任何东西，
            // 将来即使开了审批模式也不需要用户确认
            String mark = tool.isReadOnly() ? GREEN + " [只读]" + RESET : ORANGE + " [可写]" + RESET;
            print("  " + CYAN + tool.name() + RESET + mark);
            for (String line : tool.description().split("\n")) {
                if (!line.isBlank()) {
                    print(GRAY + "      " + line.strip() + RESET);
                }
            }
        }
        blank();
    }

    /** 长值缩略，避免一行撑爆终端宽度 */
    private static String abbreviate(String s) {
        String oneLine = s.replace("\n", "\\n");
        return oneLine.length() <= MAX_ARG_DISPLAY
                ? oneLine
                : oneLine.substring(0, MAX_ARG_DISPLAY) + "…";
    }

    /** 一般提示信息 */
    public void info(String text) {
        print(GRAY + "· " + text + RESET);
    }
    /** 参考资料逐行过滤控制字符并折行，避免记忆正文破坏终端展示。 */
    public void reference(String text) {
        synchronized (outputLock) {
            for (String line : Box.wrap(safeText(text).replace("\t", "    "), Math.max(1, currentWidth() - 4)))
                print("  " + line);
        }
    }

    /** 统一折行与过滤模型文本中的控制字符，整张进度卡片一次输出，保留终端滚动历史。 */
    public void workflow(com.clicoding.workflow.WorkflowRun run, boolean details, Path record) {
        synchronized (outputLock) {
            assistantEnd();
            int width = Math.max(12, Math.min(100, currentWidth() - 2));
            List<String> body = new ArrayList<>();
            for (String line : WorkflowView.lines(run, details, record))
                body.addAll(Box.wrap(safeText(line).replace("\t", "    "), width - 6));
            printBlock(Box.frame(body, "", width));
        }
    }

    /** 需要用户注意的警告 */
    public void warn(String text) {
        print(ORANGE + "! " + text + RESET);
    }

    /** 错误信息：多行逐行加前缀，保证每行都醒目 */
    public void error(String text) {
        for (String line : text.split("\n", -1)) {
            print(RED + "✗ " + line + RESET);
        }
    }

    /** 成功/完成提示 */
    public void success(String text) {
        print(GREEN + "✓ " + text + RESET);
    }

    /**
     * 本次提问的 token 用量与耗时统计。
     *
     * <p>注意参数是<b>增量</b>（本次提问新增的消耗）而不是绝对总量 ——
     * 因为一次 Agent 循环可能调用模型十几轮，每轮都有各自的用量。
     * 用户关心的是"我刚才这一问花了多少"，而不是进程启动至今的累计值。
     */
    public void usage(int promptTokens, int completionTokens, long elapsedMillis, Conversation conv) {
        print(GRAY + "  ✦ 本轮结束 · " + String.format("%.1fs", elapsedMillis / 1000.0)
                + " · ↑ " + ModelLimits.format(promptTokens) + " ↓ " + ModelLimits.format(completionTokens)
                + " tokens · 上下文 " + String.format("%.0f%%", conv.usageRatio() * 100) + RESET);
    }

    /**
     * 上下文占用详情（/context 命令）。
     *
     * <p>把"看不见的资源消耗"可视化，是 Agent 工具的基本素养 ——
     * 用户看不到上下文在涨，就不会理解为什么聊久了会变慢、变贵、变健忘。
     */
    public void context(Conversation conv, SystemPrompt prompt) {
        blank();
        print(BOLD + "  上下文状态" + RESET);

        // 系统提示词的构成（Day 12）。
        //
        // 【为什么要按层列出来】因为它每轮都要重发，是上下文开销的大头，
        // 而它又是"看不见"的 —— 用户只知道占了 1.2K，不知道该精简哪部分。
        // 分开列之后一眼就能看出"哦，是 CLAUDE.md 塞太多了"。
        // 可观测性是优化的前提：看不到构成，就无从下手。
        if (prompt != null && !prompt.layers().isEmpty()) {
            print("  系统提示词   ~" + ModelLimits.format(TokenEstimator.estimate(prompt.text()))
                    + " token  (" + prompt.chars() + " 字符)");
            for (SystemPrompt.Layer layer : prompt.layers()) {
                print(GRAY + "      " + layer.name() + "  " + layer.chars() + " 字符" + RESET);
            }
        }

        print("  长时参考     ~" + ModelLimits.format(conv.referenceContextTokens()) + " token  (" + conv.referenceContextChars() + " 字符)");
        print("  消息数       " + conv.messageCount() + " 条  (" + conv.turnCount() + " 轮对话)");

        double ratio = conv.usageRatio();
        print("  估算占用     ~" + ModelLimits.format(conv.estimatedTokens())
                + " / " + ModelLimits.format(conv.contextWindow())
                + "   " + ratioBar(ratio)
                + "  " + String.format("%.1f%%", ratio * 100));

        print("  本次累计     输入 " + ModelLimits.format(conv.totalPromptTokens())
                + "  ·  输出 " + ModelLimits.format(conv.totalCompletionTokens()));

        // 压缩过的话必须说明 —— 否则用户会觉得"消息数怎么比印象里少"
        if (conv.hasSummary()) {
            print("  已压缩       " + conv.summaryCount() + " 次"
                    + GRAY + "（更早的消息已降级为摘要，原文在会话记录里）" + RESET);
        }

        // 顺手做一次结构体检，把隐性问题显性化
        List<String> problems = conv.validate();
        if (problems.isEmpty()) {
            print(GREEN + "  ✓ 消息序列结构正常" + RESET);
        } else {
            for (String problem : problems) {
                print(ORANGE + "  ! " + problem + RESET);
            }
        }
        blank();
    }

    /**
     * 生成一个占用率进度条，并随占用率变色。
     *
     * <p>颜色阈值不是随手定的：60% 以下是舒适区，60~85% 该留意了，
     * 超过 85% 就离"请求被拒绝"很近了。
     */
    private String ratioBar(double ratio) {
        final int width = 20;
        int filled = (int) Math.round(Math.min(ratio, 1.0) * width);
        String color = ratio < 0.6 ? GREEN : (ratio < 0.85 ? YELLOW : RED);

        StringBuilder bar = new StringBuilder(width);
        for (int i = 0; i < width; i++) {
            bar.append(i < filled ? '█' : '░');
        }
        // 禁用颜色时不拼转义码，避免被 stripAnsi 误伤
        return colorEnabled ? color + bar + RESET : bar.toString();
    }

    /**
     * 命令帮助（Day 14：内容来自 {@code CommandRegistry}，不再硬编码）。
     *
     * <p>以前这里列着写死的十行命令 —— 加一条命令要记得来这改，
     * 忘了就出现"命令能用但帮助里没有"。现在遍历注册表生成：
     * <b>帮助和实现来自同一个对象，结构上不可能再不同步。</b>
     * 技能命令注册进同一张表后也自动出现在这里。
     *
     * <p>排版仍然归本类管（注册表只给数据）——
     * 和 ToolRegistry 只给工具数据、Output 负责画是同一条分工。
     */
    public void help(List<CommandRegistry.HelpLine> lines) {
        blank();
        print(BOLD + "  可用命令" + RESET);
        // 先算最长的用法串，让说明列对齐 —— 命令长度不一（/help vs /permissions），
        // 固定空格数会让说明列参差不齐
        int width = 0;
        for (CommandRegistry.HelpLine line : lines) {
            width = Math.max(width, line.usage().length());
        }
        for (CommandRegistry.HelpLine line : lines) {
            print("  " + CYAN + padRight(line.usage(), width) + RESET + "  " + line.description());
        }
        blank();
        print(GRAY + "  直接输入文字即可与模型对话");
        blank();
    }

    /** 右侧补空格到指定宽度（用于帮助页的两列对齐） */
    private static String padRight(String s, int width) {
        if (s.length() >= width) {
            return s;
        }
        return s + " ".repeat(width - s.length());
    }

    /**
     * 技能清单（{@code /skills} 命令）。
     *
     * <p>把<b>名字、描述、来源文件</b>一次亮出来：技能是"丢进目录就生效"的数据，
     * 用户很容易忘记自己挂了什么，或者疑惑"这个技能到底是项目级还是用户级"——
     * 来源路径直接印出来，这类问题当场自答。
     *
     * <p>收 {@link SkillStore} 而不是收两个 List：层级判断（用户级|项目级）
     * 需要知道这次扫描用的用户目录，那是 store 的内部事实，不该由调用方凑出来。
     */
    public void skills(SkillStore store) {
        List<Skill> skills = store.all();
        List<String> problems = store.problems();
        blank();
        if (skills.isEmpty()) {
            print(BOLD + "  技能" + RESET);
            print(GRAY + "  （无）把 Markdown 文件放进 .clicoding/skills/ 或 ~/.clicoding/skills/ 即可添加"
                    + RESET);
        } else {
            print(BOLD + "  技能（" + skills.size() + "）" + RESET);
            for (Skill skill : skills) {
                String level = store.isUserLevel(skill) ? "用户级" : "项目级";
                print("  " + CYAN + skill.commandName() + RESET + "  " + skill.description());
                print(GRAY + "      " + level + " · " + skill.source() + RESET);
            }
        }
        if (!problems.isEmpty()) {
            blank();
            for (String problem : problems) {
                print(ORANGE + "  ! " + problem + RESET);
            }
        }
        blank();
        print(GRAY + "  触发：" + RESET + CYAN + "/<技能名>" + RESET
                + GRAY + "（注入下一条消息），或让模型通过 skill 工具按需加载" + RESET);
        blank();
    }

    public void blank() {
        synchronized (outputLock) {
            blankLocked();
        }
    }

    // ------------------------------------------------------------------

    /**
     * 不加锁的空行 —— <b>只在已经持有 {@code outputLock} 的地方调用</b>。
     *
     * <p>拆出这个私有方法是必要的：{@link #print} 等方法在持锁状态下
     * 需要换行，如果它们再调一次带锁的 {@link #blank}，
     * Java 的 {@code synchronized} 是可重入的、不会死锁 ——
     * 但那意味着<b>锁的边界变得不清晰</b>，读代码的人得逐个去数
     * 哪一层加了锁、哪一层没加。
     *
     * <p>命名后缀 {@code Locked} 是个约定：<b>看到它就说明"调用方必须已经持锁"。</b>
     * 这种约定比注释可靠 —— 它出现在每一个调用点上，而不是只写在方法定义处。
     */
    private void blankLocked() {
        writer.println();
        writer.flush();
    }

    private void print(String line) {
        synchronized (outputLock) {
            writer.println(colorEnabled ? line : stripAnsi(line));
            writer.flush();
        }
    }

    /** 保留换行/制表符，移除终端控制序列及其它控制字符。 */
    private static String safeText(String value) {
        if (value == null) return "";
        return value.replaceAll("\\x1B\\[[0-?]*[ -/]*[@-~]", "")
                .replaceAll("[\\p{Cc}&&[^\\n\\t]]", "");
    }

    /** 按终端列数缩略，避免中文标题按 char 长度计算后撑出屏幕。 */
    private static String fit(String text, int width) {
        String plain = safeText(text).replace('\n', ' ').replace('\t', ' ');
        if (Box.displayWidth(plain) <= width) return plain;
        StringBuilder out = new StringBuilder();
        for (int cp : plain.codePoints().toArray()) {
            String next = new String(Character.toChars(cp));
            if (Box.displayWidth(out + next) > Math.max(0, width - 1)) break;
            out.append(next);
        }
        return out + "…";
    }

    /** 禁用颜色时去掉展示层自己的 SGR 颜色码。 */
    private static String stripAnsi(String s) {
        return s.replaceAll(ANSI_PATTERN, "");
    }
}
