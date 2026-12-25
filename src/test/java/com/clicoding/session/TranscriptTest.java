package com.clicoding.session;

import com.clicoding.agent.CompactResult;
import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.ToolCall;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Transcript 的测试。
 *
 * <p><b>重点不在"正常能跑"，而在三种异常场景：</b>
 * <ol>
 *   <li>写入过程中崩溃 —— 最后一行变成半截，前面的必须完好</li>
 *   <li>文件被外部改动 —— 中间行损坏，必须报警而不是静默</li>
 *   <li>删除与回滚 —— 只追加的日志怎么表达"这条不算了"</li>
 * </ol>
 * 这三种都是"不报错但行为不对"的类型，只能靠测试钉住。
 */
class TranscriptTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TS = "2026-09-22T10:00:00+08:00";

    @TempDir
    Path tempDir;

    private Path file() {
        return tempDir.resolve("20260922-100000-a1b2.jsonl");
    }

    private static SessionMeta meta() {
        return SessionMeta.create("20260922-100000-a1b2", "deepseek-chat", Path.of("."));
    }

    // ------------------------------------------------------------------
    // 写入与读回
    // ------------------------------------------------------------------

    /**
     * <b>今天最重要的一条测试。</b>
     *
     * <p>它钉住的是"存储格式与协议格式解耦"这个决策：
     * {@link ToolCall} 在 API 报文里是嵌套的（{@code function:{name,arguments}}），
     * 而我们的存储格式是扁平的。如果哪天有人"顺手"把存储改成直接复用
     * {@code ChatMessage} 的 Jackson 映射，这条测试立刻会红 ——
     * 因为那种写法<b>序列化得出来、反序列化不回来</b>。
     */
    @Test
    void roundTripsEveryMessageShape() throws IOException {
        try (Transcript t = Transcript.open(file(), meta(), List.of())) {
            t.onAppend(ChatMessage.system("系统提示"));
            t.onAppend(ChatMessage.user("第一句\n带换行的内容"));
            t.onAppend(ChatMessage.assistantToolCalls(List.of(
                    new ToolCall("call_1", "read_file", "{\"path\":\"pom.xml\"}"))));
            t.onAppend(ChatMessage.tool("call_1", "文件内容"));
            t.onAppend(ChatMessage.assistant("好的"));
        }

        Transcript.Loaded loaded = Transcript.read(file());
        assertEquals(5, loaded.messageCount(), "五条消息都应原样读回");

        assertEquals("第一句\n带换行的内容", loaded.messages().get(1).content(),
                "换行必须原样保留");

        ChatMessage withCalls = loaded.messages().get(2);
        assertTrue(withCalls.hasToolCalls(), "工具调用请求必须能读回来");
        assertEquals("read_file", withCalls.toolCalls().get(0).name());
        assertEquals("{\"path\":\"pom.xml\"}", withCalls.toolCalls().get(0).arguments(),
                "arguments 是未解析的原始字符串，必须一字不差");
        assertEquals("call_1", withCalls.toolCalls().get(0).id());

        assertEquals("call_1", loaded.messages().get(3).toolCallId(),
                "tool 消息的配对 id 必须保留 —— 丢了模型就彻底懵了");

        assertTrue(loaded.problems().isEmpty(), "正常读回不该有任何问题");
    }

    /**
     * 一条记录必须恰好一行。
     *
     * <p>测试手法是<b>数原始文本里的换行符个数</b>，而不是数"读出来的行数" ——
     * 后者会被各种读取器对 {@code \r} 的处理差异干扰，前者是文件的客观事实。
     */
    @Test
    void everyRecordOccupiesExactlyOneLine() throws IOException {
        try (Transcript t = Transcript.open(file(), meta(), List.of())) {
            t.onAppend(ChatMessage.user("第一行\n第二行\r第三行\r\n第四行"));
            t.onAppend(ChatMessage.assistant("回复里也有\n换行"));
        }

        String raw = Files.readString(file(), StandardCharsets.UTF_8);
        long newlines = raw.chars().filter(c -> c == '\n').count();
        // session + 2 条 message + end = 4 行
        assertEquals(4, newlines, "消息内容里的换行必须被转义，不能真的换行");
    }

    /**
     * 时间戳属于"记录的外层信封"，绝不能渗进发给模型的消息里。
     *
     * <p>渗进去的代价是每条消息每轮都多带一个服务端不认识的字段 ——
     * 白付 token，还得指望服务端继续容忍。这正是 Day 4 那个
     * {@code "empty":false} 的翻版，所以要用测试钉住。
     */
    @Test
    void timestampStaysOnTheEnvelopeNotInTheMessage() throws IOException {
        try (Transcript t = Transcript.open(file(), meta(), List.of())) {
            t.onAppend(ChatMessage.user("你好"));
        }

        String raw = Files.readString(file(), StandardCharsets.UTF_8);
        assertTrue(raw.contains("\"ts\""), "外层应该有记录时间");

        JsonNode messageNode = MAPPER.readTree(raw.lines().skip(1).findFirst().orElseThrow())
                .get("message");
        assertFalse(messageNode.has("ts"), "消息对象里不该有时间戳");
        assertFalse(messageNode.has("empty"), "不该有 JavaBean 约定泄漏出来的字段");
    }

    /** 时间戳不重写：恢复时搬过去的旧消息要保持原本的时间 */
    @Test
    void seededMessagesKeepTheirOriginalTimestamp() throws IOException {
        List<Transcript.Entry> seed = List.of(
                new Transcript.Entry(ChatMessage.user("旧消息"), "2020-01-01T00:00:00+08:00"));

        try (Transcript t = Transcript.open(file(), meta(), seed)) {
            // 只为把 seed 写下去
        }

        String raw = Files.readString(file(), StandardCharsets.UTF_8);
        assertTrue(raw.contains("2020-01-01T00:00:00+08:00"),
                "恢复时不该把历史的时间戳改成'现在' —— 时间线是事实");
    }

    // ------------------------------------------------------------------
    // 崩溃恢复
    // ------------------------------------------------------------------

    /**
     * <b>核心场景：写到一半断电。</b>
     *
     * <p>最后一行会是半截 JSON。这不是损坏，是这套格式<b>已知且接受</b>的代价，
     * 所以必须安静地跳过 —— 否则每次强制关闭程序都会产生一堆噪音警告。
     *
     * <p>同时要保证：<b>它前面的每一行都完好无损</b>。
     */
    @Test
    void truncatedLastLineIsSkippedQuietly() throws IOException {
        Files.writeString(file(), """
                {"type":"session","id":"s1","version":1,"model":"m","cwd":".","app":"clicoding","startedAt":"%s"}
                {"type":"message","ts":"%s","message":{"role":"user","content":"第一句"}}
                {"type":"message","ts":"%s","message":{"role":"assistant","content":"回复"}}
                {"type":"message","ts":"%s","message":{"role":"user","cont
                """.formatted(TS, TS, TS, TS), StandardCharsets.UTF_8);

        Transcript.Loaded loaded = Transcript.read(file());

        assertEquals(2, loaded.messageCount(), "半截行之前的内容必须全部读出来");
        assertEquals("第一句", loaded.messages().get(0).content());
        assertEquals("回复", loaded.messages().get(1).content());

        assertEquals(1, loaded.problems().size());
        assertTrue(loaded.problems().get(0).contains("最后一行不完整"),
                "应该说明这是崩溃残留而不是损坏，实际：" + loaded.problems().get(0));
        assertFalse(loaded.ended(), "没有 end 记录 → 上次不是正常结束");
    }

    /** 最后一行是完整的空行时，不算"截断" —— 空行本来就该忽略 */
    @Test
    void trailingBlankLinesAreNotProblems() throws IOException {
        Files.writeString(file(), """
                {"type":"session","id":"s1","version":1,"model":"m","cwd":".","app":"clicoding","startedAt":"%s"}
                {"type":"message","ts":"%s","message":{"role":"user","content":"你好"}}

                """.formatted(TS, TS), StandardCharsets.UTF_8);

        Transcript.Loaded loaded = Transcript.read(file());
        assertEquals(1, loaded.messageCount());
        assertTrue(loaded.problems().isEmpty(), "空行不是问题，不该报警");
    }

    /**
     * <b>【R3-P2-1】同一个文件，两条读法必须给出同一套口径。</b>
     *
     * <p>崩溃残留（最后一行截断）在 {@code read()} 里是被<b>刻意定义为
     * "已知且可接受的损失"</b>的 —— 注释写明"报警会产生噪音"。
     * 而 {@code summarize()} 曾经不区分，任何解析失败都记一句
     * "存在无法解析的行，该会话可能不完整"。
     *
     * <p>后果是：<b>每一个正常崩溃过的会话，在 {@code /sessions} 列表里都顶着一行黄字</b>，
     * 措辞还比真相更吓人。而列表上本来就有"中断"标记在表达同一件事。
     *
     * <p>修法是"延迟定性"：解析失败时先不下结论，等读到下一行内容再判断 ——
     * 后面还有内容就是真损坏，读到文件尾就是崩溃残留。
     */
    @Test
    void summaryStaysSilentAboutTruncatedLastLine() throws IOException {
        Files.writeString(file(), """
                {"type":"session","id":"s1","version":1,"model":"m","cwd":".","app":"clicoding","startedAt":"%s"}
                {"type":"message","ts":"%s","message":{"role":"user","content":"第一句"}}
                {"type":"message","ts":"%s","message":{"role":"user","cont
                """.formatted(TS, TS, TS), StandardCharsets.UTF_8);

        Transcript.Loaded loaded = Transcript.read(file());
        Transcript.Summary summary = Transcript.summarize(file());

        assertEquals(loaded.messageCount(), summary.messageCount(), "两条路径的条数必须一致");

        // 详情路径该报告 —— 恢复时用户需要知道"上一次是崩的"
        assertEquals(1, loaded.problems().size());
        assertTrue(loaded.problems().get(0).contains("最后一行不完整"),
                "实际：" + loaded.problems());

        // 概览路径该安静 —— 列表上的"中断"标记已经表达了同一件事
        assertTrue(summary.problems().isEmpty(),
                "崩溃残留不该在列表里多顶一行黄字，实际：" + summary.problems());
    }

    /** 但中间行损坏是另一回事：两条路径都必须报警，概览也不例外 */
    @Test
    void summaryReportsCorruptedMiddleLine() throws IOException {
        Files.writeString(file(), """
                {"type":"session","id":"s1","version":1,"model":"m","cwd":".","app":"clicoding","startedAt":"%s"}
                {"type":"message","ts":"%s","message":{"role":"assistant","content":"一"}}
                这里被谁手工改坏了
                {"type":"message","ts":"%s","message":{"role":"user","content":"二"}}
                """.formatted(TS, TS, TS), StandardCharsets.UTF_8);

        Transcript.Loaded loaded = Transcript.read(file());
        Transcript.Summary summary = Transcript.summarize(file());

        assertEquals(2, loaded.messageCount());
        assertEquals(2, summary.messageCount());

        assertTrue(loaded.problems().get(0).contains("第 3 行"), "实际：" + loaded.problems());
        assertFalse(summary.problems().isEmpty(), "中间行损坏在列表里也要能让用户看见");
        assertTrue(summary.problems().get(0).contains("第 3 行"),
                "而且要指出行号，实际：" + summary.problems());
    }

    /** 文件末尾连着几行残片时，它们整体仍然算"崩溃残留"，不该被误报成损坏 */
    @Test
    void summaryTreatsTrailingRunOfBadLinesAsTruncation() throws IOException {
        Files.writeString(file(), """
                {"type":"session","id":"s1","version":1,"model":"m","cwd":".","app":"clicoding","startedAt":"%s"}
                {"type":"message","ts":"%s","message":{"role":"user","content":"好的"}}
                {"type":"mess
                {"type":"mess
                """.formatted(TS, TS), StandardCharsets.UTF_8);

        Transcript.Summary summary = Transcript.summarize(file());
        assertEquals(1, summary.messageCount());
        assertTrue(summary.problems().isEmpty(),
                "文件末尾连着几行残片仍然只是崩溃残留，实际：" + summary.problems());
    }

    /**
     * <b>中间行损坏必须报警。</b>
     *
     * <p>不是最后一行却读不懂，说明文件被外部改动过。<b>绝不能静默跳过</b>：
     * 用户会以为历史是完整的，而模型看到的是一段中间缺了一块的对话 ——
     * 症状是"它怎么突然忘了刚才说的"，且无从排查。
     */
    @Test
    void corruptedMiddleLineIsReported() throws IOException {
        Files.writeString(file(), """
                {"type":"session","id":"s1","version":1,"model":"m","cwd":".","app":"clicoding","startedAt":"%s"}
                {"type":"message","ts":"%s","message":{"role":"user","content":"第一条"}}
                这里被谁手工改坏了
                {"type":"message","ts":"%s","message":{"role":"assistant","content":"第三条"}}
                """.formatted(TS, TS, TS), StandardCharsets.UTF_8);

        Transcript.Loaded loaded = Transcript.read(file());

        assertEquals(2, loaded.messageCount(), "坏行之外的内容仍然要读出来");
        assertEquals(1, loaded.problems().size());
        String problem = loaded.problems().get(0);
        assertTrue(problem.contains("第 3 行"), "要指出具体行号，实际：" + problem);
        assertTrue(problem.contains("外部修改"), "要说明这是异常情况，实际：" + problem);
    }

    /**
     * 未知的记录类型要跳过而不是报错 —— 旧版本读新版本写的文件不该直接失败。
     *
     * <p>（这个测试用的示例类型 <b>Day 11 之前</b>写的是 {@code "compact"}，
     * 当时它确实是"未来才有的类型"。Day 11 真的把它加进来了，
     * 于是这个测试失败 —— 因为示例已经不再是"未知类型"了。
     * <b>这恰好证明了向前兼容机制是有效的：新版本认识它，旧版本跳过它。</b>
     * 现在换成一个真正还不存在的类型名。）
     */
    @Test
    void unknownRecordTypeIsTolerated() throws IOException {
        Files.writeString(file(), """
                {"type":"session","id":"s1","version":1,"model":"m","cwd":".","app":"clicoding","startedAt":"%s"}
                {"type":"message","ts":"%s","message":{"role":"user","content":"你好"}}
                {"type":"not-yet-invented","ts":"%s","payload":"某个未来版本的记录类型"}
                {"type":"message","ts":"%s","message":{"role":"assistant","content":"回复"}}
                """.formatted(TS, TS, TS, TS), StandardCharsets.UTF_8);

        Transcript.Loaded loaded = Transcript.read(file());

        assertEquals(2, loaded.messageCount(), "未知类型不该影响其它记录");
        assertTrue(loaded.problems().stream().anyMatch(p -> p.contains("未知的记录类型")),
                "但要说明跳过了什么：" + loaded.problems());
    }

    /** 一个字节坏掉不该让整份历史读不出来（解码用替换策略，不是抛异常） */
    @Test
    void invalidUtf8DoesNotKillTheWholeFile() throws IOException {
        byte[] head = ("""
                {"type":"session","id":"s1","version":1,"model":"m","cwd":".","app":"clicoding","startedAt":"%s"}
                """.formatted(TS)).getBytes(StandardCharsets.UTF_8);
        byte[] bad = "{\"type\":\"message\",\"ts\":\"t\",\"message\":{\"role\":\"user\",\"content\":\""
                .getBytes(StandardCharsets.UTF_8);
        byte[] garbage = {(byte) 0xFF, (byte) 0xFE};   // 不是合法的 UTF-8 序列
        byte[] tail = "\"}}".getBytes(StandardCharsets.UTF_8);

        byte[] all = new byte[head.length + bad.length + garbage.length + tail.length];
        System.arraycopy(head, 0, all, 0, head.length);
        System.arraycopy(bad, 0, all, head.length, bad.length);
        System.arraycopy(garbage, 0, all, head.length + bad.length, garbage.length);
        System.arraycopy(tail, 0, all, head.length + bad.length + garbage.length, tail.length);
        Files.write(file(), all);

        // 不该抛异常
        Transcript.Loaded loaded = Transcript.read(file());
        assertEquals(1, loaded.messageCount(), "非法字节被替换成 U+FFFD，消息本身仍然可读");
    }

    // ------------------------------------------------------------------
    // 事件溯源：用追加表达删除
    // ------------------------------------------------------------------

    /** /clear 在文件里是一条事件，恢复时重放到它就把之前收集的消息丢掉 */
    @Test
    void clearEventDiscardsEarlierMessages() throws IOException {
        try (Transcript t = Transcript.open(file(), meta(), List.of())) {
            t.onAppend(ChatMessage.user("清空前说的"));
            t.onAppend(ChatMessage.assistant("清空前答的"));
            t.onClear();
            t.onAppend(ChatMessage.user("清空后说的"));
        }

        Transcript.Loaded loaded = Transcript.read(file());
        assertEquals(1, loaded.messageCount());
        assertEquals("清空后说的", loaded.messages().get(0).content());

        // 【关键】文件里并没有"删掉"任何东西 —— 只追加的日志靠事件表达删除。
        // 这让"这条消息什么时候消失的"永远有据可查
        long messageLines = Files.readAllLines(file()).stream()
                .filter(line -> line.contains("\"type\":\"message\""))
                .count();
        assertEquals(3, messageLines, "三条消息都还留在文件里，被丢弃只是重放的结果");
    }

    /** 请求失败回滚：文件里那条提问还在，靠一条 rollback 事件把它抵消掉 */
    @Test
    void rollbackEventPopsLastMessage() throws IOException {
        try (Transcript t = Transcript.open(file(), meta(), List.of())) {
            t.onAppend(ChatMessage.user("会失败的一问"));
            t.onRollbackLast();
        }

        Transcript.Loaded loaded = Transcript.read(file());
        assertEquals(0, loaded.messageCount(), "重放到 rollback 时最后一条被弹出");
        assertTrue(loaded.problems().isEmpty(), "正常的回滚不该算问题");
    }

    /** 没有可回滚内容时要说一声，而不是静默 */
    @Test
    void rollbackWithoutAnythingToPopIsReported() throws IOException {
        Files.writeString(file(), """
                {"type":"session","id":"s1","version":1,"model":"m","cwd":".","app":"clicoding","startedAt":"%s"}
                {"type":"rollback","ts":"%s"}
                """.formatted(TS, TS), StandardCharsets.UTF_8);

        Transcript.Loaded loaded = Transcript.read(file());
        assertEquals(1, loaded.problems().size());
        assertTrue(loaded.problems().get(0).contains("没有可回滚"));
    }

    // ------------------------------------------------------------------
    // 压缩记录（Day 11）
    // ------------------------------------------------------------------

    /**
     * <b>【R4-P2-1 回归】"只瘦身、没摘要"是一种合法结果，不能让它把 summaries() 搞崩。</b>
     *
     * <p>{@code CompactResult} 明确把"summary == null + trimmedCount > 0"
     * 定义成有效结果（表示占用已经被工具瘦身降下来了、不必再丢消息）。
     * 而 {@code summaries} 里的 null 会让 {@code List.copyOf} 抛 NPE ——
     * 它<b>拒绝 null 元素</b>。
     *
     * <p>落盘路径本来就不受影响（null 被写成空串、读回时被过滤掉），
     * 但<b>活对象的 API 契约必须和落盘路径一致</b>：
     * {@code Conversation.compact} 判了空，{@code Transcript} 也不能漏。
     */
    @Test
    void survivesTrimOnlyCompaction() throws IOException {
        try (Transcript t = Transcript.open(file(), meta(), List.of())) {
            // summary=null（没有摘要）+ trimmedCount=3（瘦身了三条）
            t.onCompact(new CompactResult(null, List.of(), 0, 5000, 100, false, 3));

            assertDoesNotThrow(t::summaries, "只瘦身的结果不该让 summaries() 抛异常");
            assertTrue(t.summaries().isEmpty(), "没有摘要就是没有");
        }
    }

    /** 正常的压缩记录要能被重放出来 */
    @Test
    void replaysCompactRecords() throws IOException {
        Files.writeString(file(), """
                {"type":"session","id":"s1","version":1,"model":"m","cwd":".","app":"clicoding","startedAt":"%s"}
                {"type":"message","ts":"%s","message":{"role":"user","content":"被压掉的"}}
                {"type":"compact","ts":"%s","summary":"[摘要] 前面聊过一件事","dropped":1}
                {"type":"message","ts":"%s","message":{"role":"assistant","content":"留下的"}}
                """.formatted(TS, TS, TS, TS), StandardCharsets.UTF_8);

        Transcript.Loaded loaded = Transcript.read(file());

        assertEquals(1, loaded.messageCount(), "dropped=1 应当丢掉第一条");
        assertEquals("留下的", loaded.messages().get(0).content());
        assertEquals(1, loaded.summaries().size());
        assertEquals("[摘要] 前面聊过一件事", loaded.summaries().get(0));
    }

    /**
     * <b>【R4-P2-2 回归】继承来的摘要必须落盘。</b>
     *
     * <p>恢复的产物是<b>一个新文件</b>。如果摘要只在内存里活着，
     * 那么第二次恢复时它就不见了 —— 而被它代表的那几十条消息
     * 也不在新文件里，模型会看到一个"从中间开始"的对话。
     *
     * <p>检验方法很直接：把摘要接过来之后，<b>直接从文件里读</b>，
     * 看它是不是真的写下去了。
     */
    @Test
    void inheritedSummariesAreWrittenToDisk() throws IOException {
        try (Transcript t = Transcript.open(file(), meta(), List.of())) {
            t.inheritSummaries(List.of("[摘要] 前面的历史"));

            Transcript.Loaded reloaded = Transcript.read(t.file());
            assertEquals(1, reloaded.summaries().size(),
                    "继承来的摘要必须写进文件 —— 否则第二次恢复就丢了");
            assertEquals("[摘要] 前面的历史", reloaded.summaries().get(0));
            assertEquals(0, reloaded.messageCount(), "继承摘要不该动消息");
        }
    }

    /**
     * <b>【R5-P2-1 回归】{@code clear} 事件也要把摘要清掉。</b>
     *
     * <p>只改 {@code Conversation.clear()} 是不够的 —— 恢复时摘要会
     * <b>从文件里"复活"</b>（读路径是靠重放 compact 记录恢复摘要的），
     * 于是那次清空白做了。<b>两条路径必须一起改，改一条等于没改。</b>
     */
    @Test
    void clearEventAlsoDiscardsSummaries() throws IOException {
        Files.writeString(file(), """
                {"type":"session","id":"s1","version":1,"model":"m","cwd":".","app":"clicoding","startedAt":"%s"}
                {"type":"message","ts":"%s","message":{"role":"user","content":"被压掉又清空的"}}
                {"type":"compact","ts":"%s","summary":"[摘要] 这段不该复活","dropped":1}
                {"type":"message","ts":"%s","message":{"role":"assistant","content":"中间那句"}}
                {"type":"clear","ts":"%s"}
                {"type":"message","ts":"%s","message":{"role":"user","content":"清空后说的"}}
                """.formatted(TS, TS, TS, TS, TS, TS), StandardCharsets.UTF_8);

        Transcript.Loaded loaded = Transcript.read(file());

        assertEquals(0, loaded.summaries().size(),
                "clear 之后摘要不该从文件里复活");
        assertEquals(1, loaded.messageCount(), "消息也要清干净");
        assertEquals("清空后说的", loaded.messages().get(0).content());
    }

    /** 继承的摘要 dropped=0 —— 那批消息已经随 seed 搬过来了，不能重放时再丢一次 */
    @Test
    void inheritedSummaryDoesNotDropMessages() throws IOException {
        Files.writeString(file(), """
                {"type":"session","id":"s1","version":1,"model":"m","cwd":".","app":"clicoding","startedAt":"%s"}
                {"type":"message","ts":"%s","message":{"role":"user","content":"要保留的"}}
                {"type":"compact","ts":"%s","summary":"[摘要]","dropped":0,"inherited":true}
                """.formatted(TS, TS, TS), StandardCharsets.UTF_8);

        Transcript.Loaded loaded = Transcript.read(file());

        assertEquals(1, loaded.messageCount(), "dropped=0 不该丢任何消息");
        assertEquals("要保留的", loaded.messages().get(0).content());
    }

    // ------------------------------------------------------------------
    // 收尾与概览
    // ------------------------------------------------------------------

    @Test
    void endRecordMarksCleanShutdown() throws IOException {
        try (Transcript t = Transcript.open(file(), meta(), List.of())) {
            t.onAppend(ChatMessage.user("你好"));
        }

        Transcript.Loaded loaded = Transcript.read(file());
        assertTrue(loaded.ended(), "close() 应该写下 end 记录");
        assertEquals("exit", loaded.endReason());
    }

    @Test
    void withoutEndRecordTheSessionCountsAsUnfinished() throws IOException {
        try (Transcript t = Transcript.open(file(), meta(), List.of())) {
            t.onAppend(ChatMessage.user("你好"));
        }
        // 手工去掉 end 行，模拟"程序被强杀"
        List<String> lines = Files.readAllLines(file()).stream()
                .filter(line -> !line.contains("\"type\":\"end\""))
                .toList();
        Files.write(file(), lines);

        Transcript.Loaded loaded = Transcript.read(file());
        assertFalse(loaded.ended(), "没有 end 记录 → 未被正常收尾");
    }

    /** 同一个文件只能开一次写入口 —— 撞名时宁可失败，也不要覆盖一份已有会话 */
    @Test
    void refusesToOverwriteAnExistingFile() throws IOException {
        try (Transcript ignored = Transcript.open(file(), meta(), List.of())) {
            assertThrows(IOException.class, () -> Transcript.open(file(), meta(), List.of()),
                    "文件已存在时必须报错，绝不能覆盖");
        }
    }

    /** 概览只读必要信息，但要和详情读到的一致 */
    @Test
    void summaryMatchesDetail() throws IOException {
        try (Transcript t = Transcript.open(file(), meta(), List.of())) {
            t.onAppend(ChatMessage.user("把 ConfigLoader 重构一下"));
            t.onAppend(ChatMessage.assistant("好的"));
            t.onAppend(ChatMessage.user("再顺手加个测试"));
        }

        Transcript.Summary summary = Transcript.summarize(file());
        Transcript.Loaded loaded = Transcript.read(file());

        assertEquals(loaded.messageCount(), summary.messageCount(), "概览的条数不能和详情对不上");
        assertEquals("把 ConfigLoader 重构一下", summary.preview());
        assertNotNull(summary.meta());
        assertEquals("deepseek-chat", summary.meta().model());
        assertTrue(summary.ended());
    }

    /** 概览也要重放 clear —— 概览可以便宜，但不能骗人 */
    @Test
    void summaryHonoursClearEvent() throws IOException {
        try (Transcript t = Transcript.open(file(), meta(), List.of())) {
            t.onAppend(ChatMessage.user("一"));
            t.onAppend(ChatMessage.assistant("二"));
            t.onClear();
        }
        assertEquals(0, Transcript.summarize(file()).messageCount());
    }

    // ------------------------------------------------------------------
    // 落盘故障
    // ------------------------------------------------------------------

    /**
     * 落盘失败不该打断对话，但必须能被查到。
     *
     * <p>用注入一个必定失败的 Writer 来构造场景，而不是去真实文件系统上
     * 制造"磁盘满"—— 后者既不可移植（Windows 上文件被占用时连目录都搬不动），
     * 也无法断言到具体分支。
     */
    @Test
    void ioFailureIsRecordedNotThrown() {
        Transcript t = Transcript.openForTesting(file(), meta(), new FailingWriter());

        // 【核心断言】不该抛异常 —— 用户正在和模型交互，
        // 磁盘满了是"少了一份记录"，不是"任务失败"
        t.onAppend(ChatMessage.user("这条写不进去了"));

        assertTrue(t.hasFault(), "故障必须被记录下来，不能静默丢失");
        assertTrue(t.fault().contains("磁盘已满"), "实际：" + t.fault());
        assertTrue(t.isClosed(), "失败后应停止写入，避免每一轮都重复失败刷屏");

        // 后续写入静默跳过，同样不抛
        t.onAppend(ChatMessage.user("第二条"));
        t.close("exit");
    }

    // ------------------------------------------------------------------
    // 内存状态与文件内容的一致性（端到端跑出来的缺陷）
    // ------------------------------------------------------------------

    /**
     * <b>【回归】写入后 messageCount 必须跟着涨。</b>
     *
     * <p>它曾经永远返回 0 —— 因为那个字段表示的是"从旧文件恢复出来的历史"，
     * 而新建会话时它是空的，{@code onAppend} 又只写文件、不更新它。
     *
     * <p>症状是退出时打印"本次会话已保存（0 条消息）"，而文件里明明有几十条。
     * <b>不报错、不影响功能，只是所有基于它的判断都是错的。</b>
     * 抓到它的是真跑一次对话，不是任何一个单测 ——
     * 因为单测习惯直接读文件验证内容，很少回头问对象"你以为你存了多少"。
     */
    @Test
    void messageCountTracksAppends() throws IOException {
        try (Transcript t = Transcript.open(file(), meta(), List.of())) {
            assertEquals(0, t.messageCount(), "新会话开始时是空的");

            t.onAppend(ChatMessage.user("一"));
            assertEquals(1, t.messageCount());

            t.onAppend(ChatMessage.assistant("二"));
            assertEquals(2, t.messageCount());

            t.onClear();
            assertEquals(0, t.messageCount(), "清空后计数要归零");

            t.onAppend(ChatMessage.user("三"));
            assertEquals(1, t.messageCount());

            t.onRollbackLast();
            assertEquals(0, t.messageCount(), "回滚后计数也要跟着退");
        }
    }

    /** 内存里记的历史必须和文件里的一模一样 —— 对不上说明某个判断建立在假前提上 */
    @Test
    void entriesStayConsistentWithTheFile() throws IOException {
        try (Transcript t = Transcript.open(file(), meta(), List.of())) {
            t.onAppend(ChatMessage.user("一"));
            t.onAppend(ChatMessage.assistant("二"));
            t.onAppend(ChatMessage.user("三"));

            Transcript.Loaded loaded = Transcript.read(t.file());
            assertEquals(loaded.messageCount(), t.messageCount());
            assertEquals(loaded.messages(),
                    t.entries().stream().map(Transcript.Entry::message).toList(),
                    "内存里的历史与文件里的应该逐条相同");
        }
    }

    /** 写不下去的消息不该被算作"已存储"：内存状态描述的是已经落盘的现实 */
    @Test
    void failedAppendsAreNotCounted() {
        Transcript t = Transcript.openForTesting(file(), meta(), new FailingWriter());
        t.onAppend(ChatMessage.user("写不进去的"));

        assertTrue(t.hasFault());
        assertEquals(0, t.messageCount(), "没写进文件的消息不该被算作已存储");
    }

    /** end 记录里的条数要和实际一致 —— 它将来会被用来快速判断会话规模 */
    @Test
    void endRecordReportsTheRealMessageCount() throws IOException {
        try (Transcript t = Transcript.open(file(), meta(), List.of())) {
            t.onAppend(ChatMessage.user("一"));
            t.onAppend(ChatMessage.assistant("二"));
        }

        JsonNode end = MAPPER.readTree(Files.readAllLines(file()).stream()
                .filter(line -> line.contains("\"type\":\"end\""))
                .findFirst()
                .orElseThrow());
        assertEquals(2, end.path("messages").asInt());
    }

    /**
     * 一个必定失败的 Writer，用来模拟磁盘满。
     *
     * <p><b>{@code flush()} 也必须覆写。</b> {@link BufferedWriter} 默认有 8KB 缓冲，
     * 我们每次只写一行（几十到几千字节），根本到不了底层的
     * {@code write(char[],int,int)} —— 只覆写它的话，故障永远不会触发，
     * 测试会以"故障没被记录"的形式失败。<b>这本身就是个值得记住的坑：
     * 缓冲区会把错误推迟到你没盯着的那一层。</b>
     */
    private static final class FailingWriter extends BufferedWriter {
        FailingWriter() {
            super(Writer.nullWriter());
        }

        @Override
        public void write(char[] cbuf, int off, int len) throws IOException {
            throw new IOException("磁盘已满（测试模拟）");
        }

        @Override
        public void flush() throws IOException {
            throw new IOException("磁盘已满（测试模拟）");
        }
    }

    // ------------------------------------------------------------------
    // 打开失败的边界
    // ------------------------------------------------------------------

    /** 目标路径是一个已存在的目录时，open 要抛出异常而不是悄悄失败 */
    @Test
    void openOnADirectoryFails() throws IOException {
        Path dir = tempDir.resolve("not-a-file");
        Files.createDirectories(dir);

        assertThrows(IOException.class, () -> Transcript.open(dir, meta(), List.of()));
    }

    // ------------------------------------------------------------------
    // 权限加固（R3-P3-5）
    // ------------------------------------------------------------------

    /**
     * <b>【R3-P3-5】会话文件只有属主能读写。</b>
     *
     * <p>会话记录里存的不只是聊天内容 —— 还有 {@code read_file} 读过的文件原文，
     * 那可能是 {@code .env}、配置文件、带测试数据的 SQL。
     * 而文件默认按 umask 创建（通常 0644），<b>同机其他用户可以直接读走</b>。
     *
     * <p>"提醒用户注意"和"让文件本身打不开"是两回事：
     * 前者靠自觉，后者靠机制。
     *
     * <p>Windows 没有 POSIX 权限模型，这条测试在那里会 skip 而不是 fail ——
     * 加固是加分项，不是功能前提（见 {@code PrivateFiles} 的类注释）。
     */
    @Test
    void transcriptFileIsOwnerOnly() throws IOException {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
                "非 POSIX 平台（Windows）没有这套权限模型");

        try (Transcript t = Transcript.open(file(), meta(), List.of())) {
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    Files.getPosixFilePermissions(t.file()),
                    "会话文件不该对同机其他用户可读");
        }
    }
}
