package com.clicoding.session;

import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.Role;
import com.clicoding.llm.ToolCall;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SessionStore 的测试。
 *
 * <p>重点在"目录怎么定"和"恢复做了什么"这两件事上：
 * 前者关系到不同项目的历史会不会互相污染，后者关系到崩溃后的历史能不能用。
 */
class SessionStoreTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TS = "2026-09-22T10:00:00+08:00";

    @TempDir
    Path tempDir;

    private Path projectsRoot() {
        return tempDir.resolve("projects");
    }

    private Path workspace() {
        return tempDir.resolve("work");
    }

    private SessionStore store() throws IOException {
        return SessionStore.at(projectsRoot(), workspace());
    }

    // ------------------------------------------------------------------
    // 目录名的生成
    // ------------------------------------------------------------------

    /** 目录名要能让人一眼认出是哪个项目 —— 用户清理磁盘时要看得懂 */
    @Test
    void slugIsHumanReadable() {
        String slug = SessionStore.slugify("F:\\JavaStudy\\CliCoding");
        assertEquals("F--JavaStudy-CliCoding", slug);
    }

    /** 首尾的横线要去掉，否则 Unix 路径会产生 "-home-user-proj" 这种别扭的名字 */
    @Test
    void slugTrimsLeadingAndTrailingDashes() {
        String slug = SessionStore.slugify("/home/user/proj");
        assertEquals("home-user-proj", slug);
    }

    /** 中文等非 ASCII 字符直接换成横线：保留它们会让目录在别的工具里显示成乱码 */
    @Test
    void slugReplacesNonAsciiWithDashes() {
        String slug = SessionStore.slugify("/home/用户/项目");
        assertEquals("home", slug);
    }

    /**
     * 路径全是不认识的字符时也要有个能用的名字。
     *
     * <p>没有这个兜底的话，slug 会是空串，目录就变成了 projectsRoot 本身 ——
     * 所有会话文件直接堆在 projects 根目录下，和别的项目混在一起。
     */
    @Test
    void slugNeverBecomesEmpty() {
        assertEquals("project", SessionStore.slugify("/中文/路径"));
    }

    /** 超长路径要截断，否则会撞上文件系统的单段名长度上限 */
    @Test
    void slugIsTruncatedWhenTooLong() {
        String longPath = "/home/" + "a".repeat(300);
        String slug = SessionStore.slugify(longPath);
        assertTrue(slug.length() <= 80 + 1 + 8, "实际长度 " + slug.length());
        assertTrue(slug.startsWith("home-aaaa"));
    }

    /** 短哈希必须稳定 —— 同一个路径每次都要算出同一值，否则重启后会找不到自己的目录 */
    @Test
    void shortHashIsStable() {
        assertEquals(SessionStore.shortHash("F:\\a\\b"), SessionStore.shortHash("F:\\a\\b"));
        assertNotEquals(SessionStore.shortHash("F:\\a\\b"), SessionStore.shortHash("F:\\a\\c"));
    }

    // ------------------------------------------------------------------
    // 目录的定位
    // ------------------------------------------------------------------

    /** 同一个项目再次打开应当复用同一个目录，而不是每次新建 */
    @Test
    void sameWorkspaceReusesTheSameDirectory() throws IOException {
        Path first = store().projectDir();
        Path second = store().projectDir();
        assertEquals(first, second);
    }

    /** 不同项目必须彼此隔离 —— 否则 --resume 会列出你在别的项目里说过的话 */
    @Test
    void differentWorkspacesGetDifferentDirectories() throws IOException {
        SessionStore a = SessionStore.at(projectsRoot(), tempDir.resolve("proj-a"));
        SessionStore b = SessionStore.at(projectsRoot(), tempDir.resolve("proj-b"));
        assertNotEquals(a.projectDir(), b.projectDir());
    }

    /**
     * <b>slug 撞名时不能共用目录。</b>
     *
     * <p>{@code x-y/z} 和 {@code x/y-z} 替换字符后会得到同一个名字。
     * 直接信任这个名字，等于让两个项目的历史混进同一个目录 ——
     * 而这恰恰是"标记文件 + 哈希后缀"要防的事。
     */
    @Test
    void collidingSlugsAreSeparatedByMarkerCheck() throws IOException {
        Path a = tempDir.resolve("x-y").resolve("z");
        Path b = tempDir.resolve("x").resolve("y-z");

        assertEquals(SessionStore.slugify(a.toString()), SessionStore.slugify(b.toString()),
                "前提：这两个路径替换字符后确实同名");

        Path dirA = SessionStore.at(projectsRoot(), a).projectDir();
        Path dirB = SessionStore.at(projectsRoot(), b).projectDir();

        assertNotEquals(dirA, dirB, "撞名时必须分开，否则两个项目的历史会互相污染");
        assertTrue(dirB.getFileName().toString().endsWith(SessionStore.shortHash(b.toString())),
                "分开的办法是加上路径哈希，实际：" + dirB.getFileName());
    }

    /**
     * 标记文件要记下真实路径，它是下次判断"这个目录是不是我"的唯一依据。
     *
     * <p>断言的是<b>解析出来的值</b>，不是文件里的原始文本 ——
     * JSON 里的反斜杠是转义的（{@code C:\\Users\\...}），
     * 拿原始文本去比对未转义的路径必然对不上。
     * <b>检查序列化的结果，要检查它的语义，而不是它的字节。</b>
     */
    @Test
    void projectDirRecordsItsRealPath() throws IOException {
        SessionStore store = store();
        Path marker = store.projectDir().resolve("project.json");

        assertTrue(Files.isRegularFile(marker), "应该写下 project.json");
        JsonNode root = MAPPER.readTree(Files.readString(marker, StandardCharsets.UTF_8));
        assertEquals(workspace().toAbsolutePath().normalize().toString(),
                root.path("path").asText());
    }

    // ------------------------------------------------------------------
    // 创建与列表
    // ------------------------------------------------------------------

    @Test
    void createMakesAFileWithSessionHeader() throws IOException {
        SessionStore store = store();
        Transcript t = store.create("deepseek-chat");

        assertTrue(Files.isRegularFile(t.file()));
        assertEquals(store.sessionsDir(), t.file().getParent());
        assertEquals("deepseek-chat", t.meta().model());
        t.close("exit");
    }

    /** id 形如 20260922-143012-a1b2：时间戳在前，ls 一下就是按时间排的 */
    @Test
    void sessionIdFormatIsSortable() {
        String id = SessionStore.newSessionId();
        assertTrue(id.matches("\\d{8}-\\d{6}-[0-9a-f]{4}"), "格式不对：" + id);
    }

    /**
     * <b>真正创建出来的会话，id 必须互不相同。</b>
     *
     * <p>这条测试的意义不在于"跑 100 次没撞" —— 它是在验证
     * {@code create()} 里那道存在性检查确实起作用了。
     * 只靠 4 位随机后缀的话，同一秒内高频创建是有真实碰撞概率的
     * （生日悖论：4 位十六进制下，200 次生成撞上的概率超过 20%），
     * 而 {@code Transcript.open} 用的是 {@code CREATE_NEW}，撞名会直接失败。
     *
     * <p>所以这里跑 100 次连续创建 —— 它们很可能落在同一秒内，
     * 正好把那条兜底路径走一遍。
     */
    @Test
    void createdSessionsAlwaysGetDistinctIds() throws IOException {
        SessionStore store = store();
        Set<String> ids = new HashSet<>();
        List<Transcript> opened = new ArrayList<>();

        for (int i = 0; i < 100; i++) {
            Transcript t = store.create("deepseek-chat");
            assertTrue(ids.add(t.meta().id()), "会话 id 撞了：" + t.meta().id());
            opened.add(t);
        }
        for (Transcript t : opened) {
            t.close("exit");
        }
        assertEquals(100, store.list().size(), "100 个会话都应该出现在列表里");
    }

    /** 列表要按时间倒序 —— 用户最可能恢复的是最近那个 */
    @Test
    void listReturnsNewestFirst() throws IOException {
        SessionStore store = store();
        writeSession(store, "20260101-100000-aaaa", "2026-01-01T10:00:00+08:00", "最早的一次");
        writeSession(store, "20260301-100000-bbbb", "2026-03-01T10:00:00+08:00", "最近的一次");

        List<SessionInfo> list = store.list();
        assertEquals(2, list.size());
        assertEquals("最近的一次", list.get(0).preview());
        assertEquals("最早的一次", list.get(1).preview());
    }

    /** 概览要能看出"这条是从哪来的"，所以摘要取第一条用户消息 */
    @Test
    void listCarriesPreviewAndCount() throws IOException {
        SessionStore store = store();
        writeSession(store, "20260101-100000-aaaa", TS, "帮我重构 ConfigLoader");

        SessionInfo info = store.latest();
        assertEquals("帮我重构 ConfigLoader", info.preview());
        assertEquals(1, info.messageCount());
        assertEquals("deepseek-chat", info.model());
        assertFalse(info.unfinished(), "有 end 记录就不算未完成");
    }

    /** 没有 end 记录 → 在列表里要标成"中断"，它解释了为什么历史戛然而止 */
    @Test
    void unfinishedSessionIsMarked() throws IOException {
        SessionStore store = store();
        Path file = store.sessionsDir().resolve("20260101-100000-aaaa.jsonl");
        Files.writeString(file, """
                {"type":"session","id":"20260101-100000-aaaa","version":1,"model":"deepseek-chat","cwd":".","app":"clicoding","startedAt":"%s"}
                {"type":"message","ts":"%s","message":{"role":"user","content":"正在聊天时被强杀了"}}
                """.formatted(TS, TS), StandardCharsets.UTF_8);

        SessionInfo info = store.latest();
        assertTrue(info.unfinished());
        assertEquals("正在聊天时被强杀了", info.preview());
    }

    /** 元数据损坏时列表仍然要能显示 —— 退回文件修改时间，而不是让它从列表里消失 */
    @Test
    void listSurvivesBrokenMetadata() throws IOException {
        SessionStore store = store();
        Path file = store.sessionsDir().resolve("broken.jsonl");
        Files.writeString(file, """
                这不是合法的 JSON
                {"type":"message","ts":"%s","message":{"role":"user","content":"还能看见"}}
                """.formatted(TS), StandardCharsets.UTF_8);

        List<SessionInfo> list = store.list();
        assertEquals(1, list.size(), "坏文件也要列出来，不能静默消失");
        assertEquals("还能看见", list.get(0).preview());
        assertTrue(list.get(0).unreadable(), "但要标记它有问题");
        assertFalse(list.get(0).problems().isEmpty());
    }

    // ------------------------------------------------------------------
    // 恢复
    // ------------------------------------------------------------------

    /** 恢复 = 读旧文件 + 新开文件 + 搬历史过去。新文件必须是自包含的 */
    @Test
    void resumeCopiesHistoryIntoANewFile() throws IOException {
        SessionStore store = store();
        Transcript old = store.create("deepseek-chat");
        old.onAppend(ChatMessage.user("第一句"));
        old.onAppend(ChatMessage.assistant("第一答"));
        old.close("exit");
        String oldId = old.meta().id();

        Transcript resumed = store.resume(oldId, "deepseek-chat");

        assertNotEquals(oldId, resumed.meta().id(), "恢复要新开一个会话文件");
        assertEquals(oldId, resumed.meta().resumedFrom(), "但要记下来源");
        assertEquals(2, resumed.messageCount(), "历史要搬过来");

        // 【关键】新文件是自包含的：把旧文件删掉，新文件仍然能读出完整历史
        Files.delete(old.file());
        Transcript.Loaded reloaded = Transcript.read(resumed.file());
        assertEquals(2, reloaded.messageCount());
        assertEquals("第一句", reloaded.messages().get(0).content());
        resumed.close("exit");
    }

    /**
     * <b>崩溃在"工具调用"和"工具结果"之间时的恢复。</b>
     *
     * <p>历史会以一条"声明要调用工具、却没有任何结果"的消息结尾。
     * 这种历史发不出去（服务端会因 tool_calls 与结果数量不匹配而拒绝），
     * 所以恢复时必须把这段残缺的尾巴丢掉。
     */
    @Test
    void resumeDropsDanglingToolCall() throws IOException {
        SessionStore store = store();
        Path file = store.sessionsDir().resolve("20260922-120000-beef.jsonl");
        Files.writeString(file, """
                {"type":"session","id":"20260922-120000-beef","version":1,"model":"deepseek-chat","cwd":".","app":"clicoding","startedAt":"%s"}
                {"type":"message","ts":"%s","message":{"role":"user","content":"读一下 pom.xml"}}
                {"type":"message","ts":"%s","message":{"role":"assistant","toolCalls":[{"id":"c1","name":"read_file","arguments":"{}"}]}}
                """.formatted(TS, TS, TS), StandardCharsets.UTF_8);

        Transcript resumed = store.resume("20260922-120000-beef", "deepseek-chat");

        assertEquals(1, resumed.messageCount(), "没有结果的工具调用请求必须被丢掉");
        assertEquals("读一下 pom.xml", resumed.entries().get(0).message().content(),
                "它前面的内容是完整的，要保留");
        assertTrue(resumed.problems().stream().anyMatch(p -> p.contains("工具调用")),
                "而且要说明丢了什么，实际：" + resumed.problems());

        // 新文件里也不能有那条悬空请求 —— 修剪发生在建文件【之前】
        Transcript.Loaded reloaded = Transcript.read(resumed.file());
        assertEquals(1, reloaded.messageCount());
        resumed.close("exit");
    }

    /** 连续的悬空请求（连着崩了几次）要一次退到干净位置 */
    @Test
    void resumeDropsConsecutiveDanglingToolCalls() throws IOException {
        SessionStore store = store();
        Path file = store.sessionsDir().resolve("20260922-120000-cafe.jsonl");
        Files.writeString(file, """
                {"type":"session","id":"20260922-120000-cafe","version":1,"model":"m","cwd":".","app":"clicoding","startedAt":"%s"}
                {"type":"message","ts":"%s","message":{"role":"user","content":"起点"}}
                {"type":"message","ts":"%s","message":{"role":"assistant","toolCalls":[{"id":"c1","name":"read_file","arguments":"{}"}]}}
                {"type":"message","ts":"%s","message":{"role":"assistant","toolCalls":[{"id":"c2","name":"grep","arguments":"{}"}]}}
                """.formatted(TS, TS, TS, TS), StandardCharsets.UTF_8);

        Transcript resumed = store.resume("20260922-120000-cafe", "deepseek-chat");
        assertEquals(1, resumed.messageCount());
        resumed.close("exit");
    }

    /** 上一次没正常结束要在问题里说出来 —— 用户需要知道历史为什么戛然而止 */
    @Test
    void resumeReportsUncleanShutdown() throws IOException {
        SessionStore store = store();
        Path file = store.sessionsDir().resolve("20260922-120000-dead.jsonl");
        Files.writeString(file, """
                {"type":"session","id":"20260922-120000-dead","version":1,"model":"deepseek-chat","cwd":".","app":"clicoding","startedAt":"%s"}
                {"type":"message","ts":"%s","message":{"role":"user","content":"被打断的一问"}}
                """.formatted(TS, TS), StandardCharsets.UTF_8);

        Transcript resumed = store.resume("20260922-120000-dead", "deepseek-chat");
        assertTrue(resumed.problems().stream().anyMatch(p -> p.contains("没有正常结束")),
                "实际：" + resumed.problems());
        resumed.close("exit");
    }

    /** 换模型恢复要提醒 —— 风格会明显不一致 */
    @Test
    void resumeWarnsWhenModelChanged() throws IOException {
        SessionStore store = store();
        Transcript old = store.create("deepseek-chat");
        old.onAppend(ChatMessage.user("你好"));
        old.close("exit");

        Transcript resumed = store.resume(old.meta().id(), "别的模型");
        assertTrue(resumed.problems().stream().anyMatch(p -> p.contains("deepseek-chat")),
                "实际：" + resumed.problems());
        resumed.close("exit");
    }

    /** 恢复前会读到"结束时间"，用来在列表上区分正常结束和中断 */
    @Test
    void resumeTracksEndTimestamp() throws IOException {
        SessionStore store = store();
        Transcript old = store.create("m");
        old.onAppend(ChatMessage.user("你好"));
        old.close("exit");

        SessionInfo info = store.latest();
        assertTrue(info.ended());
        assertEquals(old.meta().id(), info.id());
    }

    // ------------------------------------------------------------------
    // 第四轮审查的修复（R4-P2-2）
    // ------------------------------------------------------------------

    /**
     * <b>【R4-P2-2 回归】摘要必须活过【两次】恢复。</b>
     *
     * <p>恢复的产物是一个<b>新文件</b>，它只复制了消息。如果摘要在恢复时
     * 只进了内存、没写进新文件，那么：
     *
     * <pre>
     *   第一跳：摘要从旧文件读出来，在内存里 ✅
     *   退出：  新文件里没有 compact 记录 ❌
     *   第二跳：摘要没了 —— 而被它代表的那些消息也不在新文件里
     *          → 模型看到一个"从中间开始"的对话
     * </pre>
     *
     * <p>也就是说：防护只覆盖了第一跳。修法是让继承来的摘要也写成
     * compact 记录（{@code dropped=0}，消息已经随 seed 搬过了）——
     * 读路径本来就是靠重放这种记录来恢复摘要的。
     */
    @Test
    void summariesSurviveTwoHops() throws IOException {
        SessionStore store = store();
        writeRaw(store, "20260928-100000-hop0",
                """
                {"type":"message","ts":"%s","message":{"role":"user","content":"被压掉的那段"}}
                {"type":"compact","ts":"%s","summary":"[摘要] 前面聊过重构 ConfigLoader","dropped":1}
                {"type":"message","ts":"%s","message":{"role":"assistant","content":"留下的这段"}}
                """.formatted(TS, TS, TS));

        // 第一跳
        Transcript hop1 = store.resume("20260928-100000-hop0", "m");
        assertEquals(1, hop1.summaries().size(), "第一跳摘要应当在");
        hop1.close("exit");

        // 第二跳：从 hop1 恢复
        Transcript hop2 = store.resume(hop1.meta().id(), "m");

        assertEquals(1, hop2.summaries().size(),
                "第二次恢复摘要不该丢 —— 它必须已经落进 hop1 的文件里");
        assertTrue(hop2.summaries().get(0).contains("重构 ConfigLoader"),
                "实际：" + hop2.summaries());

        // 而且消息也不能因为继承摘要而被误丢
        assertEquals(1, hop2.messageCount(), "dropped=0 不该丢消息");
        hop2.close("exit");
    }

    // ------------------------------------------------------------------
    // 第三轮审查的修复（R3-P2-2 / R3-P3-1 / R3-P3-2）
    // ------------------------------------------------------------------

    /**
     * <b>【R3-P2-2】历史【中间】的配对断裂必须被修复。</b>
     *
     * <p>{@code dropDanglingTail} 只管历史的<b>尾部</b>。如果断口在中间
     * （外部编辑、误删一行、磁盘损坏），恢复出来的历史就是非法的 ——
     * 而服务端会拒绝"声称调用了工具、却没有对应结果"的请求。
     *
     * <p>症状最恶劣的地方在于：{@code Repl} 恢复后并不做配对校验，
     * 于是这个会话<b>从此每次提问都被服务端拒绝</b>，
     * 用户看到的是一句 HTTP 400，完全联想不到是会话文件的问题 ——
     * 文件明明在那儿，恢复时也没报错。
     */
    @Test
    void resumeRepairsBrokenPairingInTheMiddle() throws IOException {
        SessionStore store = store();
        writeRaw(store, "20260923-100000-feed",
                // 注意第 4 行：请求调用了 k1，但对应的 tool 结果整行不见了
                """
                {"type":"message","ts":"%s","message":{"role":"user","content":"读一下 pom.xml"}}
                {"type":"message","ts":"%s","message":{"role":"assistant","toolCalls":[{"id":"k1","name":"read_file","arguments":"{}"}]}}
                {"type":"message","ts":"%s","message":{"role":"assistant","content":"读完了"}}
                """.formatted(TS, TS, TS));

        Transcript resumed = store.resume("20260923-100000-feed", "deepseek-chat");
        List<ChatMessage> restored = messagesOf(resumed);

        assertTrue(resumed.problems().stream().anyMatch(p -> p.contains("丢失了执行结果")),
                "修过什么必须告诉用户，实际：" + resumed.problems());

        assertEquals(requestedIds(restored), answeredIds(restored),
                "修复后配对必须完整，否则这个会话每次提问都会被服务端拒绝");

        // 补的说明要落在正确的位置：紧跟在那条请求之后
        assertEquals(4, restored.size(), "user + 请求 + 补的说明 + 最终回答");
        assertEquals(Role.TOOL, restored.get(2).role());
        assertEquals("k1", restored.get(2).toolCallId());

        resumed.close("exit");
    }

    /** 有结果、没有请求的"孤儿消息"要丢掉 —— 它同样会让服务端拒绝整个请求 */
    @Test
    void resumeDropsOrphanToolResult() throws IOException {
        SessionStore store = store();
        writeRaw(store, "20260923-100000-abcd",
                """
                {"type":"message","ts":"%s","message":{"role":"user","content":"你好"}}
                {"type":"message","ts":"%s","message":{"role":"tool","content":"没有来由的结果","toolCallId":"ghost"}}
                {"type":"message","ts":"%s","message":{"role":"assistant","content":"在的"}}
                """.formatted(TS, TS, TS));

        Transcript resumed = store.resume("20260923-100000-abcd", "deepseek-chat");

        assertEquals(2, resumed.messageCount(), "孤儿结果必须被丢掉");
        assertTrue(resumed.problems().stream().anyMatch(p -> p.contains("找不到对应的调用请求")),
                "实际：" + resumed.problems());
        assertEquals(requestedIds(messagesOf(resumed)), answeredIds(messagesOf(resumed)));
        resumed.close("exit");
    }

    /** 配对完好的历史不该被动 —— 修复逻辑不能误伤正常会话 */
    @Test
    void resumeLeavesHealthyPairingAlone() throws IOException {
        SessionStore store = store();
        writeRaw(store, "20260923-100000-beef",
                """
                {"type":"message","ts":"%s","message":{"role":"user","content":"读一下"}}
                {"type":"message","ts":"%s","message":{"role":"assistant","toolCalls":[{"id":"k1","name":"read_file","arguments":"{}"}]}}
                {"type":"message","ts":"%s","message":{"role":"tool","content":"内容","toolCallId":"k1"}}
                {"type":"message","ts":"%s","message":{"role":"assistant","content":"读完了"}}
                """.formatted(TS, TS, TS, TS));

        Transcript resumed = store.resume("20260923-100000-beef", "deepseek-chat");

        assertEquals(4, resumed.messageCount(), "配对完好的历史一条都不该被动");
        assertTrue(resumed.problems().stream().noneMatch(p -> p.contains("丢失了执行结果")
                        || p.contains("找不到对应的调用请求")),
                "不该报告任何配对问题，实际：" + resumed.problems());
        resumed.close("exit");
    }

    /**
     * <b>【R3-P3-2】首行元数据损坏时，来源 id 要用文件名兜底。</b>
     *
     * <p>旧会话的 id 就是它的<b>文件名</b>（去掉后缀）—— 和首行写没写对毫无关系。
     * 只信元数据的话，一个被改坏的首行会让"✓ 已恢复会话 xxx"这句提示凭空消失，
     * 用户以为恢复失败了，而其实<b>信息一直就在手边</b>。
     */
    @Test
    void resumeFallsBackToFileNameWhenMetadataIsBroken() throws IOException {
        SessionStore store = store();
        Path file = store.sessionsDir().resolve("20260101-100000-aaaa.jsonl");
        Files.writeString(file, """
                这行本来是元数据，被谁改坏了
                {"type":"message","ts":"%s","message":{"role":"user","content":"历史还在"}}
                """.formatted(TS), StandardCharsets.UTF_8);

        Transcript resumed = store.resume("20260101-100000-aaaa", "deepseek-chat");

        assertEquals("20260101-100000-aaaa", resumed.meta().resumedFrom(),
                "元数据坏了也要能说出从哪来的 —— id 本来就在文件名里");
        assertEquals(1, resumed.messageCount(), "历史本身仍要完整恢复");
        resumed.close("exit");
    }

    /**
     * <b>【R3-P3-1】对历史做过的处理要落盘。</b>
     *
     * <p>恢复时的警告只存在于内存里 —— 用户当时可能在忙、可能没注意。
     * 而两次恢复之后，<b>历史上少了一轮对话，文件里却找不到任何解释</b>。
     */
    @Test
    void recoveryNotesArePersistedToDisk() throws IOException {
        SessionStore store = store();
        writeRaw(store, "20260923-100000-dead",
                """
                {"type":"message","ts":"%s","message":{"role":"user","content":"执行一下"}}
                {"type":"message","ts":"%s","message":{"role":"assistant","toolCalls":[{"id":"k1","name":"bash","arguments":"{}"}]}}
                """.formatted(TS, TS));

        Transcript resumed = store.resume("20260923-100000-dead", "deepseek-chat");

        assertNotNull(resumed.meta().recoveredNote(), "修剪的说明要写进新会话的元数据");
        assertTrue(resumed.meta().recoveredNote().contains("bash"),
                "而且要说清楚动了什么，实际：" + resumed.meta().recoveredNote());

        // 重新读一遍文件 —— 它必须真的在盘上，而不只是内存里的对象
        Transcript.Loaded reloaded = Transcript.read(resumed.file());
        assertNotNull(reloaded.meta(), "元数据要能读回来");
        assertEquals(resumed.meta().recoveredNote(), reloaded.meta().recoveredNote(),
                "几天后翻这份文件的人，应该能看懂这段历史为什么不连续");
        resumed.close("exit");
    }

    /** 没有对历史做任何处理时，不该留下 note —— 免得读者以为发生过什么 */
    @Test
    void healthyResumeLeavesNoRecoveryNote() throws IOException {
        SessionStore store = store();
        Transcript original = store.create("m");
        original.onAppend(ChatMessage.user("你好"));
        original.close("exit");

        Transcript resumed = store.resume(original.meta().id(), "m");
        assertNull(resumed.meta().recoveredNote(), "没修过东西就不该有 recovery note");
        resumed.close("exit");
    }

    // ------------------------------------------------------------------
    // 边界与防御
    // ------------------------------------------------------------------

    @Test
    void resumeUnknownIdFails() throws IOException {
        SessionStore store = store();
        IOException e = assertThrows(IOException.class, () -> store.resume("不存在的会话", "m"));
        assertTrue(e.getMessage().contains("找不到会话"), "实际：" + e.getMessage());
    }

    /**
     * <b>会话 id 来自用户输入，必须挡住路径穿越。</b>
     *
     * <p>防御手法和 Day 6 的 {@code Workspace} 一致：
     * 先 {@code normalize()} 消解 {@code ..}，再校验前缀。
     * 只做字符串检查（"含 .. 就拒绝"）是挡不住的。
     */
    @Test
    void resumeRejectsPathTraversal() throws IOException {
        SessionStore store = store();
        // 在会话目录外放一个"机密文件"，确认读不到它
        Path secret = store.projectDir().resolve("secret.jsonl");
        Files.writeString(secret, "{\"type\":\"session\"}", StandardCharsets.UTF_8);

        assertThrows(IOException.class, () -> store.resume("../secret", "m"));
        assertThrows(IOException.class, () -> store.resume("..\\secret", "m"));
        assertThrows(IOException.class, () -> store.resume("a/b", "m"));
    }

    @Test
    void emptyDirectoryListsNothing() throws IOException {
        assertTrue(store().list().isEmpty());
        assertEquals(null, store().latest());
    }

    /** 非 .jsonl 的文件不该出现在列表里（用户可能在那个目录放了别的东西） */
    @Test
    void listIgnoresNonSessionFiles() throws IOException {
        SessionStore store = store();
        Files.writeString(store.sessionsDir().resolve("readme.txt"), "随手放的文件");
        Files.writeString(store.sessionsDir().resolve("backup.jsonl.bak"), "{}");

        assertTrue(store.list().isEmpty());
    }

    // ------------------------------------------------------------------
    // 删除（Day 15 /sessions --clean）
    // ------------------------------------------------------------------

    /** 删掉的必须是文件本身，且报告的字节数是真实释放量 */
    @Test
    void deleteRemovesTheSessionFile() throws IOException {
        SessionStore store = store();
        writeSession(store, "20261013-100000-aaaa", TS, "第一段对话");
        Path file = store.sessionsDir().resolve("20261013-100000-aaaa.jsonl");
        long expectedBytes = Files.size(file);

        long freed = store.delete("20261013-100000-aaaa");

        assertFalse(Files.exists(file), "会话文件必须真的消失");
        assertTrue(freed >= expectedBytes, "释放量至少是主文件大小：" + freed);
        assertTrue(store.list().isEmpty(), "列表里不该再有它");
    }

    /** 清理命令会被重复执行 —— 第二次看到失败是不可接受的体验 */
    @Test
    void deleteIsIdempotentForMissingSessions() throws IOException {
        SessionStore store = store();
        assertEquals(0, store.delete("20261013-100000-none"));
    }

    /** id 穿越在删除入口同样要挡 —— 删错了就是不可逆事故 */
    @Test
    void deleteRejectsPathTraversal() throws IOException {
        SessionStore store = store();
        for (String evil : new String[]{"../outside", "a/b", "..\\outside", ""}) {
            assertThrows(IllegalArgumentException.class, () -> store.delete(evil),
                    "非法 id 必须拒绝：" + evil);
        }
    }

    /** 旁路记录跟着父会话走；兄弟会话的 sub 目录不受影响 */
    @Test
    void deleteAlsoRemovesSubAgentRecords() throws IOException {
        SessionStore store = store();
        writeSession(store, "20261013-100000-aaaa", TS, "甲");
        writeSession(store, "20261013-100000-bbbb", TS, "乙");
        try (Transcript subA = store.createSubAgent("20261013-100000-aaaa", 1, "找TODO", "m");
             Transcript subB = store.createSubAgent("20261013-100000-bbbb", 1, "找TODO", "m")) {
            subA.close("done");
            subB.close("done");
        }
        Path dirA = store.sessionsDir().resolve("sub").resolve("20261013-100000-aaaa");
        Path dirB = store.sessionsDir().resolve("sub").resolve("20261013-100000-bbbb");

        store.delete("20261013-100000-aaaa");

        assertFalse(Files.exists(dirA), "本会话的旁路记录应一并删除");
        assertTrue(Files.isDirectory(dirB), "兄弟会话的旁路记录必须留下");
    }

    // ------------------------------------------------------------------

    /** 造一份"已经结束"的会话文件 */
    private static void writeSession(SessionStore store, String id, String startedAt, String text)
            throws IOException {
        Path file = store.sessionsDir().resolve(id + ".jsonl");
        Files.writeString(file, """
                {"type":"session","id":"%s","version":1,"model":"deepseek-chat","cwd":".","app":"clicoding","startedAt":"%s"}
                {"type":"message","ts":"%s","message":{"role":"user","content":"%s"}}
                {"type":"end","ts":"%s","reason":"exit","messages":1}
                """.formatted(id, startedAt, TS, text, TS), StandardCharsets.UTF_8);
    }

    /** 造一份带工具调用且未结束的会话（用于修剪相关测试的辅助构造） */
    @SuppressWarnings("unused")
    private static void appendToolCall(Transcript t, String name) {
        t.onAppend(ChatMessage.assistantToolCalls(List.of(new ToolCall("c", name, "{}"))));
    }

    /** 写一个格式正确的会话文件：自动补上首行元数据，body 由调用方给 */
    private static void writeRaw(SessionStore store, String id, String body) throws IOException {
        Path file = store.sessionsDir().resolve(id + ".jsonl");
        String header = ("{\"type\":\"session\",\"id\":\"" + id
                + "\",\"version\":1,\"model\":\"deepseek-chat\",\"cwd\":\".\","
                + "\"app\":\"clicoding\",\"startedAt\":\"" + TS + "\"}\n");
        Files.writeString(file, header + body, StandardCharsets.UTF_8);
    }

    private static List<ChatMessage> messagesOf(Transcript t) {
        return t.entries().stream().map(Transcript.Entry::message).toList();
    }

    /** 历史里所有"被请求过的" tool_call_id */
    private static Set<String> requestedIds(List<ChatMessage> messages) {
        Set<String> ids = new HashSet<>();
        for (ChatMessage message : messages) {
            if (message.role() == Role.ASSISTANT) {
                for (ToolCall call : message.toolCalls()) {
                    ids.add(call.id());
                }
            }
        }
        return ids;
    }

    /** 历史里所有"拿到了结果的" tool_call_id */
    private static Set<String> answeredIds(List<ChatMessage> messages) {
        Set<String> ids = new HashSet<>();
        for (ChatMessage message : messages) {
            if (message.role() == Role.TOOL && message.toolCallId() != null) {
                ids.add(message.toolCallId());
            }
        }
        return ids;
    }
}
