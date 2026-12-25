package com.clicoding.agent;

import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.ChatResponse;
import com.clicoding.llm.Role;
import com.clicoding.llm.ToolCall;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话状态 —— 对话历史的唯一持有者。
 *
 * <p><b>为什么要把它从 Repl 里抽出来？</b>
 *
 * <p>Day 1 时历史只是一个裸的 {@code List<ChatMessage>}，操作散落在 Repl 各处：
 * 发送前 add、失败后 remove、清空时 removeIf……这些操作之间是有<b>隐含约束</b>的：
 * <ul>
 *   <li>消息必须 user / assistant 成对出现，否则模型会困惑</li>
 *   <li>system prompt 有且只有一条，且必须位于最前</li>
 *   <li>失败回滚时只能删最后一条，且它必须是 user</li>
 * </ul>
 *
 * <p>约束散落在调用方 = 迟早有人漏掉一条。把数据和操作它的方法放在一起，
 * 让约束<b>由类自己保证</b>，而不是靠调用方的自觉 —— 这就是封装（Encapsulation）
 * 的本质，也是"贫血模型"和"充血模型"的分野。
 *
 * <p>另一个好处：Day 11 的上下文压缩、Day 10 的会话持久化都要操作历史，
 * 有了这个类，它们只需和 Conversation 打交道，不用再去翻 Repl 的代码。
 */
public final class Conversation {

    private final List<ChatMessage> messages = new ArrayList<>();

    /** 模型的上下文窗口上限，用于计算占用率 */
    private final int contextWindow;

    /**
     * 消息出口 —— 每次历史发生变化时被通知（Day 10 加入）。
     *
     * <p>默认是 {@link MessageSink#NONE}（不做事），所以单元测试和
     * 不需要持久化的场景完全不受影响。会话持久化时传入写 JSONL 的实现。
     *
     * <p><b>它存在的意义见 {@link MessageSink} 的类注释：让"漏记一条消息"
     * 成为结构上不可能的事，而不是靠每个调用方的自觉。</b>
     */
    private final MessageSink sink;

    /**
     * 原始的程序设定（不含任何摘要）。
     *
     * <p>单独留一份是为了让压缩可以<b>重新组装</b> system 消息：
     * 摘要会随着压缩次数增加而累积，而基底始终是这一段。
     * 每次都从基底拼起，就不会出现"摘要套摘要"的层层嵌套。
     */
    private final String baseSystemPrompt;
    private String referenceContext = "";
    public int referenceContextTokens() { return TokenEstimator.estimate(referenceContext); }
    public int referenceContextChars() { return referenceContext.length(); }

    /** 临时参考层不进入消息日志，按最新记忆快照替换，并参与所有请求预算。 */
    public void setReferenceContext(String text) {
        String next = text == null ? "" : text;
        if (next.length() > 4000) throw new IllegalArgumentException("参考上下文超过 4000 字符");
        if (next.equals(referenceContext)) return;
        referenceContext = next;
        String system = composeSystem();
        if (!messages.isEmpty() && messages.get(0).role() == Role.SYSTEM) {
            if (system.isBlank()) messages.remove(0); else messages.set(0, ChatMessage.system(system));
        } else if (!system.isBlank()) messages.add(0, ChatMessage.system(system));
    }

    /**
     * 历次压缩产生的摘要，按时间顺序。
     *
     * <p><b>为什么是累积而不是只留最后一次？</b>
     * 因为每次压缩只覆盖"这一次压掉的那段"。如果用新摘要替换旧的，
     * 上一次压掉的内容就<b>永远消失了</b> —— 而它们并没有被重新总结过。
     * 累积下来，每一段被压掉的历史都有一份对应的摘要，信息不会凭空蒸发。
     */
    private final List<String> summaries = new ArrayList<>();

    // ---- 累积统计：整个进程生命周期内共消耗了多少 ----

    private int totalPromptTokens;
    private int totalCompletionTokens;

    /** 完成的对话轮数（一问一答算一轮） */
    private int turnCount;

    public Conversation(String systemPrompt, int contextWindow) {
        this(systemPrompt, contextWindow, MessageSink.NONE);
    }

    public Conversation(String systemPrompt, int contextWindow, MessageSink sink) {
        this.contextWindow = contextWindow > 0 ? contextWindow : ModelLimits.DEFAULT_CONTEXT_WINDOW;
        this.sink = sink == null ? MessageSink.NONE : sink;
        this.baseSystemPrompt = (systemPrompt == null) ? "" : systemPrompt;
        if (!baseSystemPrompt.isBlank()) {
            messages.add(ChatMessage.system(baseSystemPrompt));
            // 【刻意不通知 sink】system prompt 不进 transcript。
            //
            // 它是"程序设定"，不是"对话内容"——这个区分在 clear() 里已经立过一次
            // （清空对话不清空 system）。恢复时也应当用【当前】的程序设定：
            // 用户可能换了模型、改了 CLAUDE.md、或者我们发布了新版提示词，
            // 这些改动理应在恢复后生效，而不是被一份三天前的快照覆盖。
            //
            // 它也不是"丢失"：程序版本、模型、工作目录都记在会话元数据里，
            // 排查问题时够用了。
        }
    }

    // ------------------------------------------------------------------
    // 写操作：所有会改变历史的方法都在这里，便于审查约束
    // ------------------------------------------------------------------

    /**
     * 追加一条用户消息。
     *
     * <p>注意：调用后历史处于"user 已入队但还没有 assistant 回复"的中间态。
     * 如果请求失败，必须调用 {@link #rollbackLastUser()} 把它撤回，
     * 否则历史里会残留孤立的 user 消息。
     */
    public void addUser(String content) {
        append(ChatMessage.user(content));
    }

    /** 追加一条助手回复，并累加轮数 */
    public void addAssistant(String content) {
        append(ChatMessage.assistant(content));
        turnCount++;
    }

    /**
     * 追加一条"模型请求调用工具"的 assistant 消息。
     *
     * <p><b>【Day 5 的关键不变量】这条消息必须原样保留，不能简化成一句文本。</b>
     *
     * <p>因为紧随其后的每一条 tool 结果消息，都靠 {@code tool_call_id} 与它配对。
     * 如果这里只存一句 {@code "[想调用 read_file]"} 之类的摘要，
     * 后面的 tool 消息就成了"没有父亲的孤儿" —— 服务端会直接拒绝下一次请求，
     * 报"tool 消息找不到对应的 tool_call"。
     *
     * <p>注意它<b>不递增 turnCount</b>：一次用户提问中间可能夹着好几轮工具调用，
     * 那些都只是过程，不算"完成了一轮对话"。轮数的语义是"用户和 Agent
     * 交互了几个来回"，不该被内部动作污染。
     */
    public void addAssistantToolCalls(List<ToolCall> calls) {
        addAssistantToolCalls(null, calls);
    }

    /**
     * 记录一次"边说边调工具"的请求 —— 那句话也要存下来。
     *
     * <p>模型经常先说明意图再发起调用（"我先看看配置文件" + 调 read_file）。
     * 此前只存了 {@code tool_calls}，那句话被丢掉 ——
     * 界面上看得到，但模型自己再也看不到（历史里没有、transcript 里没有、
     * 因此摘要里也没有）。压缩之后尤其明显：意图全无，只剩一串工具名。
     *
     * @param preamble 调用前的那句话，可为 null
     */
    public void addAssistantToolCalls(String preamble, List<ToolCall> calls) {
        append(ChatMessage.assistantToolCalls(preamble, calls));
    }

    /**
     * 追加一条工具执行结果消息。
     *
     * <p>{@code toolCallId} 必须与之前某条 assistant 消息里的 {@link ToolCall#id()} 一致。
     * 这个方法在 {@link #validate()} 里会被交叉检查 —— 配错是隐性问题，
     * 程序不报错，只是模型开始答非所问。
     */
    public void addToolResult(String toolCallId, String content) {
        append(ChatMessage.tool(toolCallId, content));
    }

    /**
     * 追加一条消息并通知出口 —— <b>本类唯一的写入口</b>。
     *
     * <p>把"加入列表"和"通知出口"绑成一个动作，是 Day 10 引入持久化时
     * 最关键的一处结构约束：<b>只要所有写操作都经过这里，
     * 就不可能存在"消息进了历史但没进文件"的情况。</b>
     *
     * <p>反过来说，如果哪天有人新增了一个 addXxx 方法却直接写
     * {@code messages.add(...)}，持久化就会静默地漏掉这类消息。
     * 这也是为什么上面四个 add 方法里没有一个直接操作 messages ——
     * 让正确写法成为最省事的写法，比写一条"记得通知出口"的注释可靠得多。
     */
    private void append(ChatMessage message) {
        messages.add(message);
        sink.onAppend(message);
    }

    /**
     * 撤回最后一条用户消息（请求失败时调用）。
     *
     * <p>返回 {@code false} 表示最后一条不是 user 消息、或者历史为空 ——
     * 说明调用方的状态机出了问题，不该静默成功。
     *
     * @return 是否成功撤回
     */
    public boolean rollbackLastUser() {
        if (messages.isEmpty()) {
            return false;
        }
        if (messages.get(messages.size() - 1).role() != Role.USER) {
            return false;
        }
        messages.remove(messages.size() - 1);
        // 【Day 10】撤回也是一种"历史变化"，必须通知出口。
        // 注意文件里那条 user 消息【不会】被擦掉 —— transcript 是只追加的，
        // 出口收到通知后会追加一条 "rollback" 事件，恢复时重放到它就把消息弹出
        sink.onRollbackLast();
        return true;
    }

    /**
     * 清空对话内容，但<b>保留 system prompt</b>。
     *
     * <p>system prompt 是"程序设定"，不是"对话内容"。
     * 用户想清空的是聊天记录，不是把助手的身份设定也删掉。
     *
     * <p>另外，<b>累计 token 统计不清零</b> —— 它记录的是"本次进程一共花了多少"，
     * 属于账单维度，和对话是否清空无关。
     */
    public void clear() {
        // 【摘要也要清】—— 它属于"对话内容"，不属于"程序设定"。
        //
        // 这个划分是项目自己定的：SystemPromptBuilder 的注释写着
        // "第 ⑤ 层（摘要）的生命周期属于会话，不属于『程序设定』"；
        // 而 clear() 的语义从 Day 3 起就是"清空对话内容、保留程序设定"。
        // 两者一对照，摘要就该跟着 clear 一起走。
        //
        // 不清的话症状很别扭：用户看到"对话历史已清空"，
        // 但模型手里还留着那段历史的压缩摘要，可以继续引用被清空的内容
        // （人名、文件名、结论）—— "你被告知的事实"和
        // "模型实际看到的事实"对不上。（第五轮审查的 P2-1）
        summaries.clear();
        referenceContext = "";

        messages.removeIf(m -> m.role() != Role.SYSTEM);

        // 【必须重建 system 消息，只清 summaries 是不够的】
        //
        // 因为摘要在压缩时就已经【拼进 system 消息的文本里】了
        // （见 composeSystem）。清掉 summaries 列表之后，
        // 那条消息里还留着上次拼进去的摘要原文 —— 消息是不可变的 record，
        // 它不会跟着列表一起变。
        //
        // （这个漏洞是测试抓出来的：断言"system 里不该再有摘要"时发现
        //   summaryCount 已经是 0，而文本还在。
        //   【两个地方存着同一份信息，只清一处等于没清。】）
        if (!messages.isEmpty() && messages.get(0).role() == Role.SYSTEM) {
            String system = composeSystem();
            if (system.isBlank()) messages.remove(0); else messages.set(0, ChatMessage.system(system));
        }

        turnCount = 0;

        // 清空同样是"历史变化"。出口不会去删文件里的内容 ——
        // 它会追加一条 clear 事件，恢复时重放到那里就把前面收集的消息全丢掉
        sink.onClear();
    }

    // ------------------------------------------------------------------
    // 恢复（Day 10）
    // ------------------------------------------------------------------

    /**
     * 用持久化的历史填充会话（{@code --resume} 时调用）。
     *
     * <p><b>【关键】这里刻意不通知 sink。</b>
     *
     * <p>因为这些消息来自旧文件，而恢复流程已经把它们<b>复制进新文件</b>了
     * （见 {@code SessionStore.resume} 里传给 {@code Transcript.open} 的 seed）。
     * 如果这里再逐条通知一遍，新文件里就会出现<b>两份</b>历史 ——
     * 而且是那种不会报错、只会在下次恢复时表现为"每句话都说了两遍"的重复。
     *
     * <p>所以消息进历史的路径有两条，通知出口的规则正好相反：
     * <ul>
     *   <li>{@link #append}：<b>新产生</b>的消息 → 必须通知（否则会丢）</li>
     *   <li>{@code restore}：<b>已经存在</b>的消息 → 不能通知（否则会重）</li>
     * </ul>
     * 判断依据是"这条消息是第一次出现，还是从别处搬来的"。
     */
    public void restore(List<ChatMessage> history) {
        if (history == null) {
            return;
        }
        for (ChatMessage message : history) {
            if (message.role() == Role.SYSTEM) {
                // 跳过历史里的 system：用当前的程序设定（理由见构造器里的注释）
                continue;
            }
            messages.add(message);
        }
        // 轮数按历史里的用户消息条数重算。
        // 这是个近似值 —— 一次提问可能因失败被回滚，也可能中途被打断，
        // 所以它未必等于"完整完成的问答对数"。但 /context 里的轮数是给人看的参考值，
        // 不值得为精确性去持久化一个计数器（那又多一份可能失同步的状态）
        turnCount = (int) messages.stream().filter(m -> m.role() == Role.USER).count();
    }

    /**
     * 检查历史的结尾是否"悬空"，返回一句说明；结尾干净时返回 null。
     *
     * <p>崩溃可能停在三个位置，其中两个会留下"半截对话"：
     * <pre>
     *   停在 assistant 之后 → 干净，什么都不用做
     *   停在 user 之后      → 提问发出去了，回复没等到
     *   停在 tool 之后      → 工具跑完了，结果没回传给模型
     * </pre>
     *
     * <p>后两种为什么必须处理？因为<b>消息序列的合法性是硬约束</b>
     * （见 {@link #validate}）：以 user 或 tool 结尾的历史送去请求，
     * 轻则被服务端拒绝，重则让模型对着残缺的上下文硬答。
     *
     * <p>做法是补一条 assistant 说明，而<b>不是删掉那些消息</b> ——
     * 用户提问、工具执行都是真实发生过的事，删掉等于篡改历史。
     * 补一句"这里断了"既修好了结构，又保留了事实。
     */
    public String danglingTailNote() {
        if (messages.isEmpty()) {
            return null;
        }
        return switch (messages.get(messages.size() - 1).role()) {
            case USER -> "[上一次会话在此处中断] 你的提问已经记录，但没有等到回复。继续提问即可。";
            case TOOL -> "[上一次会话在此处中断] 工具已经执行完毕，但结果还没来得及回传给模型。"
                    + "继续提问即可。";
            default -> null;
        };
    }

    // ------------------------------------------------------------------
    // 上下文压缩（Day 11）
    // ------------------------------------------------------------------

    /**
     * 压缩历史：保留最近的一段，把更早的降级成摘要。
     *
     * <p>被压掉的消息<b>不会消失</b> —— 它们化作一段摘要并入 system prompt。
     * 所以模型仍然"记得"发生过什么，只是看不到细节了。
     *
     * <p><b>摘要为什么进 system 而不是作为一条普通消息插进去？</b>
     * 两个原因：
     * <ol>
     *   <li><b>不破坏消息序列的结构</b>。插一条消息要么用 user
     *       （会和保留区开头的 user 连成两条，有些服务端不接受连续同角色），
     *       要么用 assistant（那就在 system 后凭空冒出一句"我说过的话"，
     *       语义是假的）。而 system 本来就是"程序设定"，
     *       摘要恰好是同一类东西 —— <b>它是背景，不是对话</b></li>
     *   <li><b>它不参与后续压缩</b>。system 永远被摘出来不动，
     *       所以摘要不会在第二次压缩时被当成"旧消息"再压一遍</li>
     * </ol>
     *
     * @param keepBudget 保留区允许占用的 token 预算
     * @return 压缩结果；{@link CompactResult#changed()} 为 false 表示没压成
     */
    /** 用默认预算压缩 */
    /** 免费瘦身阶段；只替换工具正文，不删除消息，不生成摘要。 */
    public CompactResult trimToolOutputs(int budget) {
        int before = estimatedTokens();
        var trimmed = ToolOutputTrimmer.trim(messages, budget);
        if (!trimmed.changed()) return CompactResult.none(before);
        messages.clear();
        messages.addAll(trimmed.messages());
        List<ChatMessage> body = messages.stream().filter(m -> m.role() != Role.SYSTEM).toList();
        CompactResult result = new CompactResult(null, body, 0, before, estimatedTokens(),
                false, trimmed.trimmedCount());
        sink.onCompact(result);
        return result;
    }

    public CompactResult compact(ContextCompressor compressor) {
        return compact(compressor, (int) (contextWindow * DEFAULT_KEEP_RATIO));
    }

    /**
     * 压缩后，保留区允许占上下文窗口的比例。
     *
     * <p><b>为什么是 0.3，而不是"刚好压到线下"的 0.79？</b>
     *
     * <p>因为压缩的意义是<b>腾出空间给后续对话</b>，不是"这一次的请求刚好能发出去"。
     * 压到 0.79 的话下一轮又超了 —— 于是每轮都要压一次，
     * 而<b>每次压缩都有信息损失</b>。那是拿历史的完整性去换一个本来就不够的余量。
     *
     * <p><b>但也不能太小。</b> 保留区是模型眼前正在处理的上下文 ——
     * 砍到 0.1 的话它连"刚才在干什么"都记不住，会开始重复已经做过的事。
     */
    public static final double DEFAULT_KEEP_RATIO = 0.3;

    public CompactResult compact(ContextCompressor compressor, int keepBudget) {
        // 【注意它接受的是一个"压缩器"而不是自己动手压】
        //
        // 这样"用模型摘要还是规则摘要"就成了一个注入进来的选择，
        // Conversation 完全不需要知道 —— 它只管"压完之后怎么重建历史"。
        //
        // 这也让 Conversation 可以脱离网络测试：传一个假的压缩器进去就行，
        // 和 Day 5 用假 Provider 测 AgentLoop 是同一个手法。
        CompactResult result = compressor.compress(messages, keepBudget);
        if (!result.changed()) {
            return result;
        }
        // 摘要可能为空 —— 那是"只做了工具瘦身"的情况（占用已经被瘦身降下来了，
        // 不必再丢消息）。这时不该往 system 里塞一段空摘要
        String summary = SummaryBudget.fit(result.summary(), Math.max(1,
                (int) (contextWindow * SUMMARY_BUDGET_RATIO)));
        if (summary != null) summaries.add(summary);
        rebuild(result.kept());
        // 统计和持久化都以真正重建出的上下文为准，而不是压缩器的中间估计。
        CompactResult applied = new CompactResult(summary, result.kept(), result.droppedCount(),
                result.tokensBefore(), estimatedTokens(), result.degraded(), result.trimmedCount());
        sink.onCompact(applied);
        return applied;
    }

    /**
     * 恢复持久化的历史时，把历次摘要也带回来。
     *
     * <p>没有它的话，恢复出来的历史在消息层面是完整的，
     * 但"之前被压缩掉的那些"就彻底消失了 ——
     * 模型会看到一个从中间开始的对话，而不知道前面发生过什么。
     */
    public void applySummaries(List<String> restored) {
        if (restored == null || restored.isEmpty()) {
            return;
        }
        summaries.addAll(restored);
        rebuild(messages.stream().filter(m -> m.role() != Role.SYSTEM).toList());
    }

    /**
     * 用"基底设定 + 全部摘要"重建 system 消息，再接上保留区。
     *
     * <p>每次都从 {@link #baseSystemPrompt} 重新拼，而不是往现有的 system
     * 上追加 —— 后者会让摘要跟着摘要一起滚进去，越滚越长。
     */
    private void rebuild(List<ChatMessage> kept) {
        messages.clear();
        String system = composeSystem();
        if (!system.isBlank()) messages.add(ChatMessage.system(system));
        messages.addAll(kept);
    }

    /**
     * 摘要总量最多占上下文窗口的比例。
     *
     * <p>为什么要有这个上限？因为<b>摘要住在 system 里，而 system 永远不参与压缩</b> ——
     * 这是个刻意的设计（它是"程序设定"，不是"对话内容"），
     * 但也意味着：k 次压缩之后，system 会单调增长，而且<b>没有任何机制能把它降下来</b>。
     *
     * <p>极端情况下 system 自己就能撑满窗口，于是每次压缩算出来的
     * "保留区预算"都不够放，压缩彻底失效 —— 而失效的恰恰是唯一能救它的机制。
     *
     * <p>（第四轮审查的 P3-3。这类"防御机制自己成了问题"的形态值得记住：
     *   <b>任何只增不减的东西，都要问一句"它的上限在哪"。</b>）
     */
    private static final double SUMMARY_BUDGET_RATIO = 0.2;

    private String composeSystem() {
        String system = summaries.isEmpty() ? baseSystemPrompt : baseSystemPrompt + "\n\n" + joinSummariesWithinBudget();
        return referenceContext.isBlank() ? system : system + "\n\n" + referenceContext;
    }

    /**
     * 拼摘要，但受预算约束 —— <b>从最新的往回取</b>，超出的旧摘要丢掉并说明。
     *
     * <p>为什么从最新的往回取？因为越新的摘要越贴近当下 ——
     * 它对应的是最近被压掉的那段历史，和模型接下来要做的事关系最大。
     *
     * <p>为什么丢掉时要留一句话？参见这个项目里反复出现的那条原则：
     * <b>信息不完整时，最危险的不是缺失本身，是缺失被当成了完整。</b>
     * 不说明的话，模型会以为那些摘要不存在，也就是"更早什么都没发生过"。
     */
    private String joinSummariesWithinBudget() {
        int budget = Math.max(1, (int) (contextWindow * SUMMARY_BUDGET_RATIO));
        List<String> kept = new ArrayList<>();
        int used = 0;
        for (int i = summaries.size() - 1; i >= 0; i--) {
            int remaining = budget - used - (kept.isEmpty() ? 0 : 1);
            if (remaining <= 0) break;
            String original = summaries.get(i);
            String bounded = SummaryBudget.fit(original, remaining);
            kept.add(bounded);
            used += TokenEstimator.estimate(bounded) + (kept.size() > 1 ? 1 : 0);
            if (!bounded.equals(original)) break;
        }
        String joined = String.join("\n\n", kept.reversed());
        if (kept.size() < summaries.size()) joined += "\n[部分早期摘要已省略]";
        return SummaryBudget.fit(joined, budget);
    }

    /** 这次会话被压缩过几次 */
    public int summaryCount() {
        return summaries.size();
    }

    public boolean hasSummary() {
        return !summaries.isEmpty();
    }

    /** 历次摘要（按时间顺序），持久化与展示用 */
    public List<String> summaries() {
        return List.copyOf(summaries);
    }

    /** 记录一次 API 调用的用量，累加到会话总计 */
    public void recordUsage(ChatResponse.Usage usage) {
        if (usage == null) {
            return;
        }
        totalPromptTokens += usage.promptTokens();
        totalCompletionTokens += usage.completionTokens();
    }

    // ------------------------------------------------------------------
    // 读操作
    // ------------------------------------------------------------------

    /**
     * 返回发送给模型的消息列表（不可变快照）。
     *
     * <p>为什么要拷贝？如果直接把内部 list 暴露出去，调用方一句
     * {@code messages().clear()} 就能绕过所有约束把历史清空，
     * 而类内部的统计（turnCount 等）还停留在旧值 —— 状态就撕裂了。
     *
     * <p>用 {@link List#copyOf} 而不是 {@code Collections.unmodifiableList}：
     * 前者是<b>快照</b>（后续对原 list 的修改不影响它），
     * 后者是<b>视图</b>（原 list 一变它也跟着变）。发给模型的是"此刻的上下文"，
     * 快照语义更符合直觉。
     */
    public List<ChatMessage> messages() {
        return List.copyOf(messages);
    }

    /** 只读视图，用于纯展示场景（避免不必要的拷贝） */
    public List<ChatMessage> messagesView() {
        return Collections.unmodifiableList(messages);
    }

    /** 当前上下文的估算 token 数 */
    public int estimatedTokens() {
        return TokenEstimator.estimateMessages(messages);
    }

    /** 上下文占用率，0.0 ~ 1.0+ */
    public double usageRatio() {
        return (double) estimatedTokens() / contextWindow;
    }

    /** 是否接近窗口上限（超过 80%）。Day 11 的压缩会在这里触发 */
    public boolean isNearLimit() {
        return usageRatio() >= 0.8;
    }

    public int contextWindow() {
        return contextWindow;
    }

    public int messageCount() {
        return messages.size();
    }

    public int turnCount() {
        return turnCount;
    }

    public int totalPromptTokens() {
        return totalPromptTokens;
    }

    public int totalCompletionTokens() {
        return totalCompletionTokens;
    }

    // ------------------------------------------------------------------
    // 不变量校验
    // ------------------------------------------------------------------

    /**
     * 检查消息序列是否满足协议约束，返回发现的问题列表（空列表表示健康）。
     *
     * <p><b>为什么要有这个方法？</b>
     * 上下文一旦被破坏（比如将来做压缩时切错了位置），
     * 表现出来的症状是"模型回答变得莫名其妙"，而不是一个明确的报错 ——
     * 这种问题极难排查。有了校验方法，就可以在关键节点主动体检，
     * 把隐性问题变成显性问题。
     *
     * <p>这也叫"断言式编程"：与其相信状态是对的，不如随时能验证它是对的。
     */
    public List<String> validate() {
        List<String> problems = new ArrayList<>();

        // 约束 1：最多一条 system，且必须在最前
        long systemCount = messages.stream().filter(m -> m.role() == Role.SYSTEM).count();
        if (systemCount > 1) {
            problems.add("存在 " + systemCount + " 条 system 消息，应当只有 1 条");
        }
        if (!messages.isEmpty() && messages.get(0).role() != Role.SYSTEM && systemCount > 0) {
            problems.add("system 消息不在首位，模型可能忽略它");
        }

        // 约束 2：不能有空的用户消息，接口会拒绝
        for (int i = 0; i < messages.size(); i++) {
            ChatMessage m = messages.get(i);
            if (m.role() == Role.USER && m.isEmpty()) {
                problems.add("第 " + i + " 条是空的 user 消息");
            }
        }

        // 约束 3：结束位置必须"干净"
        if (!messages.isEmpty()) {
            Role last = messages.get(messages.size() - 1).role();
            if (last == Role.USER) {
                problems.add("最后一条是 user 消息，说明上一轮请求未完成或未回滚");
            } else if (last == Role.TOOL) {
                problems.add("最后一条是 tool 消息，说明工具结果回传后模型没有继续响应");
            }
        }

        // 约束 4：tool 消息与 assistant tool_calls 必须一一配对
        //
        // 【为什么这条最重要】配对错乱的症状是"模型开始答非所问"，
        // 而不是一个明确的报错 —— 属于最难排查的那类问题。
        // 服务端只会拒绝"tool 消息找不到对应调用"这一种情况，
        // "调用了但没给结果"反而可能被静默容忍，让模型在缺信息的情况下硬答。
        validateToolPairing(problems);

        return problems;
    }

    /**
     * 检查工具调用的配对完整性。
     *
     * <p>两个方向都要查：
     * <ul>
     *   <li><b>结果找不到请求</b>：tool 消息的 id 在历史里没有对应的 assistant tool_calls</li>
     *   <li><b>请求找不到结果</b>：assistant 声明了 tool_calls，但后面没有对应的 tool 消息</li>
     * </ul>
     * 后者更隐蔽 —— 有些服务端不报错，模型只能拿着残缺的上下文硬猜。
     *
     * <p>用 {@link LinkedHashMap} 而不是普通 Map：只为了输出问题时顺序稳定，
     * 便于对照排查（和 Day 4 累积器选 TreeMap 是同一个理由）。
     */
    private void validateToolPairing(List<String> problems) {
        // id -> 该调用请求所在的消息下标
        Map<String, Integer> awaitingResult = new LinkedHashMap<>();

        for (int i = 0; i < messages.size(); i++) {
            ChatMessage m = messages.get(i);

            if (m.role() == Role.ASSISTANT && m.hasToolCalls()) {
                for (ToolCall call : m.toolCalls()) {
                    awaitingResult.put(call.id(), i);
                }
            } else if (m.role() == Role.TOOL) {
                if (awaitingResult.remove(m.toolCallId()) == null) {
                    problems.add("第 " + i + " 条 tool 消息的 tool_call_id="
                            + m.toolCallId() + " 找不到对应的调用请求");
                }
            }
        }

        for (Map.Entry<String, Integer> e : awaitingResult.entrySet()) {
            problems.add("第 " + e.getValue() + " 条消息请求的 " + e.getKey() + " 没有对应的执行结果");
        }
    }
}
