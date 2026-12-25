package com.clicoding.session;

import com.clicoding.agent.CompactResult;
import com.clicoding.agent.MessageSink;
import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.Role;
import com.clicoding.llm.ToolCall;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 会话记录 —— 一个会话的<b>只追加</b> JSONL 日志（JSON Lines，一行一条 JSON）。
 *
 * <h2>一、为什么是 JSONL，而不是一个 JSON 数组？</h2>
 *
 * <p>把整个会话存成一个 JSON 文件（{@code [{...},{...}]}）看起来更"正常"，
 * 但那样每一次写入都必须：<b>读出整个文件 → 解析 → 追加 → 重新序列化整个数组 → 覆盖写回</b>。
 * 代价不只是慢，更要命的是<b>崩溃窗口</b>：在"覆盖"的那一瞬间断电，
 * 你得到的是一个写了一半的文件 —— 整个会话全没了，
 * 包括那些几小时前就已经说完、本来毫无风险的内容。
 *
 * <p>JSONL 把这两件事都解决了：
 * <ul>
 *   <li><b>写入是 O(1) 的追加</b>：打开文件、在末尾写一行、关掉，不碰已有的任何字节。
 *       代价与文件大小无关 —— 一个 100MB 的会话追加一行和 1KB 的会话一样快</li>
 *   <li><b>崩溃只损失最后一行</b>：之前写下的每一行都已经落盘且不可变，
 *       断电最多让最后一条记录变成半截（{@code {"type":"mess} ）。
 *       而这一行是可以被<b>识别并跳过</b>的 —— 见 {@link #read}</li>
 * </ul>
 *
 * <p>顺带的好处：JSONL 是纯文本，{@code cat}、{@code grep}、{@code wc -l} 都能直接用。
 * 排查问题时不需要先写个解析器。
 *
 * <h2>二、只追加（append-only）：这个约束换来了什么？</h2>
 *
 * <p>{@code /clear} 和"请求失败回滚"都需要<b>删除</b>历史 —— 而一个只追加的日志
 * 怎么表达删除？答案是<b>不删除，而是追加一条"发生了什么"的记录</b>：
 * <pre>
 *   {"type":"clear"}      恢复时重放到这里，就把此前收集的消息全部丢掉
 *   {"type":"rollback"}   恢复时重放到这里，就把最后一条消息弹出
 * </pre>
 *
 * <p>这就是<b>事件溯源（Event Sourcing）</b>：文件里存的不是"当前状态"，
 * 而是"导致状态变化的事件序列"，状态由重放得出。
 *
 * <p>它带来一个容易被忽视的好处：<b>任何一条消息的消失都有据可查。</b>
 * 如果就地删除，你只会看到一个"少了点什么"的文件，无从判断是程序 bug、
 * 用户操作还是磁盘问题。而事件日志能明确回答"这条消息是在第 37 行被清掉的"。
 *
 * <h2>三、存储格式与协议格式：一次必须做的解耦</h2>
 *
 * <p>最初的想法是"直接复用 {@link ChatMessage} 的 Jackson 映射" ——
 * 反正它已经能序列化成正确的 API 报文了，白捡一套序列化。
 * 但真去看 {@link ToolCall} 就发现不行：它的 {@code name} / {@code arguments}
 * 在 JSON 里是<b>嵌套在 {@code function} 字段下</b>的（OpenAI 协议的要求），
 * 而 Java 侧是扁平访问的 {@code call.name()}。这是一套<b>单向映射</b>：
 * 发请求时够用，自己存了自己读不回来。
 *
 * <p>硬要复用，就得改 {@code ToolCall} 的 Jackson 注解 —— 而那是<b>每天都要
 * 发给服务端的数据结构</b>，为存储需求去动它，风险与收益完全不成比例
 * （Day 4 的 {@code "empty":false} 教训：在序列化边界上，改动的副作用会悄悄跑到报文里去）。
 *
 * <p>于是这里独立了一套存储格式：{@code role} / {@code content} /
 * {@code toolCalls:[{id,name,arguments}]} / {@code toolCallId}，全部扁平。
 * 多写几十行，换来的是三件事：
 * <ol>
 *   <li><b>协议格式零风险</b> —— 存储的改动永远不会影响发给模型的内容</li>
 *   <li><b>存储可以更省</b> —— 不存 {@code "type":"function"} 这种协议冗余</li>
 *   <li><b>换厂商时不用重写历史</b> —— 将来加 Anthropic 支持，它的 tool 结构
 *       （{@code tool_use} / {@code tool_result}，连字段名都不一样）是另一套映射。
 *       若存储格式跟着协议走，那时候所有旧会话文件都会变成读不出来的废数据</li>
 * </ol>
 *
 * <p><b>结论：协议格式面向"这一次请求"，存储格式面向"长期可读"。
 * 它们的约束不同（一个跟着服务端变，一个跟着自己变），不该共用一套映射。</b>
 * 表面上的"复用"，实际是把两个独立的演进方向绑死在一起。
 *
 * <h2>四、落盘到底落到哪一层？（flush vs fsync）</h2>
 *
 * <p>每写一行都会 {@code flush()}。这个动作把数据从 <b>JVM 的缓冲区</b>
 * 交给 <b>操作系统</b>。此后进程无论怎么死（异常、{@code kill -9}、崩溃），
 * 数据都已经在 OS 手里，不会丢。
 *
 * <p>但 {@code flush()} <b>不保证落盘</b>：OS 还会在内存里攒着（页缓存），
 * 真正写到磁盘要等它自己决定，或者显式调用 {@code fsync} /
 * {@code FileChannel.force()}。也就是说，<b>突然断电仍可能丢掉最后几行。</b>
 *
 * <p>我们没有做 fsync，这是一个<b>有意的取舍</b>：
 * <ul>
 *   <li>fsync 要等磁盘确认，是毫秒级动作，而 flush 是内存拷贝。
 *       每条消息都 fsync 会让交互明显变卡</li>
 *   <li>会话记录不是账本。<b>丢掉最后一条消息的代价是"再说一遍"，
 *       而不是"钱对不上"</b> —— 这个量级的损失不值得付 fsync 的代价</li>
 * </ul>
 *
 * <p>判断标准很朴素：<b>问一句"最坏情况下丢多少、丢了会怎样"，
 * 再决定要不要为持久性付性能的税。</b> 数据库的 WAL 必须 fsync，
 * 因为"提交成功"是个对用户的承诺；而一次对话少记了半句话，用户自己就能补上。
 *
 * <p><b>线程安全</b>：本类不是线程安全的。Day 13 引入并行工具执行时，
 * 若多个工具结果并发落盘，需要在这里加锁（或改用单写线程 + 队列）。
 */
public final class Transcript implements MessageSink, AutoCloseable {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // 行类型。用常量而不是散落的字面量，将来加新类型时编译器能帮忙找全
    private static final String TYPE_SESSION = "session";
    private static final String TYPE_MESSAGE = "message";
    private static final String TYPE_CLEAR = "clear";
    private static final String TYPE_ROLLBACK = "rollback";
    private static final String TYPE_COMPACT = "compact";
    private static final String TYPE_END = "end";

    /** 读取时最多列出这么多条问题 —— 一个严重损坏的文件有几千行坏行，全列出来反而淹没了重点 */
    private static final int MAX_PROBLEMS = 20;

    /** 列表里每条会话的摘要长度。够认出"这是哪个会话"就行 */
    private static final int PREVIEW_CHARS = 60;

    private final Path file;
    private final SessionMeta meta;

    /**
     * 这份 transcript 承载的完整会话历史。
     *
     * <p>新建会话时为空；恢复时以旧历史开头，之后随新消息一起增长。
     *
     * <p><b>【曾经的缺陷】它最初只表示"从旧文件恢复出来的历史"，
     * {@code onAppend} 只写文件、不更新它 —— 于是新建会话的
     * {@code messageCount()} 永远是 0。</b> 症状是退出时打印
     * "本次会话已保存（0 条消息）"，而文件里明明有几十条。
     *
     * <p>不报错、不影响功能，只是<b>所有基于它的判断都是错的</b> ——
     * 这类"内部状态忘了跟着更新"的问题，单测很容易漏掉，
     * 因为单测通常直接去读文件验证内容，而不会回头问对象"你以为你存了多少"。
     * 抓到它的是端到端跑一次真实对话。
     *
     * <p>现在的语义是明确的：<b>{@code entries} 永远与文件内容严格对应</b>
     * ——写入成功的才进来，失败的不进（见 {@link #onAppend}）。
     */
    private final List<Entry> entries;

    /** 读取旧文件时发现的问题，交给界面提示用户 */
    private final List<String> problems;

    /**
     * 这份 transcript 承载的全部摘要（历次压缩产生的，按时间顺序）。
     *
     * <p>和 {@link #entries} 一样，它表示"这份文件所承载的完整内容" ——
     * 恢复时以旧摘要开头，之后随新的压缩一起增长。
     */
    private final List<String> summaries = new ArrayList<>();

    /** 旧文件是否以 end 记录正常收尾 */
    private final boolean previousEndedCleanly;

    private BufferedWriter writer;

    /** 写入失败的原因（磁盘满、权限不足……）。一旦置上就不再尝试写，避免刷屏 */
    private String fault;

    private boolean closed;

    private Transcript(Path file, SessionMeta meta, List<Entry> entries,
                       List<String> problems, boolean previousEndedCleanly) {
        this.file = file;
        this.meta = meta;
        // 拷贝成可变列表：恢复时要往里追加新消息。
        // 而且必须拷贝 —— seed 是调用方的列表，直接持有它意味着
        // 对方之后的任何修改都会悄悄改变我们的历史
        this.entries = new ArrayList<>(entries);
        this.problems = problems;
        this.previousEndedCleanly = previousEndedCleanly;
    }

    // ==================================================================
    // 打开：新建 / 恢复
    // ==================================================================

    /**
     * 新建一个空会话，并把 {@code meta} 写为第一行。
     *
     * <p>用 {@link StandardOpenOption#CREATE_NEW} 而不是 {@code CREATE}：
     * 文件已存在时<b>报错</b>，而不是覆盖。会话 id 带随机后缀，撞名几乎不可能发生，
     * 所以"撞名"的真实含义更可能是路径算错了 ——
     * 那种情况下清空一份已有会话是不可接受的。
     * （和 Day 8 的 {@code move_file} 默认拒绝覆盖是同一条原则：
     * <b>破坏性操作不该有"顺手就做了"的默认值。</b>）
     *
     * @param seed 恢复场景下要预先写入的历史；新建会话时传空列表
     */
    public static Transcript open(Path file, SessionMeta meta, List<Entry> seed) throws IOException {
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Transcript t = new Transcript(file, meta, List.copyOf(seed), new ArrayList<>(), false);
        t.writer = openWriter(file);

        t.rawWrite(t.sessionLine(meta));
        // 恢复场景：把旧历史原样搬进新文件（连同原始时间戳）
        for (Entry e : seed) {
            t.rawWrite(t.messageLine(e.message(), e.timestamp()));
        }
        t.flush();
        return t;
    }

    /**
     * 创建文件并打开写入流，<b>权限从文件诞生的那一刻起就是对的</b>。
     *
     * <p>不用 {@code Files.newBufferedWriter(..., CREATE_NEW)} 一步到位，
     * 是因为那样会先按 umask 建出一个 0644 的文件，再改权限 ——
     * 中间有一个短暂的窗口期，同机其他用户理论上能在这个窗口里打开它。
     * <b>权限设置的竞态是经典安全问题</b>（umask 竞态），
     * 而 {@code createFile} 可以带上文件属性，让权限与文件同时诞生。
     *
     * <p>非 POSIX 平台（Windows）不接受文件属性，退回普通创建 ——
     * 那里本来就没有这套权限模型。
     *
     * <p>顺带保住了 {@code CREATE_NEW} 的语义：{@code createFile} 在目标已存在时
     * 同样会抛 {@link java.nio.file.FileAlreadyExistsException}，
     * 所以"撞名时报错而不是覆盖"这条防线没有丢。
     */
    private static BufferedWriter openWriter(Path file) throws IOException {
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PrivateFiles.FILE_MODE));
        } catch (UnsupportedOperationException e) {
            Files.createFile(file);
        }
        return Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                StandardOpenOption.WRITE);
    }

    /**
     * <b>仅供测试</b>：用一个外部提供的 Writer 打开，以便构造"写入失败"这种
     * 在真实文件系统上很难稳定复现的场景（磁盘满、权限被回收、文件被独占）。
     *
     * <p>真实代码走 {@link #open}。留这个缝的理由和 Day 2 把 {@code ConfigLoader}
     * 的三个输入源做成参数一样：<b>不可控的依赖让错误路径无法被测试，
     * 而错误路径恰恰是最容易写错的地方。</b>
     *
     * <p>名字里带 Testing 是为了防止生产代码误用 —— 一个只能靠命名约束的约定，
     * 好过没有约定。
     */
    static Transcript openForTesting(Path file, SessionMeta meta, BufferedWriter writer) {
        Transcript t = new Transcript(file, meta, List.of(), new ArrayList<>(), false);
        t.writer = writer;
        return t;
    }

    /**
     * 读取一个 transcript 文件，<b>不打开写入流</b>。
     *
     * <p>容错策略是整个格式设计里最要紧的一段，分两种情况区别对待：
     *
     * <h3>1. 最后一行解析失败 → 预期内的崩溃残留，安静跳过</h3>
     * <p>因为写入是"追加 + flush"，断电时最后一行可能只写了一半。
     * 这不是数据损坏，而是这套格式<b>已知且接受</b>的代价（见类注释第二节）。
     * 把它当成错误来报警，会让每次强制关闭程序都产生一堆噪音。
     *
     * <h3>2. 中间某行解析失败 → 真正的损坏，必须报出来</h3>
     * <p>不是最后一行却读不懂，说明文件被外部改动过（手工编辑、磁盘错误、
     * 版本不兼容）。这种情况<b>绝不能静默</b>：用户会以为历史是完整的，
     * 而模型看到的是一段中间缺了一块的对话 —— 症状是"它怎么突然忘了刚才说的"，
     * 且无从排查。宁可给出警告，让用户知道这份历史不可信。
     *
     * <p>（区分"最后一行"的办法：先扫一遍找出最后一个非空行的下标。
     * 之所以敢这么直白，是因为会话文件本来就要整个读进内存 —— 它不是日志，
     * 是"这次对话的全部内容"，规模在 MB 级以内。）
     */
    public static Loaded read(Path file) throws IOException {
        // 用 readAllBytes + new String 而不是 readAllLines：
        // 后者遇到非法 UTF-8 字节会直接抛异常，导致一个字节坏掉就整份读不出来。
        // new String(..., UTF_8) 会用 U+FFFD 替换非法序列，把"读不出来"
        // 降级成"少数几个字符变成问号"—— 对恢复历史来说，后者显然更有用
        String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        String[] lines = text.split("\n", -1);

        int lastContentIndex = -1;
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].isBlank()) {
                lastContentIndex = i;
            }
        }

        SessionMeta meta = null;
        List<Entry> entries = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        List<String> summaries = new ArrayList<>();
        boolean ended = false;
        String endReason = null;

        for (int i = 0; i < lines.length; i++) {
            // 去掉 Windows 换行留下的 \r。写入端固定用 \n（见 writeLine），
            // 所以这里剥离只是为了让手工编辑过的文件也能读
            String line = lines[i].stripTrailing();
            if (line.isBlank()) {
                continue;
            }

            JsonNode node;
            try {
                node = MAPPER.readTree(line);
            } catch (JsonProcessingException e) {
                problems.add(i == lastContentIndex
                        ? "最后一行不完整，已忽略 —— 上一次会话很可能是被强制终止的"
                        + "（崩溃 / 强制关闭 / 断电），这是已知且可接受的损失。"
                        : "第 " + (i + 1) + " 行无法解析，已跳过。文件可能被外部修改过，"
                        + "恢复出的历史不完整，请谨慎使用。");
                continue;
            }

            if (node == null || !node.isObject()) {
                problems.add("第 " + (i + 1) + " 行不是 JSON 对象，已跳过");
                continue;
            }

            String type = node.path("type").asText("");
            switch (type) {
                case TYPE_SESSION -> meta = parseMeta(node, problems);
                case TYPE_MESSAGE -> {
                    Entry entry = parseEntry(node, i, problems);
                    if (entry != null) {
                        entries.add(entry);
                    }
                }
                case TYPE_CLEAR -> {
                    entries.clear();
                    // 【摘要也要清】—— 否则恢复时它会从文件里"复活"，
                    // 把 Conversation.clear() 里那次清空白做了。
                    // （第五轮审查的 P2-1：两条路径必须一起改，改一条等于没改。）
                    summaries.clear();
                }
                case TYPE_ROLLBACK -> {
                    if (!entries.isEmpty()) {
                        entries.remove(entries.size() - 1);
                    } else {
                        problems.add("第 " + (i + 1) + " 行要求回滚，但此前没有可回滚的消息");
                    }
                }
                case TYPE_COMPACT -> {
                    // 重放压缩：摘要收起来，然后从头部丢掉对应条数的消息。
                    // 用 min 兜底是为了容忍文件被外部改动过的情况 ——
                    // 声明丢 10 条而实际只剩 3 条时，丢掉这 3 条就是了，
                    // 没必要为此中断整份历史的读取
                    String summary = node.path("summary").asText("");
                    if (!summary.isBlank()) {
                        summaries.add(summary);
                    }
                    int dropped = Math.min(node.path("dropped").asInt(0), entries.size());
                    if (dropped > 0) {
                        entries.subList(0, dropped).clear();
                    }
                    applyToolUpdates(node.path("toolUpdates"), entries, problems);
                }
                case TYPE_END -> {
                    ended = true;
                    endReason = node.path("reason").asText("exit");
                }
                default -> problems.add("第 " + (i + 1) + " 行是未知的记录类型 \""
                        + type + "\"，已跳过（可能是更新版本的程序写出的格式）");
            }
        }

        if (problems.size() > MAX_PROBLEMS) {
            int dropped = problems.size() - MAX_PROBLEMS;
            problems.subList(MAX_PROBLEMS, problems.size()).clear();
            problems.add("（另有 " + dropped + " 条类似问题未列出）");
        }

        return new Loaded(meta, List.copyOf(entries), List.copyOf(summaries),
                List.copyOf(problems), ended, endReason);
    }

    /**
     * 轻量扫描：只提取"列表页需要的信息"，<b>不构造任何 {@link ChatMessage}</b>。
     *
     * <p><b>为什么不直接调 {@link #read} 然后丢掉消息？</b>
     *
     * <p>因为 {@code read} 会把整个文件读进内存并构造出全部消息对象。
     * 用在"列会话"这个场景里，就是<b>为了显示一行摘要而加载整段对话</b> ——
     * 20 个会话、每个几 MB 的话，打开列表要吃掉上百 MB 内存，
     * 而用户想看的只是"哪个会话是我要找的"。
     *
     * <p>这个方法改用流式逐行读取，内存占用是<b>常数</b>（一行的大小），
     * 与文件多大无关。代价是它<b>不能替代 {@code read}</b> ——
     * 它不做工具调用配对检查、不构造消息、不保留时间戳，
     * 只回答"多少条消息、第一句说了什么、结束了吗"。
     *
     * <p>同一个文件，两种读法，各管一段：<b>列表要快要省，恢复要全要准。</b>
     * 这是一条通用的接口设计经验 —— 当同一个数据有"概览"和"详情"两种用法时，
     * 不要用同一个方法硬扛，否则总有一边是错的（要么详情不够，要么概览太贵）。
     *
     * <p>计数会重放 {@code clear} / {@code rollback} 事件，所以列出来的条数
     * 和真正恢复出来的条数一致 —— <b>概览可以便宜，但不能骗人</b>。
     */
    public static Summary summarize(Path file) throws IOException {
        SessionMeta meta = null;
        int count = 0;
        String preview = null;
        boolean ended = false;
        String endTs = null;
        List<String> problems = new ArrayList<>();

        // 用 REPLACE 策略的解码器而不是 Files.newBufferedReader：
        // 后者遇到非法 UTF-8 字节会抛 MalformedInputException，
        // 于是一个字节坏掉就会让整个会话在列表里消失（或者更糟 —— 整个列表列不出来）。
        // 这里把"读不出来"降级成"少数几个字符变成替换符"，列表照常显示
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);

        // 【延迟定性】解析失败的行先不下结论 ——
        // 它可能是崩溃残留的末尾（该安静跳过），也可能是中间行损坏（必须报警），
        // 而这两种情况读到这里时还分不出来。
        //
        // 定性的条件是【后面又出现了解析得通的内容】，而不是"后面还有行"。
        // 这个区别是实测抓出来的：文件末尾连着几行残片时（断电时缓冲区里
        // 正好有半行），按"后面还有行"判断会把第一个残片误报成中间损坏 ——
        // 而它们整体都只是崩溃残留。
        //
        // 这个区分必须和 read() 保持一致（[R3-P2-1]）：
        // 曾经这里的做法是"任何解析失败都记一句'文件可能不完整'"，结果
        // 【每一个正常崩溃过的会话，在列表里都顶着一行黄字警告】——
        // 而 read() 特意把这种情况定义为"已知且可接受的损失，报警会产生噪音"。
        // 同一个文件被两条路径读出两套口径，用户只会更困惑。
        int firstPendingBadLine = -1;
        int pendingBadCount = 0;
        int lineNo = 0;

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(Files.newInputStream(file), decoder))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                if (line.isBlank()) {
                    continue;
                }
                JsonNode node = null;
                try {
                    node = MAPPER.readTree(line);
                } catch (JsonProcessingException ignored) {
                    // 不下结论，交给下面统一定性
                }
                if (node == null || !node.isObject()) {
                    // 只记下第一次的位置和总数 —— 一个整份损坏的文件可能有上千行坏行，
                    // 逐行存下来既没用又占内存
                    if (pendingBadCount == 0) {
                        firstPendingBadLine = lineNo;
                    }
                    pendingBadCount++;
                    continue;
                }

                // 这一行解析得通 → 坐实前面那些坏行是"中间行损坏"而不是末尾残片
                if (pendingBadCount > 0) {
                    problems.add(pendingBadCount == 1
                            ? brokenLineNote(firstPendingBadLine)
                            : "第 " + firstPendingBadLine + " 行起有 " + pendingBadCount
                            + " 行无法解析，该会话可能不完整（文件可能被外部修改过）");
                    firstPendingBadLine = -1;
                    pendingBadCount = 0;
                }

                switch (node.path("type").asText("")) {
                    case TYPE_SESSION -> meta = parseMeta(node, problems);
                    case TYPE_MESSAGE -> {
                        count++;
                        if (preview == null) {
                            String candidate = previewOf(node.get("message"));
                            if (candidate != null && !candidate.isBlank()) {
                                preview = candidate;
                            }
                        }
                    }
                    case TYPE_CLEAR -> count = 0;
                    case TYPE_ROLLBACK -> {
                        if (count > 0) {
                            count--;
                        }
                    }
                    // 压缩不展示摘要内容（列表页放不下），但条数必须跟着减 ——
                    // "概览可以便宜，但不能骗人"：它给出的条数必须和详情路径一致
                    case TYPE_COMPACT -> count = Math.max(0,
                            count - node.path("dropped").asInt(0));
                    case TYPE_END -> {
                        ended = true;
                        endTs = node.path("ts").asText(null);
                    }
                    default -> {
                        // 未知类型在概览里忽略：它不影响"多少条消息"这个回答
                    }
                }
            }
        }
        // 循环结束。如果 pendingBadLine 还挂着值，说明坏掉的是【最后一行】——
        // 那是崩溃残留，安静跳过，不产生任何 warning。
        //
        // 这是刻意的：列表上已经有"中断"标记来表达"上次没正常结束"，
        // 再多一行黄字只是重复表达同一件事，而且措辞更吓人。
        // （真正的诊断信息在 read() 的 problems 里，恢复时才会展示）
        return new Summary(meta, count, preview, ended, endTs, List.copyOf(problems));
    }

    /**
     * 「中间行损坏」的说法。
     *
     * <p>措辞刻意与 {@link #read} 里那条区分开：那条说的是
     * "最后一行不完整，是已知且可接受的损失"，这条说的是
     * "历史中间有东西坏了，这份记录不可信"。两者是完全不同的情况，
     * 给用户看到的话也应该不同。
     */
    private static String brokenLineNote(int lineNo) {
        return "第 " + lineNo + " 行无法解析，该会话可能不完整（文件可能被外部修改过）";
    }

    /** 取第一条非空 user 消息作为摘要 —— 用户自己说的话最能帮他认出"这是哪个会话" */
    private static String previewOf(JsonNode messageNode) {
        if (messageNode == null || !messageNode.isObject()) {
            return null;
        }
        if (!Role.USER.wireName().equals(messageNode.path("role").asText(""))) {
            return null;
        }
        String content = messageNode.path("content").asText("");
        // 压成单行：摘要是列表里的一行，带换行会把排版撑坏
        String flat = content.replaceAll("\\s+", " ").strip();
        return flat.length() <= PREVIEW_CHARS ? flat : flat.substring(0, PREVIEW_CHARS) + "…";
    }

    private static SessionMeta parseMeta(JsonNode node, List<String> problems) {
        try {
            return MAPPER.treeToValue(node, SessionMeta.class);
        } catch (JsonProcessingException e) {
            // 元数据读不出来不该让整份历史作废 —— 消息才是用户真正在乎的东西。
            // 用 null 表示"不知道"，调用方会退回当前配置
            problems.add("会话元数据无法解析（" + e.getOriginalMessage()
                    + "），将按当前配置恢复历史");
            return null;
        }
    }

    private static Entry parseEntry(JsonNode node, int index, List<String> problems) {
        JsonNode messageNode = node.get("message");
        if (messageNode == null || !messageNode.isObject()) {
            problems.add("第 " + (index + 1) + " 行缺少 message 字段，已跳过");
            return null;
        }
        ChatMessage message = parseMessage(messageNode, index, problems);
        if (message == null) {
            return null;
        }
        return new Entry(message, node.path("ts").asText(""));
    }

    /**
     * 手工解析一条消息 —— <b>刻意不用 {@code treeToValue(ChatMessage.class)}</b>。
     *
     * <p>原因见类注释第三节：{@code ChatMessage} / {@code ToolCall} 上的 Jackson 注解
     * 是为"发请求"服务的单向映射（tool 的 name/arguments 被嵌套进 function 里），
     * 直接反序列化拿不回来。存储格式自己定义，就得自己读。
     */
    private static ChatMessage parseMessage(JsonNode node, int index, List<String> problems) {
        String roleName = node.path("role").asText("");
        Role role = parseRole(roleName);
        if (role == null) {
            problems.add("第 " + (index + 1) + " 行的角色 \"" + roleName + "\" 无法识别，已跳过");
            return null;
        }

        // 用 isMissingNode / asText(null) 区分"字段不存在"和"字段显式为 null"：
        // assistant 请求调用工具时 content 就是 null，这是协议的合法形态，不是数据缺失
        JsonNode contentNode = node.get("content");
        String content = (contentNode == null || contentNode.isNull()) ? null : contentNode.asText();

        List<ToolCall> calls = new ArrayList<>();
        JsonNode callsNode = node.get("toolCalls");
        if (callsNode != null && callsNode.isArray()) {
            for (JsonNode callNode : callsNode) {
                String id = callNode.path("id").asText("");
                String name = callNode.path("name").asText("");
                String arguments = callNode.path("arguments").asText(null);
                if (id.isBlank() || name.isBlank()) {
                    problems.add("第 " + (index + 1) + " 行有一个工具调用缺少 id 或 name，已丢弃该调用");
                    continue;
                }
                calls.add(new ToolCall(id, name, arguments));
            }
        }

        JsonNode toolCallIdNode = node.get("toolCallId");
        String toolCallId = (toolCallIdNode == null || toolCallIdNode.isNull())
                ? null : toolCallIdNode.asText();

        return new ChatMessage(role, content, calls, toolCallId);
    }

    /** 角色名反查。认不出来时返回 null，由调用方决定怎么报告（而不是抛异常中断整份读取） */
    private static Role parseRole(String wireName) {
        if (wireName == null || wireName.isBlank()) {
            return null;
        }
        try {
            return Role.valueOf(wireName.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ==================================================================
    // MessageSink 实现：历史发生变化时被 Conversation 通知
    // ==================================================================

    // 【注意这里的顺序：先确认写成功，再更新内存状态。】
    //
    // 反过来写（先更新状态、再尝试写文件）的话，一旦落盘失败，
    // 内存里会认为"这条存下来了"，而文件里其实没有 ——
    // 于是 messageCount、end 记录里的条数、乃至"恢复出来的历史"
    // 全都建立在一个不成立的前提上。
    //
    // 原则很简单：【内存状态描述的是"已经落盘的现实"，
    // 所以它必须跟在落盘之后更新，而不是之前。】

    @Override
    public void onAppend(ChatMessage message) {
        // 时间戳先生成一次，文件和内存用的是同一个值 ——
        // 分两处各调一次 now() 会让两边差几毫秒，虽然无关紧要，
        // 但"同一件事只算一次"是更省心的写法
        String timestamp = OffsetDateTime.now().toString();
        if (writeLine(messageLine(message, timestamp))) {
            entries.add(new Entry(message, timestamp));
        }
    }

    @Override
    public void onClear() {
        if (writeLine(eventLine(TYPE_CLEAR))) {
            entries.clear();
        }
    }

    @Override
    public void onRollbackLast() {
        if (writeLine(eventLine(TYPE_ROLLBACK)) && !entries.isEmpty()) {
            entries.remove(entries.size() - 1);
        }
    }

    /**
     * 记录一次压缩。
     *
     * <p>这条记录必须带上 {@code dropped}（压掉了几条），否则恢复时无法还原 ——
     * 因为压缩是"丢掉早期的、保留最近的"，而文件里<b>两批消息都还在</b>
     * （只追加原则，一行都不删）。光有摘要没有条数，重放时就不知道该丢多少。
     *
     * <p>重放的规则很直白：<b>从当前收集到的消息头部丢掉 N 条</b>。
     * 因为压缩只可能发生在历史的早期部分，丢掉的一定是更早的那些。
     */
    @Override
    public void onCompact(CompactResult result) {
        if (!result.changed()) {
            return;
        }
        if (writeLine(compactLine(result))) {
            // 【必须判空】summary == null 是合法结果 —— 表示"只做了工具瘦身、
            // 没有丢消息"。而 summaries 里的 null 会让 summaries() 的
            // List.copyOf 抛 NPE（它拒绝 null 元素）。
            //
            // 落盘路径本来就不受影响（asText("") 会把 null 记成空串、
            // 读回时被 isBlank 过滤掉），但【活对象的 API 契约必须一致】——
            // Conversation.compact 判了空，这里也不能漏。
            // （第四轮审查的 P2。触发它的调用路径当前不可达，
            //   但任何"退出时展示本次会话摘要"之类的后续代码都会立刻踩上。）
            if (result.summary() != null) {
                summaries.add(result.summary());
            }
            int dropped = Math.min(result.droppedCount(), entries.size());
            if (dropped > 0) {
                entries.subList(0, dropped).clear();
            }
            // 对齐保留区的 tool 内容，同时保留原始时间戳。
            for (int i = 0; i < Math.min(entries.size(), result.kept().size()); i++) {
                ChatMessage kept = result.kept().get(i);
                Entry old = entries.get(i);
                if (kept.role() == Role.TOOL && old.message().role() == Role.TOOL
                        && java.util.Objects.equals(kept.toolCallId(), old.message().toolCallId())) {
                    entries.set(i, new Entry(kept, old.timestamp()));
                }
            }
        }
    }

    /** 可选字段兼容旧日志；逐项校验，坏索引不能改到另一条消息。 */
    private static void applyToolUpdates(JsonNode updates, List<Entry> entries, List<String> problems) {
        if (updates.isMissingNode()) return;
        if (!updates.isArray()) { problems.add("压缩的 toolUpdates 不是数组，已跳过"); return; }
        for (JsonNode update : updates) {
            int index = update.path("index").asInt(-1);
            if (index < 0 || index >= entries.size() || !update.path("index").isIntegralNumber()
                    || !update.path("index").canConvertToInt()
                    || !update.path("content").isTextual()) {
                problems.add("压缩的工具替换记录无效，已跳过"); continue;
            }
            Entry old = entries.get(index);
            if (old.message().role() != Role.TOOL || !java.util.Objects.equals(
                    old.message().toolCallId(), update.path("toolCallId").asText())) {
                problems.add("压缩的工具替换目标不匹配，已跳过"); continue;
            }
            entries.set(index, new Entry(ChatMessage.tool(old.message().toolCallId(),
                    update.path("content").asText()), old.timestamp()));
        }
    }

    /**
     * 压缩记录的存储形态。
     *
     * <p><b>{@code dropped} 是重放必需的</b>（文件里两批消息都还在，
     * 没有它就不知道该丢多少 —— 见 {@link #onCompact}）。
     * 其余字段是<b>给人看和排查用的</b>：{@code trimmed} 记下这次瘦身了几条工具结果，
     * {@code degraded} 记下摘要是不是降级来的 —— 这些都是"事后想知道
     * 当时到底发生了什么"时唯一的依据。
     *
     * <p>顺带一提：{@code summary} 本身也在里面，所以重放时能把摘要原样还原。
     */
    private String compactLine(CompactResult result) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("type", TYPE_COMPACT);
        node.put("ts", OffsetDateTime.now().toString());
        node.put("summary", result.summary());
        node.put("dropped", result.droppedCount());
        node.put("before", result.tokensBefore());
        node.put("after", result.tokensAfter());
        if (result.trimmedCount() > 0) {
            node.put("trimmed", result.trimmedCount());
        }
        if (result.degraded()) {
            node.put("degraded", true);
        }
        var updates = node.putArray("toolUpdates");
        for (int i = 0; i < result.kept().size(); i++) {
            int oldIndex = result.droppedCount() + i;
            if (oldIndex >= entries.size()) break;
            ChatMessage kept = result.kept().get(i);
            ChatMessage old = entries.get(oldIndex).message();
            if (kept.role() == Role.TOOL && old.role() == Role.TOOL
                    && java.util.Objects.equals(kept.toolCallId(), old.toolCallId())
                    && !java.util.Objects.equals(kept.content(), old.content())) {
                var update = updates.addObject();
                update.put("index", i);
                update.put("toolCallId", kept.toolCallId());
                update.put("content", kept.content());
            }
        }
        return toJson(node);
    }

    // ==================================================================
    // 写入
    // ==================================================================

    /** @return 这条记录是否真的写下去了 */
    private boolean writeLine(String line) {
        if (line == null || closed || fault != null) {
            return false;
        }
        rawWrite(line);
        flush();
        // rawWrite / flush 失败时会置上 fault，所以这里看 fault 就知道成败
        return fault == null;
    }

    private void rawWrite(String line) {
        try {
            writer.write(line);
            // 显式写 '\n' 而不是 writer.newLine()：
            // 后者在 Windows 上写 "\r\n"，会让同一个会话文件在不同平台上格式不同。
            // 这个文件是用来长期保存、可能被别的工具读的，格式应当与平台无关
            writer.write('\n');
        } catch (IOException e) {
            recordFault(e);
        }
    }

    private void flush() {
        if (closed || fault != null) {
            return;
        }
        try {
            writer.flush();
        } catch (IOException e) {
            recordFault(e);
        }
    }

    /**
     * 记下落盘故障，并<b>停止后续写入</b>。
     *
     * <p>会话记录失败不该打断对话 —— 用户正在和模型交互，
     * 磁盘满了是"少了一份记录"，不是"任务失败"。所以这里只记录、不抛异常。
     *
     * <p>但要立刻停止重试：磁盘满的情况下每来一条消息就写一次、失败一次，
     * 会把同一个错误重复几十遍，既拖慢交互又淹没真正有用的信息。
     * <b>失败一次就够了，剩下的交给界面提示。</b>
     */
    private void recordFault(IOException e) {
        if (fault == null) {
            fault = e.getClass().getSimpleName() + ": " + e.getMessage()
                    + "（本次会话后续内容将不再写入磁盘，对话本身不受影响）";
        }
        closed = true;
        closeQuietly();
    }

    // ==================================================================
    // 各类行的构造
    // ==================================================================

    private String sessionLine(SessionMeta meta) {
        ObjectNode node = MAPPER.createObjectNode();
        // type 放最前，让 cat 出来第一眼就能看出这是什么文件
        node.put("type", TYPE_SESSION);
        // 显式声明成 ObjectNode：valueToTree 的返回类型是泛型 <T extends JsonNode>，
        // 直接内联进 setAll 会让编译器在 setAll(ObjectNode) 和 setAll(Map) 之间无法选择
        ObjectNode metaNode = MAPPER.valueToTree(meta);
        node.setAll(metaNode);
        return toJson(node);
    }

    private String messageLine(ChatMessage message, String timestamp) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("type", TYPE_MESSAGE);
        node.put("ts", timestamp == null || timestamp.isBlank()
                ? OffsetDateTime.now().toString() : timestamp);
        node.set("message", messageNode(message));
        return toJson(node);
    }

    /**
     * 消息的存储形态 —— <b>扁平结构，与 API 协议格式无关</b>（见类注释第三节）。
     *
     * <p>空字段一律省略而不是写成 null。理由有两条：
     * <ul>
     *   <li>文件更小、更好读。一条普通用户消息就是
     *       {@code {"role":"user","content":"..."}}，没有任何噪音字段</li>
     *   <li><b>不留"空"和"没有"的歧义</b>。省略即不存在，恢复时
     *       {@code content} 缺失会得到 null，与"模型请求工具时 content 为 null"
     *       语义一致，不需要额外判断</li>
     * </ul>
     */
    private ObjectNode messageNode(ChatMessage message) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("role", message.role().wireName());

        if (message.content() != null) {
            node.put("content", message.content());
        }
        if (message.hasToolCalls()) {
            ArrayNode calls = node.putArray("toolCalls");
            for (ToolCall call : message.toolCalls()) {
                ObjectNode callNode = calls.addObject();
                callNode.put("id", call.id());
                callNode.put("name", call.name());
                // arguments 保持原始字符串形态 —— 它本来就是"未解析的 JSON 文本"，
                // 解析它会把服务端发来的原样内容改写成另一种等价形式，
                // 而模型对参数格式的容忍度并没有那么高（Day 4 的 tool 协议已踩过）
                if (call.arguments() != null) {
                    callNode.put("arguments", call.arguments());
                }
            }
        }
        if (message.toolCallId() != null) {
            node.put("toolCallId", message.toolCallId());
        }
        return node;
    }

    private String eventLine(String type) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("type", type);
        node.put("ts", OffsetDateTime.now().toString());
        return toJson(node);
    }

    private String endLine(String reason, String error) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("type", TYPE_END);
        node.put("ts", OffsetDateTime.now().toString());
        node.put("reason", reason);
        node.put("messages", entries.size());
        if (error != null) {
            node.put("fault", error);
        }
        return toJson(node);
    }

    /**
     * 序列化并<b>断言结果里不含换行</b>。
     *
     * <p>JSONL 的全部前提是"一条记录恰好一行"。这个前提依赖 Jackson 把字符串里的
     * 换行转义成 {@code \n}（它默认确实这么做）—— 但这是个<b>隐式的默认行为</b>，
     * 一旦有人为了调试开了 {@code INDENT_OUTPUT}，整个格式立刻崩掉：
     * 一条消息会变成几十行，下次读取时每一行都解析失败。
     *
     * <p>而且崩得很隐蔽：<b>写入一切正常，直到某天恢复会话才发现全读不出来。</b>
     * 所以这里主动检查一次 —— 把"格式被破坏"提前到它产生的那一刻暴露，
     * 而不是等到几天后恢复时才以"历史全空"的形式出现。
     * （Day 4 的 {@code "empty":false} 是同一类问题：
     * <b>序列化的输出必须被实际检查，不能假设。</b>）
     */
    private static String toJson(ObjectNode node) {
        String json;
        try {
            json = MAPPER.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            // 走到这里说明我们的数据结构有问题，属于程序缺陷，不该静默
            throw new UncheckedIOException(new IOException("会话记录序列化失败", e));
        }
        if (json.indexOf('\n') >= 0 || json.indexOf('\r') >= 0) {
            throw new IllegalStateException(
                    "会话记录的 JSON 里出现了换行符，JSONL 要求一条记录恰好一行。"
                            + "请检查是否开启了 INDENT_OUTPUT 之类的格式化选项。");
        }
        return json;
    }

    // ==================================================================
    // 对外状态
    // ==================================================================

    public Path file() {
        return file;
    }

    public SessionMeta meta() {
        return meta;
    }

    /**
     * 这份 transcript 承载的完整历史（恢复出来的旧内容 + 之后新写入的）。
     *
     * <p>返回不可变拷贝：调用方拿到的是<b>快照</b>，之后我们这边再追加消息
     * 也不会让它的内容悄悄变化（{@code List.copyOf} 是拷贝，
     * {@code Collections.unmodifiableList} 只是视图）。和
     * {@code Conversation.messages()} 用的是同一条理由。
     */
    public List<Entry> entries() {
        return List.copyOf(entries);
    }

    /** 读取旧文件时发现的问题；为空表示一切正常 */
    public List<String> problems() {
        return List.copyOf(problems);
    }

    /**
     * 把别处发现的问题并入本会话的问题列表（恢复场景：把旧文件的读取问题带过来）。
     *
     * <p>为什么需要"带过来"？因为问题是在<b>恢复的那一瞬间</b>产生的，
     * 而那时用户可能还没来得及看屏幕。合并进当前会话后，
     * 界面可以在任何方便的时刻（启动横幅之后、第一次提问之前）统一提示一次。
     */
    public void inheritProblems(List<String> inherited) {
        if (inherited != null) {
            problems.addAll(inherited);
        }
    }

    /**
     * 把旧会话的摘要接管过来（恢复场景）。
     *
     * <p>没有这一步的话，恢复出的历史在<b>消息层面</b>是完整的，
     * 但"之前被压缩掉的那些"就彻底消失了 ——
     * 模型会看到一个从中间开始的对话，而不知道前面发生过什么。
     *
     * <p><b>【R4-P2-2】它们必须落盘，不能只活在内存里。</b>
     *
     * <p>最初的实现只做了 {@code summaries.addAll(...)}。而恢复的产物是
     * <b>一个新文件</b>，它只复制了消息 —— 摘要只在内存里活着。于是：
     *
     * <pre>
     *   第一次恢复：摘要从旧文件读出来，在内存里 ✅
     *   第一次退出：新文件里【没有】compact 记录 ❌
     *   第二次恢复：摘要没了，而被它代表的那几十条消息也不在新文件里
     *              → 模型看到一个"从中间开始"的对话，且不知道前面发生过什么
     * </pre>
     *
     * <p>也就是说：防护只覆盖了第一跳。而恢复的读路径本来就是
     * <b>靠重放 compact 记录</b>来恢复摘要的 —— 那把继承来的摘要
     * 也写成记录，新文件就自包含了。
     *
     * <p>注意 {@code dropped=0}：那批消息已经在恢复时随 seed 搬过来了，
     * 重放时不该再丢一次。
     */
    public void inheritSummaries(List<String> inherited) {
        if (inherited == null || inherited.isEmpty()) {
            return;
        }
        for (String summary : inherited) {
            if (summary == null || summary.isBlank()) {
                continue;
            }
            writeLine(inheritedCompactLine(summary));
            summaries.add(summary);
        }
    }

    /** 继承来的摘要写成记录：{@code dropped=0}，因为消息已经搬过了 */
    private String inheritedCompactLine(String summary) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("type", TYPE_COMPACT);
        node.put("ts", OffsetDateTime.now().toString());
        node.put("summary", summary);
        node.put("dropped", 0);
        node.put("inherited", true);
        return toJson(node);
    }

    /** 历次压缩的摘要（按时间顺序） */
    public List<String> summaries() {
        return List.copyOf(summaries);
    }

    /** 旧文件是否以 end 记录正常收尾。false 表示上次是被强制终止的 */
    public boolean previousEndedCleanly() {
        return previousEndedCleanly;
    }

    /** 落盘失败的原因；为 null 表示一切正常 */
    public String fault() {
        return fault;
    }

    public boolean hasFault() {
        return fault != null;
    }

    public boolean isClosed() {
        return closed;
    }

    /** 本文件里已经记下的消息条数（含恢复时搬进来的） */
    public int messageCount() {
        return entries.size();
    }

    // ==================================================================

    /** 正常收尾：写下 end 记录 */
    public void close(String reason) {
        if (closed) {
            return;
        }
        // 先置 closed，避免 endLine 里的写入被 writeLine 的守卫挡掉
        boolean hadFault = fault != null;
        if (!hadFault) {
            rawWrite(endLine(reason, null));
            flush();
        }
        closed = true;
        closeQuietly();
    }

    @Override
    public void close() {
        close("exit");
    }

    private void closeQuietly() {
        if (writer == null) {
            return;
        }
        try {
            writer.close();
        } catch (IOException ignored) {
            // 关流失败已经无关紧要：要么数据早已 flush 出去，
            // 要么我们本来就已经在故障路径上
        }
        writer = null;
    }

    // ==================================================================

    /**
     * 一条带时间戳的消息记录。
     *
     * <p><b>为什么时间戳要单独拿出来，而不是塞进 {@link ChatMessage}？</b>
     *
     * <p>因为 {@code ChatMessage} 是<b>要发给模型的</b>。给它加一个 {@code timestamp} 字段，
     * 每一条消息每轮请求都会多带一个服务端根本不认识的字段 ——
     * 白付 token，还得指望服务端继续容忍未知字段。
     * （这正是 Day 4 那个 {@code "empty":false} 的翻版：<b>存储需求不该污染协议格式。</b>）
     *
     * <p>把时间戳放在记录的外层信封上，两个关心点就分开了：
     * 内层是"发给模型的内容"，外层是"我们自己记的账"。
     */
    public record Entry(ChatMessage message, String timestamp) {

        /** 时间戳缺失时的兜底（读到的旧格式、或字段为空） */
        public String timestampOrEmpty() {
            return timestamp == null ? "" : timestamp;
        }
    }

    /**
     * 概览结果（{@link #summarize} 的产物）—— 只有"列表页需要的信息"。
     *
     * <p>和 {@link Loaded} 的区别就是"概览"和"详情"的区别：
     * 前者字段少、读得快、内存恒定；后者完整、读得慢、占内存。
     * <b>故意分成两个类型</b>，是为了让调用方没法偷懒 ——
     * 想要摘要信息就得显式选择便宜的这条路。
     *
     * @param meta         会话元数据；缺失或损坏时为 null
     * @param messageCount 消息条数（已重放 clear / rollback）
     * @param preview      第一条用户消息的摘要；没有则 null
     * @param ended        是否以 end 记录收尾
     * @param endTimestamp end 记录的时间戳；没有则 null
     */
    public record Summary(SessionMeta meta,
                          int messageCount,
                          String preview,
                          boolean ended,
                          String endTimestamp,
                          List<String> problems) {
    }

    /**
     * 读取结果。
     *
     * @param meta        会话元数据；文件损坏或缺失时为 null
     * @param entries     恢复出的消息（已按顺序重放过 clear / rollback / compact）
     * @param summaries   历次压缩产生的摘要（按时间顺序）。
     *                    <b>它必须单独返回、不能混进 entries</b> ——
     *                    摘要最终要去的地方是 system prompt（见
     *                    {@code Conversation.compact} 的注释），
     *                    而不是消息列表
     * @param problems    读取过程中发现的问题
     * @param ended       文件是否以 end 记录收尾
     * @param endReason   end 记录里的原因（{@code exit} 等）
     */
    public record Loaded(SessionMeta meta,
                         List<Entry> entries,
                         List<String> summaries,
                         List<String> problems,
                         boolean ended,
                         String endReason) {

        /** 消息列表，忽略时间戳 —— 恢复历史时最常用的形态 */
        public List<ChatMessage> messages() {
            return entries.stream().map(Entry::message).toList();
        }

        public int messageCount() {
            return entries.size();
        }
    }
}
