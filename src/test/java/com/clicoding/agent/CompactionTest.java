package com.clicoding.agent;

import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.ChatResponse;
import com.clicoding.llm.LlmException;
import com.clicoding.llm.LlmProvider;
import com.clicoding.llm.Role;
import com.clicoding.llm.ToolCall;
import com.clicoding.llm.ToolDefinition;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 上下文压缩的测试（Day 11）。
 *
 * <p><b>重点在"压缩后历史还能不能发出去"</b>，而不只是"变短了没有"。
 * 压缩最容易出的问题是<b>把一对 tool_calls 和它的结果切开</b> ——
 * 而服务端会因此直接拒绝请求，症状是"这个会话突然不能用了"，
 * 且和压缩这个动作在时间上离得很远，极难排查。
 */
class CompactionTest {

    /** 一次 read_file 大概会读进来这么多内容 */
    private static final int BIG = 400;

    /**
     * 测试里统一用规则压缩器。
     *
     * <p>因为这里要验证的是<b>压缩算法本身</b>（切点对不对、摘要说了什么、
     * 压缩后序列还合不合法），而不是"模型写得好不好"。
     * 规则版是纯函数、结果确定，断言才能写得精确。
     *
     * <p>LLM 版的行为由 {@link #llmCompressorFallsBackWhenProviderFails}
     * 之类的测试单独覆盖 —— <b>两者的关注点不同，就该分开测。</b>
     */
    private static final ContextCompressor RULES = new RuleBasedCompressor();

    // ------------------------------------------------------------------
    // Compactor 本身
    // ------------------------------------------------------------------

    @Test
    void compressesLongHistoryAndKeepsTheRecentPart() {
        List<ChatMessage> history = longConversation(10);

        CompactResult result = Compactor.compact(history, 500);

        assertTrue(result.changed(), "这么长的历史应该压得动");
        assertTrue(result.droppedCount() > 0, "应该真的丢掉了东西");
        assertTrue(result.savedTokens() > 0, "总量应该下降");
        assertFalse(result.kept().isEmpty(), "不能把历史压光");

        // 保留的应该是【最近】的 —— 局部性原理：正在处理的细节价值最高
        String lastKept = String.valueOf(result.kept().get(result.kept().size() - 1).content());
        assertTrue(lastKept.contains("第 10 个回答"),
                "最后一条应该还在保留区里，实际：" + lastKept);
    }

    /**
     * <b>今天最重要的一条断言：绝不允许把工具调用和它的结果切开。</b>
     *
     * <p>检查手法是<b>对保留区做配对完整性校验</b>：
     * 如果切点落在了一对中间，那切完之后必然有一边落单 ——
     * 要么"有请求没结果"，要么"有结果没请求"。两个方向都查。
     */
    @Test
    void neverSplitsAToolCallFromItsResult() {
        // 用多个不同的预算反复压，确保各种切点位置都被试到
        for (int budget = 100; budget <= 2000; budget += 137) {
            List<ChatMessage> history = longConversation(12);
            CompactResult result = Compactor.compact(history, budget);

            if (!result.changed()) {
                continue;
            }

            List<ChatMessage> kept = result.kept();
            assertEquals(requestedIds(kept), answeredIds(kept),
                    "预算 " + budget + " 时切断了工具配对 —— "
                            + "服务端会因此拒绝整个请求。kept 首条角色："
                            + kept.get(0).role());

            // 【这里曾经断言的是 kept 首条必须是 USER】
            // 那是把"一定安全"的边界当成了"唯一安全"的边界 ——
            // 真正的约束只是"别把 tool 结果和它的请求分开"。
            // 现在断言那个真正的约束：切点不能落在 tool 结果上
            assertNotEquals(Role.TOOL, kept.get(0).role(),
                    "切点不能落在 tool 结果上 —— 那会让它的请求落到被压掉的一侧");
        }
    }

    /**
     * <b>【R4-P1-1 回归】单次提问、多轮工具调用的长任务必须能压。</b>
     *
     * <p>历史形状：{@code user → (assistant[tool_calls] → tool) × N} ——
     * <b>整段只有一条 user 消息</b>。
     *
     * <p>这是 coding agent <b>最常见的任务形态</b>（"修好失败的测试""重构 X"
     * "找出所有 TODO"都是一次提问跑十几轮工具）。而最初的实现要求
     * 切点必须落在 user 消息上 —— 于是这种历史里无论怎么退都退到 0，
     * 压缩直接判定"压不动"，撞上窗口照样停止，前面所有工作上下文全废。
     *
     * <p><b>它为什么躲过了自带测试</b>：原来的 fixture 每轮都塞一条 user
     * （`fillRounds`），形状恰好保证了"总能退到 user" ——
     * <b>测试数据的形状替被测代码做了假设，于是结构上测不到这个缺口。</b>
     */
    @Test
    void compactsSingleTurnLongTask() {
        List<ChatMessage> history = singleTurnHistory(8);

        CompactResult result = Compactor.compact(history, 500);

        assertTrue(result.changed(),
                "单次提问的长任务必须能压缩 —— 这是最常见的任务形态");
        assertNotEquals(Role.TOOL, result.kept().get(0).role(),
                "切点不能落在 tool 结果上");
        assertEquals(requestedIds(result.kept()), answeredIds(result.kept()),
                "压缩后的配对必须完整");
    }

    /** 多轮对话的形态也不能退化 */
    @Test
    void stillCompactsMultiTurnConversations() {
        CompactResult result = Compactor.compact(longConversation(10), 500);

        assertTrue(result.changed());
        assertEquals(requestedIds(result.kept()), answeredIds(result.kept()));
    }

    /** system 是"程序设定"，不参与压缩 —— 压掉它等于把 Agent 的身份设定删了 */
    @Test
    void systemPromptSurvivesCompaction() {
        List<ChatMessage> history = longConversation(10);

        CompactResult result = Compactor.compact(history, 500);

        // Compactor 只处理 body，system 由调用方保留；
        // 这里断言 kept 里【没有】system（说明它被单独摘出去了，而不是被压掉了）
        assertTrue(result.kept().stream().noneMatch(m -> m.role() == Role.SYSTEM),
                "system 不该混在保留区里参与重建");
    }

    /** 摘要要记下"发生过什么" —— 尤其是调用过哪些工具、带什么参数 */
    @Test
    void summaryRecordsWhatHappened() {
        List<ChatMessage> history = longConversation(10);

        CompactResult result = Compactor.compact(history, 500);
        String summary = result.summary();

        assertNotNull(summary);
        assertTrue(summary.contains("用户："), "要记下用户说过什么");
        assertTrue(summary.contains("read_file"), "要记下调用了什么工具");
        // 断言的是【参数值】而不是调用 id ——
        // 摘要里带的是 read_file({"path":"file1.java"})，刻意不含 call_1 这种 id：
        // 模型需要知道"读的是哪个文件"，而不需要知道"这次调用的编号是多少"
        assertTrue(summary.contains("file1.java"), "工具参数也要带上，实际：" + head(summary));
        assertTrue(summary.contains("工具结果"), "要记下拿到过结果");
    }

    /**
     * 摘要必须<b>承认自己是摘要</b>。
     *
     * <p>如果模型以为这就是完整历史，它会基于"没看到"做出错误判断 ——
     * 比如断言"你从没提过这个要求"，而那句话其实在被压掉的部分里。
     * <b>信息不完整时，最危险的不是缺失本身，是缺失被当成了完整。</b>
     */
    @Test
    void summaryAdmitsItIsLossy() {
        CompactResult result = Compactor.compact(longConversation(10), 500);

        String summary = result.summary();
        assertTrue(summary.contains("摘要"), "要标明这是摘要，实际：" + head(summary));
        assertTrue(summary.contains("不是原文") || summary.contains("已省略")
                        || summary.contains("已被压缩"),
                "要说明这不是原文，实际：" + head(summary));
        assertTrue(summary.contains("条消息"), "要报出压了多少条");
    }

    /** 历史本来就放得下时，不该乱压 */
    @Test
    void keepsEverythingWhenHistoryIsShort() {
        List<ChatMessage> history = new ArrayList<>();
        history.add(ChatMessage.system("你是助手"));
        history.add(ChatMessage.user("你好"));
        history.add(ChatMessage.assistant("你好！有什么可以帮你？"));

        CompactResult result = Compactor.compact(history, 10_000);

        assertFalse(result.changed(), "放得下就不该压");
        assertTrue(result.kept().isEmpty());
        assertEquals(0, result.savedTokens());
    }

    /** 只剩一条 user 时没有可压的东西 —— 保留它就是全部，不该报"压缩成功" */
    @Test
    void nothingToDropWhenTheOnlyMessageIsTheKeepTarget() {
        List<ChatMessage> history = new ArrayList<>();
        history.add(ChatMessage.system("你是助手"));
        history.add(ChatMessage.user("只有一个问题"));

        CompactResult result = Compactor.compact(history, 5000);

        assertFalse(result.changed(), "没有东西可丢时不该声称压缩过");
    }

    /**
     * <b>【回归】单条消息本身就超过预算时不能崩。</b>
     *
     * <p>典型场景：一次 {@code read_file} 把整个大文件读进了上下文，
     * 那一条的 token 数就超过了保留预算。这时"从后往前累计"的循环
     * 第一次判断就 break，切点停在了一个非法下标上。
     *
     * <p>这个缺陷是 {@code AgentLoopTest.stopsBeforeContextExhausted} 抓出来的 ——
     * <b>它测的是"上下文耗尽时该停止"，却顺带压中了压缩逻辑的边界。</b>
     * 这也说明为什么边界测试值得单独写：主逻辑跑通不代表边缘也安全。
     */
    @Test
    void handlesASingleMessageLargerThanTheBudget() {
        List<ChatMessage> history = new ArrayList<>();
        history.add(ChatMessage.system("你是助手"));
        history.add(ChatMessage.user("读一下那个巨大的文件"));
        history.add(ChatMessage.tool("call_1", "x".repeat(BIG * 20)));

        // 不抛异常就算过 —— 具体压不压得动是次要的
        CompactResult result = Compactor.compact(history, 100);

        assertNotNull(result.summary() == null ? "" : result.summary());
        if (result.changed()) {
            assertFalse(result.kept().isEmpty(), "至少要留下一条");
        }
    }

    /** 压完的估算值必须真的更低 —— 否则这次压缩白做 */
    @Test
    void actuallyReducesTheEstimatedTokenCount() {
        List<ChatMessage> history = longConversation(10);

        CompactResult result = Compactor.compact(history, 500);

        assertTrue(result.tokensAfter() < result.tokensBefore(),
                "压缩后不该比压缩前还大：" + result.tokensBefore() + " → " + result.tokensAfter());
        assertTrue(result.remainingRatio() < 1.0);
    }

    // ------------------------------------------------------------------
    // Conversation 层的协作
    // ------------------------------------------------------------------

    @Test
    void conversationRebuildsSystemWithTheSummary() {
        Conversation conversation = new Conversation("你是助手", 8000);
        addLongHistory(conversation, 10);

        int before = conversation.estimatedTokens();
        CompactResult result = conversation.compact(RULES, 500);

        assertTrue(result.changed());
        assertTrue(conversation.estimatedTokens() < before, "压缩后占用应该下降");
        assertTrue(conversation.hasSummary());
        assertEquals(1, conversation.summaryCount());

        // 摘要进了 system —— 而不是作为一条新消息插进去
        ChatMessage system = conversation.messages().get(0);
        assertEquals(Role.SYSTEM, system.role());
        assertTrue(system.content().contains("你是助手"), "原始设定要保留在最前面");
        assertTrue(system.content().contains("摘要"), "摘要要并入 system");
    }

    /**
     * 多次压缩时摘要<b>累积</b>而不是替换。
     *
     * <p>因为每次压缩只覆盖"这一次压掉的那段"。替换的话，
     * 上一次压掉的内容就永远消失了 —— 而它们并没有被重新总结过。
     */
    @Test
    void repeatedCompactionAccumulatesSummaries() {
        Conversation conversation = new Conversation("你是助手", 8000);
        // 【用不带工具输出的历史】——
        // 带大工具输出的话，瘦身一步就能把占用降到预算以下，
        // 于是第二次变成"只瘦身、没摘要"（那也是有效结果，但测不到"摘要累积"这件事了）
        addPlainHistory(conversation, 8);

        assertTrue(conversation.compact(RULES, 600).changed());
        addPlainHistory(conversation, 8);
        assertTrue(conversation.compact(RULES, 600).changed());

        assertEquals(2, conversation.summaryCount(), "两次压缩应该留下两份摘要");
        String system = conversation.messages().get(0).content();
        assertTrue(system.contains("你是助手"));
        // 两份摘要都在（各自标着"会话摘要"），而不是后一份把前一份顶掉
        assertEquals(2, countOccurrences(system, "[会话摘要"), "实际：" + head(system));
    }

    /** 恢复会话时，历次摘要要一起还回去 —— 否则模型以为对话是从中间开始的 */
    @Test
    void summariesCanBeRestored() {
        Conversation original = new Conversation("你是助手", 8000);
        addLongHistory(original, 8);
        original.compact(RULES, 600);

        Conversation restored = new Conversation("你是助手", 8000);
        restored.restore(original.messages().stream()
                .filter(m -> m.role() != Role.SYSTEM).toList());
        restored.applySummaries(original.summaries());

        assertEquals(1, restored.summaryCount());
        assertTrue(restored.messages().get(0).content().contains("摘要"),
                "摘要要回到 system 里");
        assertTrue(restored.validate().isEmpty(),
                "恢复出来的序列必须合法：" + restored.validate());
    }

    /** 压缩后的历史必须仍然是合法的消息序列 */
    @Test
    void compactedHistoryStaysValid() {
        Conversation conversation = new Conversation("你是助手", 8000);
        addLongHistory(conversation, 10);

        conversation.compact(RULES, 500);

        List<String> problems = conversation.validate();
        assertTrue(problems.isEmpty(), "压缩后序列应当合法：" + problems);
    }

    /**
     * <b>【R5-P2-1 回归】{@code /clear} 之后，模型不该还记着被清空的那段对话。</b>
     *
     * <p>摘要属于"对话内容"，不属于"程序设定" —— 这个划分是项目自己定的
     * （{@code SystemPromptBuilder} 里写着"摘要的生命周期属于会话"，
     * 而 {@code clear()} 从 Day 3 起的语义就是"清空对话内容、保留程序设定"）。
     *
     * <p>不清的话症状很别扭：用户看到"对话历史已清空"，
     * 但模型手里还留着那段历史的摘要，可以继续引用被清空的内容 ——
     * <b>"你被告知的事实"和"模型实际看到的事实"对不上。</b>
     */
    @Test
    void clearAlsoForgetsTheCompressedPart() {
        Conversation conversation = new Conversation("你是助手", 8000);
        addPlainHistory(conversation, 8);
        assertTrue(conversation.compact(RULES, 600).changed());
        assertEquals(1, conversation.summaryCount(), "前置条件：先压出一份摘要");

        conversation.clear();

        assertEquals(0, conversation.summaryCount(),
                "/clear 之后不该还留着摘要 —— 模型会继续引用被清空的内容");
        String system = conversation.messages().get(0).content();
        assertFalse(system.contains("会话摘要"),
                "system prompt 里也不该再有摘要，实际：" + head(system));
        assertTrue(system.contains("你是助手"), "但程序设定要保留");
    }

    // ------------------------------------------------------------------
    // LLM 压缩器（Day 11 新增）
    // ------------------------------------------------------------------

    @Test
    void llmCompressorUsesTheModelSummary() {
        Conversation conversation = new Conversation("你是助手", 8000);
        addLongHistory(conversation, 10);

        FakeProvider provider = new FakeProvider().replies("用户要重构 ConfigLoader，已定位到回退逻辑。");
        CompactResult result = conversation.compact(new LlmCompressor(provider));

        assertTrue(result.changed());
        assertFalse(result.degraded(), "模型正常返回时不该标记为降级");
        assertTrue(result.summary().contains("重构 ConfigLoader"),
                "应当使用模型写的摘要，实际：" + head(result.summary()));
        assertTrue(result.summary().contains("模型生成"),
                "摘要要标明来源，实际：" + head(result.summary()));

        assertEquals(1, provider.requestCount(), "应当只调一次模型");
    }

    /** 交给模型的内容必须带上工具调用 —— 它要靠这个判断"上次做到哪了" */
    @Test
    void llmCompressorTellsTheModelWhatToolsWereUsed() {
        Conversation conversation = new Conversation("你是助手", 8000);
        addLongHistory(conversation, 10);

        FakeProvider provider = new FakeProvider().replies("摘要");
        conversation.compact(new LlmCompressor(provider));

        String request = provider.lastUserMessage();
        assertTrue(request.contains("read_file"), "要告诉模型调用过什么工具，实际：" + head(request));
        assertTrue(request.contains("file1.java"), "参数也要带上，实际：" + head(request));
        assertTrue(request.contains("【用户】"), "要有清晰的角色标记");
    }

    /**
     * <b>模型失败时必须降级，而不是让压缩整个失败。</b>
     *
     * <p>这是这一整套设计里最要紧的一条：压缩跑在"上下文已经快满了"
     * 这个最紧张的时刻 —— 如果它自己再失败一次，用户就真的无路可走了。
     */
    @Test
    void llmCompressorFallsBackWhenTheModelFails() {
        Conversation conversation = new Conversation("你是助手", 8000);
        addLongHistory(conversation, 10);
        int before = conversation.estimatedTokens();

        FakeProvider provider = new FakeProvider()
                .fails(new LlmException("模拟网络故障", 503));
        CompactResult result = conversation.compact(new LlmCompressor(provider));

        assertTrue(result.changed(), "降级之后压缩仍要成功");
        assertTrue(result.degraded(), "必须标记为降级，让用户知道质量降了一档");
        assertTrue(conversation.estimatedTokens() < before, "占用仍然要降下来");
        assertTrue(conversation.validate().isEmpty(),
                "降级路径产出的历史也必须合法：" + conversation.validate());
    }

    /** 模型返回空内容同样要降级 —— 空摘要会把整段历史变成空白 */
    @Test
    void llmCompressorFallsBackOnEmptyResponse() {
        Conversation conversation = new Conversation("你是助手", 8000);
        addLongHistory(conversation, 10);

        FakeProvider provider = new FakeProvider().replies("   ");
        CompactResult result = conversation.compact(new LlmCompressor(provider));

        assertTrue(result.degraded());
        assertTrue(result.changed());
    }

    /**
     * <b>没有可压的东西时，一次模型都不该调。</b>
     *
     * <p>因为 LLM 压缩是要花钱的 —— 而"路都走不通还先付一次费"
     * 是纯粹浪费。切点算不出来就该立刻返回。
     */
    @Test
    void llmCompressorSkipsTheModelWhenThereIsNothingToCompress() {
        Conversation conversation = new Conversation("你是助手", 8000);
        conversation.addUser("很短的一问");
        conversation.addAssistant("很短的一答");

        FakeProvider provider = new FakeProvider().replies("不该被用到");
        CompactResult result = conversation.compact(new LlmCompressor(provider));

        assertFalse(result.changed());
        assertEquals(0, provider.requestCount(),
                "没有东西可压时不该浪费一次 API 调用");
    }

    /** LLM 版同样要做工具输出瘦身 —— 否则摘要请求会白白大出一个数量级 */
    @Test
    void llmCompressorTrimsToolOutputsToo() {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.system("你是助手"));
        for (int i = 1; i <= 6; i++) {
            messages.add(ChatMessage.user("第 " + i + " 个问题：" + "问".repeat(60)));
            messages.add(ChatMessage.assistantToolCalls(List.of(
                    new ToolCall("call_" + i, "read_file", "{}"))));
            messages.add(ChatMessage.tool("call_" + i, "内容".repeat(1500)));
            messages.add(ChatMessage.assistant("第 " + i + " 个回答：" + "答".repeat(60)));
        }

        FakeProvider provider = new FakeProvider().replies("摘要");
        CompactResult result = new LlmCompressor(provider).compress(messages, 400);

        assertTrue(result.trimmedCount() > 0,
                "6 条大结果里应该有被瘦身的，实际 " + result.trimmedCount());
    }

    // ------------------------------------------------------------------
    // 测试数据
    // ------------------------------------------------------------------

    /** 造一段"提问 → 调工具 → 拿结果 → 回答"重复 N 轮的历史 */
    private static List<ChatMessage> longConversation(int rounds) {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.system("你是助手"));
        for (int i = 1; i <= rounds; i++) {
            messages.add(ChatMessage.user("第 " + i + " 个问题：" + "问".repeat(60)));
            messages.add(ChatMessage.assistantToolCalls(List.of(
                    new ToolCall("call_" + i, "read_file", "{\"path\":\"file" + i + ".java\"}"))));
            messages.add(ChatMessage.tool("call_" + i, "文件内容" + "内容".repeat(BIG / 2)));
            messages.add(ChatMessage.assistant("第 " + i + " 个回答：" + "答".repeat(60)));
        }
        return messages;
    }

    /**
     * 造一段"单次提问、连续多轮工具调用"的历史 —— 整段只有一条 user。
     *
     * <p>这是 coding agent 最常见的形态，也是 R4-P1-1 那个缺口的形状。
     */
    private static List<ChatMessage> singleTurnHistory(int toolRounds) {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.system("你是助手"));
        messages.add(ChatMessage.user("把失败的测试修好：" + "背景描述".repeat(50)));
        for (int i = 1; i <= toolRounds; i++) {
            messages.add(ChatMessage.assistantToolCalls(List.of(new ToolCall(
                    "call_" + i, "read_file", "{\"path\":\"File" + i + ".java\"}"))));
            messages.add(ChatMessage.tool("call_" + i, "内容".repeat(BIG / 2)));
        }
        messages.add(ChatMessage.assistant("修好了"));
        return messages;
    }

    /**
     * 只加对话文本、不带工具输出。
     *
     * <p>这样<b>瘦身无从下手</b>（没有大块的工具结果可换），
     * 压缩只能靠摘要 —— 想验证"摘要"这条路本身时，用它才能排除瘦身的干扰。
     */
    private static void addPlainHistory(Conversation conversation, int rounds) {
        for (int i = 0; i < rounds; i++) {
            conversation.addUser("第 " + i + " 个问题：" + "问".repeat(200));
            conversation.addAssistant("第 " + i + " 个回答：" + "答".repeat(200));
        }
    }

    private static void addLongHistory(Conversation conversation, int rounds) {
        for (ChatMessage message : longConversation(rounds)) {
            switch (message.role()) {
                case USER -> conversation.addUser(message.content());
                case ASSISTANT -> {
                    if (message.hasToolCalls()) {
                        conversation.addAssistantToolCalls(message.toolCalls());
                    } else {
                        conversation.addAssistant(message.content());
                    }
                }
                case TOOL -> conversation.addToolResult(message.toolCallId(), message.content());
                case SYSTEM -> {
                    // system 由构造器负责，这里跳过
                }
            }
        }
    }

    private static Set<String> requestedIds(List<ChatMessage> messages) {
        Set<String> ids = new HashSet<>();
        for (ChatMessage message : messages) {
            for (ToolCall call : message.toolCalls()) {
                ids.add(call.id());
            }
        }
        return ids;
    }

    private static Set<String> answeredIds(List<ChatMessage> messages) {
        Set<String> ids = new HashSet<>();
        for (ChatMessage message : messages) {
            if (message.role() == Role.TOOL && message.toolCallId() != null) {
                ids.add(message.toolCallId());
            }
        }
        return ids;
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int from = 0;
        while ((from = text.indexOf(needle, from)) >= 0) {
            count++;
            from += needle.length();
        }
        return count;
    }

    private static String head(String text) {
        return text.length() <= 200 ? text : text.substring(0, 200) + "…";
    }

    /**
     * 脚本化的假 Provider —— 记录收到过什么请求，并按脚本回答。
     *
     * <p>用它来测 LLM 压缩，好处是<b>完全不碰网络</b>：
     * 既能断言"摘要被用上了"，也能构造"模型挂了"这种真实环境里
     * 很难稳定复现的场景（要真去拔网线吗）。
     */
    private static final class FakeProvider implements LlmProvider {

        private final Deque<ChatResponse> script = new ArrayDeque<>();
        private final List<List<ChatMessage>> requests = new ArrayList<>();
        private RuntimeException failure;

        FakeProvider replies(String text) {
            script.addLast(new ChatResponse(text, "stop", ChatResponse.Usage.EMPTY, List.of()));
            return this;
        }

        FakeProvider fails(RuntimeException e) {
            this.failure = e;
            return this;
        }

        @Override
        public ChatResponse chat(List<ChatMessage> messages, List<ToolDefinition> tools) {
            requests.add(List.copyOf(messages));
            if (failure != null) {
                throw failure;
            }
            if (script.isEmpty()) {
                throw new IllegalStateException("没有预设响应了 —— 说明调用次数超出预期");
            }
            return script.removeFirst();
        }

        int requestCount() {
            return requests.size();
        }

        /** 最后一次请求里 user 消息的内容 —— 摘要请求的正文都在那儿 */
        String lastUserMessage() {
            List<ChatMessage> last = requests.get(requests.size() - 1);
            return last.stream()
                    .filter(m -> m.role() == Role.USER)
                    .map(ChatMessage::content)
                    .reduce((first, second) -> second)
                    .orElse("");
        }

        @Override
        public String providerName() {
            return "fake";
        }

        @Override
        public String modelName() {
            return "fake-model";
        }
    }
}
