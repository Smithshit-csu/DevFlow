package com.clicoding.agent;

import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.ChatResponse;
import com.clicoding.llm.LlmProvider;
import com.clicoding.llm.ToolCall;
import com.clicoding.llm.ToolDefinition;
import com.clicoding.tool.ToolRegistry;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Agent 循环 —— 本项目的核心，从"聊天机器人"到"智能体"的分界线。
 *
 * <p><b>一句话说清它做的事</b>：让模型看到自己动作的后果，并据此继续决策。
 *
 * <p><b>循环长什么样</b>（这就是 ReAct 模式：Reason + Act）：
 * <pre>
 *   ┌──────────────────────────────────────────────┐
 *   │  1. 把完整对话历史 + 工具定义发给模型          │
 *   │  2. 模型响应：                                 │
 *   │     ├─ 普通文本  → 结束，这就是最终回答        │
 *   │     └─ tool_calls → 继续第 3 步               │
 *   │  3. 执行工具，把结果作为 tool 消息追加到历史    │
 *   │  4. 回到第 1 步                               │
 *   └──────────────────────────────────────────────┘
 * </pre>
 *
 * <p><b>关键认知：循环不是目的，"把结果喂回模型"才是。</b>
 * 只是加个 while 而结果不喂回去，模型每轮都会重复同样的请求 ——
 * 因为它不知道上一轮已经执行过了。一旦结果喂回去，
 * 循环就成了自然产物：模型看到工具结果后会接着说话，
 * 如果还想调工具，下一轮就开始了。
 *
 * <p><b>终止条件是本类最重要的设计内容</b>，共四条：
 * <ol>
 *   <li><b>正常完成</b>：模型不再请求工具，直接给出回答</li>
 *   <li><b>轮数上限</b>：防止长任务无限跑下去烧钱</li>
 *   <li><b>重复调用检测</b>：模型原地打转时主动介入</li>
 *   <li><b>上下文耗尽</b>：继续下去请求会被拒绝，提前停下</li>
 * </ol>
 * 缺任何一条，都可能出现"跑了一晚上、账单几百块、什么也没干成"的事故。
 *
 * <p><b>面试点：ReAct 是什么？</b>
 * ReAct = Reasoning + Acting，出自 2022 年的论文《ReAct: Synergizing Reasoning
 * and Acting in Language Models》。核心思想是让模型<b>交替进行推理和行动</b>：
 * 先想一步（Reason），再做一步（Act），看到结果后再想下一步。
 * 相比"一次性生成完整答案"，ReAct 让模型能根据真实反馈修正方向 ——
 * 这正是它比"让模型直接写代码"更可靠的原因。
 *
 * <p>顺带一提：ReAct 论文里的"推理"部分是让模型显式输出思考过程（Thought）。
 * 现代模型（尤其是带推理能力的）把这部分内化了，但"行动 → 观察 → 再行动"
 * 这个骨架完全没变。
 */
public final class AgentLoop {

    /**
     * 默认轮数上限。
     *
     * <p>轮数需要在两个方向之间平衡：
     * <ul>
     *   <li>太小 → 复杂任务（探索项目结构、多文件修改）做不完</li>
     *   <li>太大 → 模型陷入循环时，要烧掉更多 token 才被拦住</li>
     * </ul>
     * 默认 30 轮，允许跨模块调查；CLI 可以配置预算，评测和子 Agent 使用各自显式预算。
     */
    public static final int DEFAULT_MAX_ROUNDS = 30;

    /**
     * 连续多少次完全相同的工具调用，判定为陷入循环。
     *
     * <p><b>为什么是"连续"而不是"累计"？</b>
     * 因为正常的 Agent 会重复调用同一个工具 —— 比如依次读取 5 个文件，
     * 参数不同；或者读取 → 修改 → 再读取验证，中间隔了别的调用。
     * 只有<b>连续且参数完全一致</b>，才是真正的原地打转。
     *
     * <p>取 3 而不是 2，是留一次"宽容"：模型第一次失败后重试同一调用可能是合理的
     * （比如刚才是网络抖动）。第三次还是原样，就几乎不可能是巧合了。
     *
     * <p><b>语义约定</b>：这个值指的是"<b>连续相同调用的总次数</b>"，
     * 含第一次。也就是说第 1、2、3 轮发出完全相同的调用时，在第 3 轮中断。
     * （实现上由 {@code consecutiveSameCalls} 保证 —— 它初值为 1 而非 0，
     * 否则实际会拖到第 4 轮才触发。）
     */
    private static final int LOOP_DETECT_THRESHOLD = 3;

    /**
     * 上下文占用超过这个比例就主动停止。
     *
     * <p>取 0.9 而不是 1.0：留出余量，因为<b>下一次请求还要把新内容加进去</b>。
     * 等到 100% 才停，那时已经发不出请求了 —— 又变成"等服务端报错"的被动模式。
     */
    private static final double CONTEXT_STOP_RATIO = 0.9;

    // 注：「压缩后保留多少」这个策略不在这里 —— 它是压缩本身的参数，
    // 归 Conversation.DEFAULT_KEEP_RATIO 管。AgentLoop 只负责"何时触发"。

    private final LlmProvider provider;
    private final ToolRegistry tools;
    private final boolean stream;
    private final int maxRounds;

    /**
     * 上下文压缩器（Day 11）。
     *
     * <p>循环接近窗口上限时用它把历史压短。
     *
     * <p><b>为什么是注入的而不是这里 new 一个？</b>
     * 因为"用模型摘要还是规则摘要"是个会变的选择（省钱 / 离线 / 质量优先），
     * 而 AgentLoop 的核心职责是跑循环，不该管这个。
     * 注入进来的话，测试里还能塞一个假的压缩器，
     * <b>让"压缩被触发了没有"这件事可以脱离网络验证。</b>
     */
    private final ContextCompressor compressor;

    /**
     * 工具执行调度器（Day 13）。
     *
     * <p>它负责"本轮这几个调用该怎么跑"——只读的并发、有副作用的串行。
     * 循环本身不需要知道这件事，所以这里只是把它建出来、转交给它。
     *
     * <p>不是注入的：调度策略不随场景变化（不像压缩器要在"省钱 / 质量"之间选），
     * 多一个构造参数只会让所有调用点都多传一个没人会改的值。
     */
    private final ToolRunner toolRunner;
    private final java.util.function.Function<String, String> referenceSource;

    public AgentLoop(LlmProvider provider, ToolRegistry tools, boolean stream) {
        this(provider, tools, stream, DEFAULT_MAX_ROUNDS, new LlmCompressor(provider));
    }

    public AgentLoop(LlmProvider provider, ToolRegistry tools, boolean stream, int maxRounds) {
        this(provider, tools, stream, maxRounds, new LlmCompressor(provider));
    }

    public AgentLoop(LlmProvider provider, ToolRegistry tools, boolean stream, int maxRounds,
                     ContextCompressor compressor) {
        this(provider, tools, stream, maxRounds, compressor, query -> "");
    }
    public AgentLoop(LlmProvider provider, ToolRegistry tools, boolean stream, int maxRounds,
                     ContextCompressor compressor, java.util.function.Function<String, String> referenceSource) {
        this.provider = provider;
        this.tools = tools;
        this.stream = stream;
        this.maxRounds = maxRounds > 0 ? maxRounds : DEFAULT_MAX_ROUNDS;
        this.compressor = (compressor == null) ? new RuleBasedCompressor() : compressor;
        this.toolRunner = new ToolRunner(tools);
        this.referenceSource = referenceSource;
    }

    /**
     * 跑一次完整的 Agent 循环，直到模型给出最终回答或触发终止条件。
     *
     * <p>方法会<b>直接修改 conversation</b>：追加 assistant 的调用请求、
     * tool 的执行结果、最终的 assistant 回答。调用方不需要（也不应该）
     * 自己去拼这些消息 —— 消息序列的正确性是这个类要保证的不变量。
     *
     * @param conversation 会话状态，循环过程中会被持续追加消息
     * @param listener     事件回调，用于展示进度
     * @return 结束状态与最终文本
     */
    public AgentResult run(Conversation conversation, AgentListener listener) {
        try (var span = com.clicoding.trace.Trace.span("agent", java.util.Map.of("model", provider.modelName()))) {
            AgentResult result = runInternal(conversation, listener);
            span.finish(result.status().name(), java.util.Map.of("rounds", result.rounds()));
            return result;
        }
    }

    private AgentResult runInternal(Conversation conversation, AgentListener listener) {
        List<ToolDefinition> toolDefs = tools.definitions();
        long reserve = (long) TokenEstimator.estimateTools(toolDefs) + Math.max(0, provider.maxOutputTokens());

        // 记录上一次的工具调用签名与"连续相同次数"，用于检测原地打转。
        // 计数含当前这一次：第 1 轮记为 1，之后每轮相同就 +1
        String lastSignature = null;
        int consecutiveSameCalls = 0;

        for (int round = 1; round <= maxRounds; round++) {
            if (Thread.currentThread().isInterrupted()) {
                conversation.addAssistant("[任务已取消] 已保留此前实际执行的结果。");
                return AgentResult.of(AgentResult.Status.CANCELLED, null, round - 1, "任务已取消");
            }
            String query = conversation.messages().stream().filter(m -> m.role() == com.clicoding.llm.Role.USER)
                    .reduce((before, after) -> after).map(ChatMessage::content).orElse("");
            try { conversation.setReferenceContext(referenceSource.apply(query)); }
            catch (RuntimeException e) {
                conversation.setReferenceContext("");
                listener.onWarning("参考上下文不可用，已移除本轮参考：" + e.getClass().getSimpleName());
            }
            if (Thread.currentThread().isInterrupted()) {
                conversation.addAssistant("[任务已取消] 参考资料读取已停止，未继续请求模型。");
                return AgentResult.of(AgentResult.Status.CANCELLED, null, round - 1, "参考资料读取期间取消");
            }

            // ---- 上下文吃紧时先尝试压缩（Day 11）----
            //
            // 【顺序：先压缩，后判断是否停止】
            //
            // Day 11 之前这里只有"停止"一条路：撞上窗口就告诉用户
            // "上下文满了，请 /clear 开始新对话"——安全，但整段对话作废。
            // 加了压缩之后，同样的情况下多了一条出路：
            // 把早期历史降级成摘要，腾出空间继续干。
            //
            // 这个顺序不能反。先判断停止的话，压缩永远没机会执行 ——
            // 而那正是它最该被执行的时候。
            if (requestRatio(conversation, reserve) >= 0.8) {
                // 【兜底 try】压缩器的接口契约是"不应该抛异常"，实现也照做了。
                // 但契约是靠自觉维持的，而这里一旦有异常冒出去，
                // 整个 Agent 循环就停了 —— 用户会看到一句与本轮任务毫无关系的异常。
                //
                // 【压缩失败的最坏后果应该是"没压成"，而不是"任务中断"】
                // —— 最坏也不过是继续往下走，然后被下面的 90% 判断拦停，
                // 那时给出的提示才是用户看得懂的。
                //
                // （第四轮审查的 P3-1：实现只 catch 了 LlmException、
                //   调用点也没有 try，非 LlmException 会一路击穿到 REPL。）
                try {
                    CompactResult trimmed = conversation.trimToolOutputs((int) Math.max(1, conversation.contextWindow() * 0.5 - reserve));
                    if (trimmed.changed()) listener.onCompact(trimmed);
                    // 免费阶段已恢复安全余量时，不再额外请求模型摘要。
                    if (requestRatio(conversation, reserve) >= 0.8) {
                        CompactResult compacted = conversation.compact(compressor, (int) Math.max(1, conversation.contextWindow() * 0.3 - reserve));
                        if (compacted.changed()) listener.onCompact(compacted);
                    }
                } catch (RuntimeException e) {
                    listener.onWarning("上下文压缩失败（" + e.getClass().getSimpleName()
                            + "），本轮继续运行：" + e.getMessage());
                }
            }

            // ---- 终止条件 ④：压缩之后仍然耗尽 ----
            //
            // 走到这里说明压缩也救不回来了。什么时候会这样？
            //   · 单条消息本身就超过保留预算（比如一次读进一个巨大的文件）
            //   · 保留区是一整批尚未观察的工具结果，无法在不破坏配对的前提下缩短
            // 这两种情况下"停下来并说清楚"仍然是对的处置。
            if (requestRatio(conversation, reserve) >= CONTEXT_STOP_RATIO) {
                String note = String.format("请求预算已用 %.0f%%（含工具定义及回复预留），已停止本轮处理。",
                        requestRatio(conversation, reserve) * 100);
                listener.onWarning(note);

                // 【P2 修复】必须补一条 assistant 收尾消息。
                //
                // 不补的话，历史会以 user（首轮触发时）或 tool（后续轮触发时）结尾 ——
                // 前者会让 Conversation.validate() 自报"最后一条是 user 消息"，
                // 后者在下次提问时会让历史里出现两个连续的 user 消息。
                // 项目自己定的约束，自己得守住。
                // 走到这里说明【压缩已经试过但没救回来】，所以提示里不该再推荐压缩 ——
                // 推荐一个刚失败的办法，只会让用户多试一次然后再次失望
                conversation.addAssistant("[循环已中断] " + note
                        + " 自动压缩没能把占用降下来（可能是单条消息本身就太大）。"
                        + "请拆小任务，检查模型窗口或 --max-tokens 配置，或用 /clear 开始新对话。");

                return AgentResult.of(AgentResult.Status.CONTEXT_EXHAUSTED,
                        null, round - 1, note);
            }

            listener.onRoundStart(round, maxRounds);

            // ---- 第 1 步：调用模型 ----
            ChatResponse response;
            try { response = callModel(conversation, toolDefs, listener); }
            catch (RuntimeException e) {
                if (!Thread.currentThread().isInterrupted()) throw e;
                listener.onRoundEnd();
                conversation.addAssistant("[任务已取消] 模型请求被中断，已保留此前执行结果。");
                return AgentResult.of(AgentResult.Status.CANCELLED, null, round, "任务已取消");
            }
            conversation.recordUsage(response.usage());
            listener.onRoundEnd();
            if (Thread.currentThread().isInterrupted()) {
                conversation.addAssistant("[任务已取消] " + response.contentOrEmpty());
                return AgentResult.of(AgentResult.Status.CANCELLED, response.contentOrEmpty(), round, "任务已取消");
            }

            // 必须在记录 tool_calls 之前拒绝半截响应，避免执行模型尚未确认的操作。
            if (response.isIncomplete() || response.isTruncated()) {
                String note = "模型响应不完整，已停止；本次响应中的工具调用未执行。";
                conversation.addAssistant(response.contentOrEmpty() + "\n[响应不完整] " + note);
                listener.onWarning(note);
                return AgentResult.of(AgentResult.Status.INCOMPLETE,
                        response.contentOrEmpty(), round, note);
            }

            // ---- 终止条件 ①：模型不再请求工具，任务完成 ----
            if (!response.wantsToolCall()) {
                String text = response.contentOrEmpty();
                conversation.addAssistant(text);

                // 【P1 修复】连接被掐断时，上面的文本可能只是半句话。
                // 必须明确告诉用户 —— 否则他会以为模型就说了这么多，
                // 而模型下一轮还会基于这段残缺内容继续推理
                if (response.isIncomplete()) {
                    listener.onWarning("响应流被中途中断，上面的回答可能不完整"
                            + "（未收到结束标记）。可以重新提问，或换个说法再试一次。");
                }
                return AgentResult.completed(text, round);
            }

            // ---- 终止条件 ③：重复调用检测 ----
            // 注意检测放在"写入历史之前"：这样中断时历史里不会残留
            // 一组没有对应结果的 tool_calls（那会让下一次请求直接失效）
            //
            // 【P2 修复】这里曾经用 repeatCount 从 0 起算，导致实际要等到
            // 第 4 轮才中断，和常量注释、文档里宣称的"连续 3 次"差一次。
            // 现在改成语义直白的"连续相同次数（含当前这次）"：
            // 第 1 轮记为 1，第 2 轮记为 2，第 3 轮记为 3 → 触发
            String signature = signatureOf(response.toolCalls());
            if (signature.equals(lastSignature)) {
                consecutiveSameCalls++;
            } else {
                consecutiveSameCalls = 1;
                lastSignature = signature;
            }

            if (consecutiveSameCalls >= LOOP_DETECT_THRESHOLD) {
                String note = "检测到连续 " + consecutiveSameCalls + " 次完全相同的工具调用，已停止。"
                        + "\n可能是任务无法用现有工具完成，或工具返回的错误信息不够明确。";
                listener.onWarning(note);
                // 补一条 assistant 消息收尾，保证消息序列以 assistant 结束 ——
                // 否则下一次用户提问时，历史里会出现两个连续的 user 消息
                conversation.addAssistant("[循环已中断] " + note);
                return AgentResult.of(AgentResult.Status.LOOP_DETECTED,
                        null, round, signature);
            }

            // ---- 第 2 步：把模型的调用请求原样记入历史 ----
            // 【关键】必须是原始的 tool_calls 消息，不能简化成一句文本 ——
            // 后面的 tool 结果消息要靠 tool_call_id 和它配对，配对失败模型会彻底懵掉
            //
            // 【R4-P3-6】同时记下"调用前说的那句话"。模型经常边说边调
            // （"我先看看配置文件" + read_file），而那句话此前被丢掉了 ——
            // 界面上看得到，但历史里没有、于是摘要里也没有，
            // 压缩之后模型的意图就完全消失了，只剩一串工具名。
            conversation.addAssistantToolCalls(response.contentOrEmpty(), response.toolCalls());

            // ---- 第 3 步：执行工具，结果回传 ----
            executeToolCalls(response.toolCalls(), conversation, listener);
            if (Thread.currentThread().isInterrupted()) {
                conversation.addAssistant("[任务已取消] 已保留执行结果，未继续请求模型。");
                return AgentResult.of(AgentResult.Status.CANCELLED, null, round, "任务已取消");
            }
        }

        // ---- 终止条件 ②：达到轮数上限 ----
        String note = "已达到最大轮数 " + maxRounds + " 轮，任务可能尚未完成。";
        listener.onWarning(note);
        conversation.addAssistant("[达到轮数上限] " + note);
        return AgentResult.of(AgentResult.Status.MAX_ROUNDS, null, maxRounds, note);
    }

    // ------------------------------------------------------------------

    /**
     * 调用模型。流式与非流式的差异被收敛在这里。
     *
     * <p>两种模式对监听器暴露的是<b>同一个事件</b>（onTextDelta）：
     * 流式会回调很多次，非流式只回调一次。这样监听方不需要写两套分支。
     */
    private static double requestRatio(Conversation conversation, long reserve) {
        return ((double) conversation.estimatedTokens() + reserve) / conversation.contextWindow();
    }

    private ChatResponse callModel(Conversation conversation, List<ToolDefinition> toolDefs,
                                   AgentListener listener) {
        List<ChatMessage> context = conversation.messages();
        if (stream) {
            return provider.chatStream(context, toolDefs, listener::onTextDelta);
        }
        ChatResponse response = provider.chat(context, toolDefs);
        listener.onTextDelta(response.contentOrEmpty());
        return response;
    }

    /**
     * 执行本轮请求的所有工具，并把结果追加到历史。
     *
     * <p><b>执行策略由 {@link ToolRunner} 决定</b>（Day 13）：只读的并发、
     * 有副作用的串行，而结果顺序始终与请求顺序一致。这里只负责
     * "把结果写进历史"这一件事 —— <b>调度和记账分开，两边都能单独讲清楚</b>。
     *
     * <p>Day 5 到 Day 12 期间这里是"无脑 for 循环"，当时给的理由是
     * "并发无法保证顺序，而先写后读 ≠ 先读后写"。那个理由今天依然成立，
     * 变的只是结论：<b>能保证顺序的并发是存在的</b> ——
     * 只读调用之间本来就不存在时序依赖。
     *
     * <p><b>每个工具的结果都必须回传，一个都不能少。</b>
     * 如果模型请求了 3 个调用而只回传了 2 个结果，服务端会因为
     * "tool_calls 与 tool 结果数量不匹配"直接拒绝下一次请求。
     * 并发路径把任何异常都转成了失败结果，正是为了守住这条 ——
     * <b>"漏一条"和"报个错"的后果完全不对等。</b>
     */
    private void executeToolCalls(List<ToolCall> calls, Conversation conversation,
                                  AgentListener listener) {
        for (ToolRunner.Outcome outcome : toolRunner.run(calls, listener)) {
            // 回传完整内容而非摘要 —— 模型需要看到真实的细节才能做判断。
            // 注意 result.note() 刻意【不】写进历史：那是给用户看的元信息
            // （比如"子 Agent 跑了 5 轮"），模型不需要它
            conversation.addToolResult(outcome.call().id(), outcome.result().content());
        }
    }

    /**
     * 为一组工具调用生成"签名"，用于识别重复。
     *
     * <p>签名 = 所有调用的「工具名 + 参数」按顺序拼接。
     * 只有<b>名字和参数都完全一致</b>才算重复 —— 这很关键：
     * 连续读 5 个不同文件是正常行为，连续 3 次读同一个文件才是异常。
     */
    private static String signatureOf(List<ToolCall> calls) {
        return calls.stream()
                .map(c -> c.name() + "(" + c.argumentsOrEmptyObject() + ")")
                .collect(Collectors.joining(" + "));
    }
}
