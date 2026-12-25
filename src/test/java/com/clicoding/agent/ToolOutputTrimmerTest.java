package com.clicoding.agent;

import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.Role;
import com.clicoding.llm.ToolCall;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具输出瘦身的测试。
 *
 * <p>重点有两个：
 * <ol>
 *   <li><b>配对不受影响</b> —— 瘦身只换内容、不换 {@code tool_call_id}，
 *       所以它天然是安全的。这条要钉住，因为它是这个方案敢做的全部理由</li>
 *   <li><b>替换后的说明要够用</b> —— 得说清楚"是哪个工具、结果多大、怎么拿回来"，
 *       否则模型既不知道那是什么，也不知道下一步该怎么办</li>
 * </ol>
 */
class ToolOutputTrimmerTest {

    /** 比阈值大一点，确保会被选中 */
    private static final int BIG = ToolOutputTrimmer.TRIM_THRESHOLD_CHARS + 500;

    /** 明显小于阈值 */
    private static final int SMALL = 100;

    @Test
    void leavesSmallToolResultsAlone() {
        List<ChatMessage> messages = List.of(
                ChatMessage.user("帮我看看"),
                calls("c1", "read_file"),
                result("c1", SMALL),
                ChatMessage.assistant("看完了"));

        ToolOutputTrimmer.TrimResult trimmed = ToolOutputTrimmer.trim(messages);

        assertFalse(trimmed.changed(), "小结果不值得为它写一条引用说明");
        assertEquals(SMALL, trimmed.messages().get(2).content().length());
    }

    @Test
    void replacesLargeOldToolResultsWithAReference() {
        // 5 条大结果，最近 3 条要留着 —— 所以前 2 条被瘦身
        List<ChatMessage> messages = conversationWithResults(5);

        ToolOutputTrimmer.TrimResult trimmed = ToolOutputTrimmer.trim(messages);

        assertTrue(trimmed.changed());
        assertEquals(2, trimmed.trimmedCount(), "5 条里保留 3 条，瘦身 2 条");

        // 被瘦身的那条变得很短了
        String first = toolContents(trimmed.messages()).get(0);
        assertTrue(first.length() < 300, "应该只剩一句引用说明，实际 " + first.length() + " 字符");
        assertTrue(first.contains("已压缩"), "实际：" + first);
    }

    /**
     * <b>瘦身不能破坏配对。</b>
     *
     * <p>这是整个方案成立的前提：它只换 content、不换 {@code tool_call_id}，
     * 所以"每个请求都有结果"这条硬约束原样成立。
     *
     * <p>对比一下压缩那边要绕着 user 边界小心翼翼地切 ——
     * 能用一个"本来就不会破坏约束"的方案时，就别用需要小心维护的方案。
     */
    @Test
    void neverBreaksToolCallPairing() {
        List<ChatMessage> messages = conversationWithResults(6);

        ToolOutputTrimmer.TrimResult trimmed = ToolOutputTrimmer.trim(messages);

        assertEquals(idsOf(messages), idsOf(trimmed.messages()),
                "瘦身前后，tool 消息的 id 集合必须完全一致");
        assertEquals(requestedIds(messages), answeredIds(trimmed.messages()),
                "配对必须仍然完整");
        assertEquals(messages.size(), trimmed.messages().size(),
                "瘦身不增不减消息，只换内容");
    }

    /**
     * 引用里必须带上工具名 —— 模型得知道那是什么东西的结果。
     *
     * <p>注意构造了 <b>4 条</b>结果：最近 3 条是刻意保留的，
     * 所以只有第 1 条会被瘦身。（只用 1 条的话它属于"最近"，
     * 断言就会拿到原文 —— 这个坑第一次写的时候踩了。）
     */
    @Test
    void referenceNamesTheToolThatProducedIt() {
        List<ChatMessage> messages = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            messages.add(calls("c" + i, i == 1 ? "grep" : "read_file"));
            messages.add(result("c" + i, BIG));
        }

        String note = ToolOutputTrimmer.trim(messages).messages().get(1).content();
        assertTrue(note.contains("grep"), "要说清楚是哪个工具，实际：" + note);
    }

    /**
     * 引用必须告诉模型"怎么把内容拿回来"。
     *
     * <p>只说"内容已省略"的话，模型既不知道那是什么、也不知道该怎么办，
     * 只能盲目重试。而"重新调用该工具"是唯一正确的出路 ——
     * 内容已经不在上下文里了，重新获取是它唯一的选项。
     */
    @Test
    void referenceExplainsHowToGetItBack() {
        List<ChatMessage> messages = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            messages.add(calls("c" + i, "read_file"));
            messages.add(result("c" + i, BIG));
        }

        String note = ToolOutputTrimmer.trim(messages).messages().get(1).content();

        assertTrue(note.contains("重新调用"), "要给出重新获取的办法，实际：" + note);
        assertTrue(note.contains("已经改变"), "还要提醒内容可能变了，实际：" + note);
    }

    /** 最近几条工具结果保持原样 —— 那是模型正在用的材料 */
    @Test
    void keepsTheMostRecentResultsIntact() {
        List<ChatMessage> messages = conversationWithResults(4);

        ToolOutputTrimmer.TrimResult trimmed = ToolOutputTrimmer.trim(messages);

        List<String> contents = toolContents(trimmed.messages());
        // 最后一条必须原封不动 —— 削掉它等于把模型的眼前材料抽走
        assertEquals(BIG, contents.get(contents.size() - 1).length(),
                "最近一条不该被动");
        assertEquals(1, trimmed.trimmedCount(), "4 条保留 3 条");
    }

    /** 非工具消息一律不动 */
    @Test
    void leavesConversationMessagesAlone() {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.user("很长的问题".repeat(1000)));
        messages.add(ChatMessage.assistant("很长的回答".repeat(1000)));

        ToolOutputTrimmer.TrimResult trimmed = ToolOutputTrimmer.trim(messages);

        assertFalse(trimmed.changed());
        assertEquals(messages, trimmed.messages());
    }

    /**
     * 瘦身要真的把内容变短，否则这一步就是白做的。
     *
     * <p>断言的是<b>字符数</b>而不是 token 估算 —— 因为
     * "瘦身省了多少 token"这个数由压缩结果统一算（`CompactResult.savedTokens`），
     * 这里再算一份既重复又容易算错（曾用 `"x".repeat(n)` 估算，
     * 对中文会低估约一半）。
     */
    @Test
    void actuallyShrinksTheContent() {
        List<ChatMessage> before = conversationWithResults(5);

        ToolOutputTrimmer.TrimResult trimmed = ToolOutputTrimmer.trim(before);

        int beforeChars = totalToolChars(before);
        int afterChars = totalToolChars(trimmed.messages());
        assertTrue(afterChars < beforeChars,
                "瘦身后总量应当变小：" + beforeChars + " → " + afterChars);
        // 5 条里瘦身前 2 条（最近 3 条刻意保留），所以降幅约四成 ——
        // 断言放宽到 3/4 是尊重那个设计，而不是把阈值调到刚好通过
        assertTrue(afterChars < beforeChars * 3 / 4,
                "幅度应当明显：" + beforeChars + " → " + afterChars);
    }

    private static int totalToolChars(List<ChatMessage> messages) {
        return messages.stream()
                .filter(m -> m.role() == Role.TOOL)
                .mapToInt(m -> m.content().length())
                .sum();
    }

    // ------------------------------------------------------------------

    private static List<ChatMessage> conversationWithResults(int count) {
        List<ChatMessage> messages = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            messages.add(ChatMessage.user("第 " + i + " 个问题"));
            messages.add(calls("call_" + i, "read_file"));
            messages.add(result("call_" + i, BIG));
            messages.add(ChatMessage.assistant("第 " + i + " 个回答"));
        }
        return messages;
    }

    private static ChatMessage calls(String id, String name) {
        return ChatMessage.assistantToolCalls(
                List.of(new ToolCall(id, name, "{\"path\":\"a.java\"}")));
    }

    private static ChatMessage result(String id, int size) {
        return ChatMessage.tool(id, "内容".repeat(size / 2));
    }

    private static List<String> toolContents(List<ChatMessage> messages) {
        return messages.stream()
                .filter(m -> m.role() == Role.TOOL)
                .map(ChatMessage::content)
                .toList();
    }

    private static Set<String> idsOf(List<ChatMessage> messages) {
        return messages.stream()
                .filter(m -> m.role() == Role.TOOL)
                .map(ChatMessage::toolCallId)
                .collect(Collectors.toSet());
    }

    private static Set<String> requestedIds(List<ChatMessage> messages) {
        return messages.stream()
                .flatMap(m -> m.toolCalls().stream())
                .map(ToolCall::id)
                .collect(Collectors.toSet());
    }

    private static Set<String> answeredIds(List<ChatMessage> messages) {
        return messages.stream()
                .filter(m -> m.role() == Role.TOOL)
                .map(ChatMessage::toolCallId)
                .collect(Collectors.toSet());
    }
}
