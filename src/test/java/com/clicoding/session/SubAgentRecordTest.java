package com.clicoding.session;

import com.clicoding.agent.SubAgentRecorder;
import com.clicoding.llm.ChatMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 子 Agent 旁路记录的测试（Day 13）。
 *
 * <p>这一层要守住两件互相拉扯的事：
 * <ul>
 *   <li><b>子 Agent 的过程要留下</b> —— 否则它给回一个可疑结论时无从追查</li>
 *   <li><b>它不能污染会话列表</b> —— 用户点 {@code /sessions} 找的是"历史对话"，
 *       而一次对话可能产生十几份子记录，混进去那个列表就没法用了</li>
 * </ul>
 *
 * <p>后一条尤其值得测：过滤是靠<b>目录结构</b>实现的（{@code isSessionFile}
 * 要求是普通文件，而子记录住在一层子目录里）。
 * 这种"靠结构而不是靠判断"的过滤很强壮，但它的强壮性<b>不可见</b> ——
 * 一旦有人把子记录改成和会话文件并列，过滤会静默失效，
 * 而症状只是"列表里多了些奇怪的东西"。
 */
class SubAgentRecordTest {

    @Test
    @DisplayName("子记录写在 sub/<父id>/ 下，不与会话文件并列")
    void writesIntoSubDirectory(@TempDir Path tmp) throws IOException {
        SessionStore store = newStore(tmp);
        Transcript parent = store.create("test-model");
        String parentId = parent.meta().id();

        Transcript sub = store.createSubAgent(parentId, 1, "找出所有TODO", "test-model");
        sub.onAppend(ChatMessage.user("任务说明"));
        sub.close("done");

        assertEquals(store.sessionsDir().resolve("sub").resolve(parentId),
                sub.file().getParent(),
                "子记录必须住在 sub/<父id>/ 里");
        assertTrue(Files.exists(sub.file()));
    }

    /**
     * <b>本类最重要的一条。</b>
     *
     * <p>它守的是"用户点 /sessions 看到的东西" —— 那是一个面向人的列表，
     * 而子记录是面向排查的日志，两者不该混。
     */
    @Test
    @DisplayName("子记录不会出现在会话列表里")
    void subRecordsStayOutOfTheSessionList(@TempDir Path tmp) throws IOException {
        SessionStore store = newStore(tmp);
        Transcript parent = store.create("test-model");

        Transcript sub = store.createSubAgent(parent.meta().id(), 1, "查东西", "test-model");
        sub.onAppend(ChatMessage.user("任务"));
        sub.close("done");

        List<SessionInfo> listed = store.list();

        assertEquals(1, listed.size(), "列表里只应有那个真正的会话：" + listed);
        assertEquals(parent.meta().id(), listed.get(0).id());
    }

    @Test
    @DisplayName("序号保证多份子记录互不覆盖，label 出现在文件名里")
    void numbersRecordsAndKeepsLabel(@TempDir Path tmp) throws IOException {
        SessionStore store = newStore(tmp);
        Transcript parent = store.create("test-model");

        Path first = store.createSubAgent(parent.meta().id(), 1, "第一个任务", "m").file();
        Path second = store.createSubAgent(parent.meta().id(), 2, "第二个任务", "m").file();

        assertFalse(first.equals(second));
        assertTrue(first.getFileName().toString().startsWith("1."), first.toString());
        assertTrue(second.getFileName().toString().startsWith("2."), second.toString());
        // label 是给人扫目录用的 —— 不写进去的话，用户得逐个打开才知道哪个是哪个
        assertTrue(first.getFileName().toString().contains("第一个任务"), first.toString());
    }

    /**
     * 任务简述来自模型（{@code description} 参数），<b>是不可信输入</b>。
     *
     * <p>最危险的形态是 {@code ../../} 这类路径穿越：它能让
     * {@code Files.resolve} 把文件写到会话目录外面去。
     * 这和 Day 8 的 {@code move_file}、Day 10 的 {@code fileOf}
     * 是同一类问题 —— 项目里已经处理过三次，这是第四次。
     */
    @Test
    @DisplayName("任务简述里的路径分隔符会被清理，写不出会话目录")
    void sanitizesDangerousLabels(@TempDir Path tmp) throws IOException {
        SessionStore store = newStore(tmp);
        Transcript parent = store.create("test-model");
        Path subRoot = store.sessionsDir().resolve("sub").resolve(parent.meta().id());

        String[] nasty = {"../../evil", "a/b/c", "..", "C:\\Windows\\system32", "a:b*c?d"};

        for (int i = 0; i < nasty.length; i++) {
            Path file = store.createSubAgent(parent.meta().id(), i + 1, nasty[i], "m").file();
            // 断言的是"落在哪"，而不是"文件名长什么样"——
            // 后者是清理策略的细节，前者才是安全属性
            assertEquals(subRoot, file.getParent().toAbsolutePath().normalize(),
                    "恶意 label 也必须落在这一个目录里：" + nasty[i]);
        }
    }

    @Test
    @DisplayName("label 为空或全是非法字符时退化成纯序号，不影响可用")
    void degradesGracefullyWithoutUsableLabel(@TempDir Path tmp) throws IOException {
        SessionStore store = newStore(tmp);
        Transcript parent = store.create("test-model");

        Path fromNull = store.createSubAgent(parent.meta().id(), 1, null, "m").file();
        Path fromBlank = store.createSubAgent(parent.meta().id(), 2, "   ", "m").file();
        Path fromJunk = store.createSubAgent(parent.meta().id(), 3, "///", "m").file();

        assertTrue(fromNull.getFileName().toString().startsWith("1."), fromNull.toString());
        assertTrue(fromBlank.getFileName().toString().startsWith("2."), fromBlank.toString());
        assertTrue(fromJunk.getFileName().toString().startsWith("3."), fromJunk.toString());
    }

    @Test
    @DisplayName("子记录写进去的内容能原样读回来")
    void recordIsReadable(@TempDir Path tmp) throws IOException {
        SessionStore store = newStore(tmp);
        Transcript parent = store.create("test-model");

        Transcript sub = store.createSubAgent(parent.meta().id(), 1, "任务", "test-model");
        sub.onAppend(ChatMessage.user("找出所有 TODO"));
        sub.onAppend(ChatMessage.assistant("找到了 7 处"));
        sub.close("done");

        Transcript.Loaded loaded = Transcript.read(sub.file());

        assertEquals(2, loaded.entries().size(), "两条消息都该在：" + loaded.entries());
        assertEquals("找出所有 TODO", loaded.entries().get(0).message().content());
        assertEquals("找到了 7 处", loaded.entries().get(1).message().content());
        assertTrue(loaded.problems().isEmpty(), "不该有读取问题：" + loaded.problems());
    }

    // ------------------------------------------------------------------
    // 记录器
    // ------------------------------------------------------------------

    @Test
    @DisplayName("没接入当前会话时返回 null —— 调用方据此降级成不记录")
    void recorderWithoutAttachedSessionYieldsNull(@TempDir Path tmp) throws IOException {
        SessionStore store = newStore(tmp);
        SessionSubAgentRecorder recorder = new SessionSubAgentRecorder(store, "m");

        assertNull(recorder.open("任务"), "还没 attach 就不该有记录（--no-session 的情形）");
    }

    @Test
    @DisplayName("接入会话之后，open 会真的建出文件并带上父 id")
    void recorderCreatesRecordAfterAttach(@TempDir Path tmp) throws IOException {
        SessionStore store = newStore(tmp);
        Transcript parent = store.create("m");

        SessionSubAgentRecorder recorder = new SessionSubAgentRecorder(store, "m");
        recorder.attach(() -> parent);

        SubAgentRecorder.Recorder record = recorder.open("找出所有TODO");
        assertNotNull(record);
        record.onAppend(ChatMessage.user("任务说明"));
        record.close("done");

        assertTrue(record.location().contains(parent.meta().id()),
                "位置里应当能看出父会话是谁：" + record.location());
        assertTrue(Files.exists(Path.of(record.location())));
    }

    @Test
    @DisplayName("父会话已收尾时不再开新记录 —— 否则会往一个关闭的会话上挂")
    void recorderStopsAfterParentClosed(@TempDir Path tmp) throws IOException {
        SessionStore store = newStore(tmp);
        Transcript parent = store.create("m");
        parent.close("exit");

        SessionSubAgentRecorder recorder = new SessionSubAgentRecorder(store, "m");
        recorder.attach(() -> parent);

        assertNull(recorder.open("任务"));
    }

    @Test
    @DisplayName("连续两次 open 得到两份不同的记录")
    void recorderNumbersItsRecords(@TempDir Path tmp) throws IOException {
        SessionStore store = newStore(tmp);
        Transcript parent = store.create("m");
        SessionSubAgentRecorder recorder = new SessionSubAgentRecorder(store, "m");
        recorder.attach(() -> parent);

        SubAgentRecorder.Recorder first = recorder.open("甲");
        SubAgentRecorder.Recorder second = recorder.open("乙");

        assertNotEqualsPath(first.location(), second.location());
    }

    private static void assertNotEqualsPath(String a, String b) {
        assertFalse(a.equals(b), "两份记录不该指向同一个文件：" + a);
    }

    @Test
    @DisplayName("接入了 Supplier 之后换会话，后续记录会跟着换到新会话旁边")
    void recorderFollowsSessionSwitch(@TempDir Path tmp) throws IOException {
        SessionStore store = newStore(tmp);
        Transcript first = store.create("m");
        Transcript second = store.create("m");

        // 用一个可变的持有者模拟 Repl 的字段 —— 这正是 Supplier 存在的意义：
        // 每次现取，而不是在 attach 那一刻定死
        Transcript[] current = {first};
        SessionSubAgentRecorder recorder = new SessionSubAgentRecorder(store, "m");
        recorder.attach(() -> current[0]);

        String firstLocation = recorder.open("甲").location();
        current[0] = second;
        String secondLocation = recorder.open("乙").location();

        assertTrue(firstLocation.contains(first.meta().id()), firstLocation);
        assertTrue(secondLocation.contains(second.meta().id()),
                "切了会话之后，记录该写到新会话旁边：" + secondLocation);
    }

    // ------------------------------------------------------------------

    private static SessionStore newStore(Path tmp) throws IOException {
        // 参数化根目录：不往真实的 ~/.clicoding 里写东西。
        // 否则测试之间互相干扰、污染开发者本人的会话列表，
        // 而且还没法断言目录结构（这个理由和 SessionStoreTest 完全一致）
        return SessionStore.at(tmp.resolve("projects"), tmp.resolve("workspace"));
    }
}
