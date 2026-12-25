package com.clicoding.prompt;

import com.clicoding.tool.FileSupport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 项目指令的查找与加载（{@code CLAUDE.md}）。
 *
 * <h2>一、它解决什么问题</h2>
 *
 * <p>程序内置的系统提示词是<b>通用的</b>："你是一个编程助手，主动调用工具……"
 * 但每个项目都有自己的规矩：
 *
 * <pre>
 *   · 这个项目用 Maven 不用 Gradle
 *   · 测试必须跑 mvn test，不要用 IDE
 *   · src/legacy 目录是历史包袱，不要动
 *   · 提交信息用中文
 * </pre>
 *
 * <p>这些信息<b>只存在于人脑子里</b>。没有它，模型每次都要重新摸索，
 * 或者干脆做错 —— 而用户每次都要重新解释一遍。
 *
 * <p>{@code CLAUDE.md} 就是把这部分知识<b>固化到项目里</b>：
 * 它跟着代码一起进版本库，谁 clone 下来都能用，
 * 而且改了代码就能顺手改它。
 *
 * <h2>二、往哪里找：从工作目录一路向上</h2>
 *
 * <pre>
 *   ~/.clicoding/CLAUDE.md           ← 用户级：你个人的偏好（跨项目）
 *   F:\CLAUDE.md                     ← ？
 *   F:\JavaStudy\CLAUDE.md           ← ？
 *   F:\JavaStudy\CliCoding\CLAUDE.md ← 项目级：这个仓库的规矩
 *              ↑ 从最远的祖先往下排，越靠近工作目录的优先级越高
 * </pre>
 *
 * <p><b>为什么要向上找？</b> 因为用户不一定在项目根目录启动程序。
 * 如果只在当前目录找，那么 {@code cd src && clicoding} 就会丢掉项目指令 ——
 * 而那时用户多半正是想让 agent 处理 src 里的东西。
 *
 * <p><b>注意它没有边界</b>：会一路找到盘符根。放在 {@code C:\Users\}
 * 或盘根的 CLAUDE.md 会影响该盘下的所有项目。这是刻意的取舍
 * （通用性递减、具体性递增），但与"在 git 根停止"的主流做法不同 ——
 * 想要那个行为的话，把文件放在能覆盖到的最上层目录即可。
 *
 * <h2>三、大小限制与"谁先被牺牲"</h2>
 *
 * <p>{@code CLAUDE.md} 的内容会进 system prompt —— 而它<b>每一轮都要重发</b>。
 * 一个 10 万字的项目说明会让每次请求都白白多付几万 token。
 * 所以有两道限制：单文件 {@value #MAX_CHARS_PER_FILE} 字符，
 * 合计 {@value #MAX_TOTAL_CHARS} 字符。
 *
 * <p><b>【关键】预算不够时，从最具体的开始分配。</b>
 *
 * <p>遍历顺序是"通用 → 具体"，如果按这个顺序吃预算，
 * 那么<b>当上层把预算吃光时，最先被牺牲的恰好是项目级那份</b> ——
 * 而它才是最贴近当前场景、最该保住的。
 *
 * <p>这个错误很隐蔽：总量是对的、每份文件也都没问题，
 * 只是"留下来的"和"该留下来的"不是同一批。
 * <b>"总量对了"不等于"该在的都在"。</b>（第五轮审查的 P2-2）
 *
 * <p>被跳过的文件会记进 {@link Result#skipped()}，并在文本末尾说明 ——
 * 理由和截断一样：<b>信息不完整时，最危险的不是缺失本身，是缺失被当成了完整。</b>
 *
 * <h2>四、读不出来怎么办</h2>
 *
 * <p>静默跳过。<b>项目指令是锦上添花，不是启动前提</b> ——
 * 权限不足、编码异常、文件被占用，都不该让程序起不来。
 * 这和 Day 10 的会话持久化、Day 11 的压缩是同一条原则：
 * <b>附加能力出问题，降级；核心能力出问题，才失败。</b>
 */
public final class ProjectInstructions {

    /**
     * 文件名。
     *
     * <p>沿用 {@code CLAUDE.md} 这个名字，而不是自创一个 ——
     * 用户可能已经有一份现成的，直接就能用；
     * 而且这个生态里的约定已经被广泛理解，不需要额外学习。
     */
    public static final String FILE_NAME = "CLAUDE.md";

    /** 单个文件最多读这么多字符（约 4000 token） */
    private static final int MAX_CHARS_PER_FILE = 8_000;

    /** 所有文件合计最多这么多字符（约 8000 token） */
    private static final int MAX_TOTAL_CHARS = 16_000;

    /** 截断说明 —— 它的长度也要算进预算，否则"总量限制"是假的 */
    private static final String TRUNCATION_NOTE =
            "\n\n（此文件过长，已截断。如需完整内容请告诉用户。）";

    private ProjectInstructions() {
        // 工具类，禁止实例化
    }

    /** 用户级指令的默认位置：{@code ~/.clicoding/CLAUDE.md} */
    private static Path defaultUserFile() {
        return Path.of(System.getProperty("user.home"), ".clicoding", FILE_NAME);
    }

    /**
     * 加载适用于这个工作目录的全部项目指令。
     *
     * @param workspace 工作目录（通常是程序的启动目录）
     * @return 找到的指令；一个都没找到时 {@link Result#isEmpty()} 为 true
     */
    public static Result load(Path workspace) {
        return load(workspace, defaultUserFile());
    }

    /**
     * 把"用户级文件在哪"也做成参数的版本 —— <b>为了测试</b>。
     *
     * <p>否则每个测试都会去读开发者本机真实的 {@code ~/.clicoding/CLAUDE.md}：
     * 测试结果取决于"跑测试的人有没有写这个文件"，这显然不是我们想断言的。
     *
     * <p>（和 {@code ConfigLoader.merge} 把三个输入源做成参数、
     * {@code SessionStore.at} 把存储根做成参数，是同一个理由：
     * <b>不可控的外部依赖会让测试变成掷骰子。</b>）
     */
    static Result load(Path workspace, Path userFile) {
        Path root = workspace.toAbsolutePath().normalize();
        List<Candidate> candidates = collectCandidates(root, userFile);

        // 【从最具体的开始分配预算】
        //
        // 顺序是从后往前（候选列表是"通用 → 具体"），因为越具体的越该保住：
        // 通用的个人偏好丢了，模型只是不知道你的习惯；
        // 项目的关键规矩丢了，它会直接违反（"必须跑 mvn test"）。
        boolean[] loaded = new boolean[candidates.size()];
        int remaining = MAX_TOTAL_CHARS;
        for (int i = candidates.size() - 1; i >= 0; i--) {
            int need = candidates.get(i).budgetNeed();
            if (need <= remaining) {
                loaded[i] = true;
                remaining -= need;
            }
        }

        // 按"通用 → 具体"的顺序输出（分配顺序和呈现顺序是两件事）
        List<Source> sources = new ArrayList<>();
        List<Path> skipped = new ArrayList<>();
        StringBuilder text = new StringBuilder(2048);

        for (int i = 0; i < candidates.size(); i++) {
            Candidate candidate = candidates.get(i);
            if (loaded[i]) {
                append(text, sources, candidate);
            } else {
                skipped.add(candidate.file());
            }
        }

        if (!skipped.isEmpty()) {
            text.append("（因总量上限，另有 ").append(skipped.size()).append(" 份 ")
                    .append(FILE_NAME).append(" 未载入：")
                    .append(skipped.stream().map(Path::toString)
                            .collect(Collectors.joining("、")))
                    .append("）\n");
        }

        return new Result(List.copyOf(sources), text.toString().strip(), List.copyOf(skipped));
    }

    // ------------------------------------------------------------------

    /** 收集所有候选文件，顺序是"通用 → 具体" */
    private static List<Candidate> collectCandidates(Path root, Path userFile) {
        List<Candidate> candidates = new ArrayList<>();

        // ① 用户级：跨项目通用的个人偏好
        addCandidate(candidates, userFile, "用户级");

        // ② 项目级：从最远的祖先一路往下
        List<Path> chain = new ArrayList<>();
        for (Path dir = root; dir != null; dir = dir.getParent()) {
            chain.add(dir);
        }
        for (Path dir : chain.reversed()) {
            String kind = dir.equals(root) ? "项目级" : "上级目录";
            addCandidate(candidates, dir.resolve(FILE_NAME), kind);
        }
        return candidates;
    }

    private static void addCandidate(List<Candidate> out, Path file, String kind) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            // 复用工具层的编码自适应（UTF-8 优先，失败回退系统本地编码）——
            // 用户可能用记事本存成 GBK，那样直接按 UTF-8 读会是一片乱码
            String content = FileSupport.readText(file).strip();
            if (content.isEmpty()) {
                return;
            }
            out.add(new Candidate(file, kind, content));
        } catch (IOException | RuntimeException e) {
            // 读不出来就跳过 —— 项目指令不是启动前提
        }
    }

    /** 渲染一层：头部标注 + 正文（必要时截断）+ 截断说明 */
    private static void append(StringBuilder text, List<Source> sources, Candidate candidate) {
        String content = candidate.content();
        boolean truncated = content.length() > MAX_CHARS_PER_FILE;
        if (truncated) {
            content = content.substring(0, MAX_CHARS_PER_FILE);
        }

        text.append(candidate.header()).append(content);
        if (truncated) {
            text.append(TRUNCATION_NOTE);
        }
        text.append("\n\n");

        sources.add(new Source(candidate.file(), candidate.kind(), content.length(), truncated));
    }

    /**
     * 一个候选文件。
     *
     * @param file    路径
     * @param kind    来源层级（用户级 / 上级目录 / 项目级）
     * @param content 已经 strip 过的完整内容
     */
    private record Candidate(Path file, String kind, String content) {

        /** 渲染时会写在前面的那行标注 */
        String header() {
            return "### 来自 " + kind + "指令：" + file + "\n";
        }

        /**
         * 载入这一份需要多少字符额度。
         *
         * <p><b>【R5-P3-3】头部长度是按实际路径算的，不是定值。</b>
         * 此前预留的是一个固定值 200 —— 那对普通路径够用，
         * 但当路径很长（深层目录 + 中文路径超过约 185 字符）时就不够了，
         * 于是总量限制会以另一种形式被顶破：
         * <b>"预算"如果靠估算，那就只是估算，不是限制。</b>
         */
        int budgetNeed() {
            int body = Math.min(content.length(), MAX_CHARS_PER_FILE);
            int tail = (content.length() > MAX_CHARS_PER_FILE) ? TRUNCATION_NOTE.length() : 0;
            return header().length() + body + tail + 2;   // +2 是层之间的空行
        }
    }

    /**
     * 一条被加载进来的指令。
     *
     * @param file      文件路径
     * @param kind      来源层级（用户级 / 上级目录 / 项目级）
     * @param chars     实际载入的字符数
     * @param truncated 是否被截断过
     */
    public record Source(Path file, String kind, int chars, boolean truncated) {
    }

    /**
     * 加载结果。
     *
     * @param sources 所有成功载入的文件，按优先级从低到高
     * @param text    拼好的指令正文，可直接嵌入 system prompt；没找到时为空串
     * @param skipped 因超出总量预算而<b>未载入</b>的文件
     */
    public record Result(List<Source> sources, String text, List<Path> skipped) {

        public Result {
            sources = List.copyOf(sources);
            skipped = (skipped == null) ? List.of() : List.copyOf(skipped);
        }

        /** 便捷构造：没有文件被跳过时用 */
        public Result(List<Source> sources, String text) {
            this(sources, text, List.of());
        }

        public boolean isEmpty() {
            return text == null || text.isBlank();
        }

        public int chars() {
            return text == null ? 0 : text.length();
        }

        /** 有文件因为预算不够被丢掉了 —— 值得让用户知道 */
        public boolean hasSkipped() {
            return !skipped.isEmpty();
        }

        /** 一句话描述，用于界面展示 */
        public String describe() {
            if (sources.isEmpty() && skipped.isEmpty()) {
                return "（未找到 " + FILE_NAME + "）";
            }
            StringBuilder sb = new StringBuilder();
            sb.append(sources.size()).append(" 个文件（").append(chars()).append(" 字符）");
            for (Source source : sources) {
                sb.append("\n      ").append(source.kind()).append("  ")
                        .append(source.file()).append("  ").append(source.chars())
                        .append(" 字符");
                if (source.truncated()) {
                    sb.append("（已截断）");
                }
            }
            for (Path path : skipped) {
                sb.append("\n      [未载入]  ").append(path);
            }
            return sb.toString();
        }
    }
}
