package com.clicoding.agent;

import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.ChatResponse;
import com.clicoding.llm.LlmException;
import com.clicoding.llm.LlmProvider;
import com.clicoding.llm.ToolCall;

import java.util.List;
import java.util.stream.Collectors;

/**
 * LLM 压缩器 —— 让模型真的读懂历史，再写出摘要。
 *
 * <h2>一、它比规则摘要强在哪</h2>
 *
 * <p>规则摘要只能记"发生过什么"：
 *
 * <pre>
 *   - 用户：把那个读取逻辑改一下
 *   - 我调用了 read_file({"path":"FileSupport.java"})
 *   - 工具结果（87 行）：package com.clicoding.tool; ...
 *   - 我：我建议加一个参数控制编码回退
 * </pre>
 *
 * <p>模型摘要能记"这意味着什么"：
 *
 * <pre>
 *   用户在修复 FileSupport 的编码自适应问题。已经定位到 readText 方法的
 *   回退逻辑写得不够明确，我提出加一个 boolean 参数控制是否允许回退，
 *   用户同意了这个方向，但还没开始改代码。
 * </pre>
 *
 * <p>差别在于：<b>前者是流水账，后者是"接下来该干什么"的上下文。</b>
 * 而模型压缩完之后要接着干活，它真正需要的恰恰是后者。
 *
 * <h2>二、代价：一次"逆向操作"的请求</h2>
 *
 * <p>这里有个看起来矛盾的地方：<b>上下文快满了，我们却要再发一次大请求。</b>
 *
 * <p>算笔账就清楚了（以 64K 窗口为例）：
 *
 * <pre>
 *   不压缩：每轮都发全量 60K，跑 5 轮 = 300K 的输入
 *   压缩一次：发 40K 做总结（一次性）+ 之后每轮只发 20K × 5 轮 = 140K
 * </pre>
 *
 * <p><b>发一次大的，是为了之后每一轮都变小。</b> 只要后面还要跑两轮以上，
 * 这笔账就是赚的 —— 而"上下文满了"这个状态本身就意味着还有活要干。
 *
 * <h2>三、三层防护，保证它不会把事情搞砸</h2>
 *
 * <ol>
 *   <li><b>先瘦身再总结</b> —— 工具输出先换成引用，摘要请求的输入能小一个数量级。
 *       而且"读了个什么文件"本来就该由模型重新读，而不是塞进摘要里</li>
 *   <li><b>摘要请求本身有长度上限</b> —— 超过就<b>直接降级</b>，
 *       不硬发一个注定超窗口的请求</li>
 *   <li><b>任何失败都降级到规则摘要</b> —— 网络抖了、限流了、余额不足了，
 *       压缩这件事仍然做成，只是质量降一档</li>
 * </ol>
 *
 * <p><b>第 3 条是这一整套设计里最要紧的。</b> 压缩跑在"上下文已经快满了"
 * 这个最紧张的时刻 —— 如果它自己再失败一次，用户就真的无路可走了。
 * 所以这里的原则是：<b>宁可降级，绝不失败。</b>
 *
 * <h2>四、和规则版的关系</h2>
 *
 * <p>不是二选一，是<b>主备</b>。{@link RuleBasedCompressor} 是这里的兜底路径 ——
 * 被压掉的消息怎么变成摘要这件事有两套实现，而"切在哪、丢哪些"
 * 那部分（{@link Compactor#plan}）两者共用。
 *
 * <p>换句话说：<b>易错的部分只有一份实现，变化的部分才允许有两份。</b>
 */
public final class LlmCompressor implements ContextCompressor {

    /**
     * 交给模型的总结指令。
     *
     * <p><b>写这个 prompt 时最花心思的是"可以省略"那一段。</b>
     * 不告诉模型什么该丢，它会把代码原文也抄进摘要里 ——
     * 那等于没压缩。
     *
     * <p>而"不确定的不要写"是最关键的一条：<b>摘要里编造的内容，
     * 之后会被当成事实参与推理</b>，而它没有任何办法被纠正
     * （因为原文已经不在上下文里了，无从对照）。
     * 宁可漏掉，也不能编 —— <b>漏掉的信息可以重新获取，编造的信息无法识别。</b>
     */
    private static final String SUMMARY_PROMPT = """
            你是对话摘要助手。下面给你一段「编程助手与用户」的历史对话，
            因为它太长了需要压缩，请你把它总结成简洁的要点。

            【必须保留】
            - 用户的目标、需求，以及明确提出的约束条件
            - 已经做出的关键决定，以及做出这个决定的原因
            - 涉及的文件路径、类名、方法名、命令等具体标识
            - 尚未完成的事项、下一步要做的事

            【可以省略】
            - 具体的代码内容、命令输出、文件内容（这些都能重新获取）
            - 过程性的描述、试探性的尝试、寒暄

            【要求】
            - 用要点列表输出，控制在 300 字以内
            - 直接输出摘要正文，不要任何前言、后语或解释
            - 不确定的信息不要写进去 —— 宁可漏掉，也不要编造
            """;

    /**
     * 单个工具结果在摘要请求里最多呈现多少字符。
     *
     * <p>摘要不需要知道工具返回的每一个字符 —— 它只需要知道"读了什么、大概是什么"。
     * 给太多反而会淹没真正重要的对话内容。
     */
    private static final int TOOL_SNIPPET_CHARS = 1200;

    /**
     * 摘要请求里 digest 最多占模型窗口的比例。
     *
     * <p>留出余量给：system prompt（摘要指令）、以及模型的<b>输出</b>。
     * 取 0.4 是个折中 —— 太小会让本该能总结的历史被迫降级，
     * 太大则容易在服务端那侧超窗。
     */
    private static final double DIGEST_WINDOW_RATIO = 0.4;

    /**
     * 中文场景下 1 token 约等于几个字符。
     *
     * <p>取 2 是<b>保守</b>的：中文实际约 2 字符/token，英文约 4。
     * 按 2 折算意味着"把预算算小一点" —— 宁可提前降级，也不要发一个超窗的请求。
     * （和 {@code TokenEstimator} 里"低估压缩率"的取舍是同一个方向。）
     */
    private static final int CHARS_PER_TOKEN = 2;

    private final LlmProvider provider;

    /**
     * 摘要请求的输入上限（字符）—— <b>按模型窗口推导，不是定值</b>。
     *
     * <p>超过它就<b>不再尝试</b>，直接降级到规则摘要。
     *
     * <p>为什么是"放弃"而不是"截断后硬发"？因为截断会丢掉中间一段内容 ——
     * 而模型不知道那是截断的，它会对着残缺的历史总结，
     * 得出的摘要<b>看起来完整、实际有洞</b>。这比"没摘要"危险得多。
     *
     * <p><b>【R4-P3-2】这里曾经是固定的 60000 字符。</b>
     * 那对 64K 窗口大致合适，但对 8K 窗口的模型来说，
     * 60000 字符 ≈ 30000 token，<b>必然超窗</b> ——
     * 于是每次压缩都先白付一次注定失败的请求，再降级到规则摘要。
     * 用户为一次"一定失败"的调用付了钱，还多等了一个来回。
     */
    private final int maxDigestChars;
    private final int maxSummaryTokens;

    public LlmCompressor(LlmProvider provider) {
        this(provider, ModelLimits.DEFAULT_CONTEXT_WINDOW);
    }

    /**
     * @param contextWindow 模型窗口大小 —— 用它推导 digest 的上限
     */
    public LlmCompressor(LlmProvider provider, int contextWindow) {
        this.provider = provider;
        this.maxDigestChars = digestBudgetChars(contextWindow);
        this.maxSummaryTokens = Math.max(32, Math.min(1024, contextWindow / 10));
    }

    private static int digestBudgetChars(int contextWindow) {
        int window = contextWindow > 0 ? contextWindow : ModelLimits.DEFAULT_CONTEXT_WINDOW;
        return (int) (window * DIGEST_WINDOW_RATIO) * CHARS_PER_TOKEN;
    }

    @Override
    public CompactResult compress(List<ChatMessage> messages, int keepBudget) {
        // 【先记下操作前的大小】—— 展示"省了多少"要以它为分母，
        // 而算完 Plan 之后列表已经瘦过身了，那时再取就晚了
        int tokensBefore = TokenEstimator.estimateMessages(messages);

        // ① 工具输出瘦身 —— 让接下来要发出去的东西尽可能小
        ToolOutputTrimmer.TrimResult trimmed = ToolOutputTrimmer.trim(messages, keepBudget);

        // ② 算切点（与规则版共用同一份实现，见 Compactor#plan 的注释）
        Compactor.Plan plan = Compactor.plan(trimmed.messages(), keepBudget);

        // ③ 压不动就【一次模型都不调】——
        // 路都走不通还先付一次费，是纯粹的浪费。
        // 注意 Plan 里仍然带着瘦身后的完整历史，瘦身的成果不会白费
        if (!plan.canCompress()) {
            return Compactor.build(plan, null, false, trimmed.trimmedCount(), tokensBefore);
        }

        // ④ 让模型写摘要；拿不到就退回规则
        String summary = askModel(plan.dropped());
        boolean degraded = (summary == null);
        if (degraded) {
            summary = Compactor.ruleSummary(plan.dropped());
        }

        return Compactor.build(plan, summary, degraded, trimmed.trimmedCount(), tokensBefore);
    }

    @Override
    public String name() {
        return "模型摘要";
    }

    // ------------------------------------------------------------------

    /**
     * 向模型要一段摘要。
     *
     * @return 摘要文本；任何原因导致拿不到都返回 null（由调用方降级）
     */
    private String askModel(List<ChatMessage> dropped) {
        String digest = render(dropped);
        if (digest.length() > maxDigestChars) {
            // 要总结的内容本身就超长 —— 不硬发，直接降级。
            // 规则摘要对超大输入的表现反而更好（它是线性压缩，不受窗口限制）
            System.err.println("[warn] 待压缩的历史过长（" + digest.length()
                    + " 字符 > 上限 " + maxDigestChars + "），跳过模型摘要，改用规则摘要");
            return null;
        }

        try {
            ChatResponse response = provider.chat(List.of(
                    ChatMessage.system(SUMMARY_PROMPT),
                    ChatMessage.user(digest)), List.of(), maxSummaryTokens);
            if (response.isIncomplete() || response.isTruncated() || response.wantsToolCall()) return null;
            String text = response.contentOrEmpty().strip();
            if (text.isEmpty()) {
                System.err.println("[warn] 模型返回了空摘要，改用规则摘要");
                return null;
            }
            return SummaryBudget.fit("[会话摘要 · 由模型生成]\n\n" + text, maxSummaryTokens);
        } catch (RuntimeException e) {
            // 网络故障、鉴权失败、限流、超时……都会走到这里。
            // 【这里绝不能往外抛】—— 压缩失败不该让 Agent 循环停摆，
            // 而它偏偏发生在上下文已经快满的时候，用户没有第二次机会。
            //
            // 【为什么是 RuntimeException 而不是 LlmException】
            // 接口契约写的是"compress 不应该抛异常"，而实现此前只兜住了
            // LlmException —— 也就是说契约是靠"不会出别的事"来维持的，
            // 那不叫契约。render / snippet 里的任何意外（空指针、越界）
            // 都会一路击穿 AgentLoop 和 Repl（它们同样只 catch LlmException），
            // 最后以"REPL 崩了"收场 —— 而失败的那件事只是"压缩"。
            //
            // 这和 Day 9 权限层修过的 R2-P1-1 是同一类问题：
            // 【写在接口上的约定，必须在实现里真的兜住，而不是靠运气。】
            System.err.println("[warn] 模型摘要失败（" + brief(e) + "），已降级为规则摘要");
            return null;
        }
    }

    /**
     * 把异常信息压成一行短句。
     *
     * <p>{@code LlmException} 的消息里往往带着<b>完整的响应体</b>
     * （服务端返回的那一大段 JSON），直接打出来会把终端刷满，
     * 而其中真正有用的只有第一行。
     *
     * <p>信息不是越多越好 —— <b>在一堆噪音里，人反而找不到那句关键的。</b>
     *
     * <p>非 {@code LlmException} 的异常会额外带上类名：
     * 那说明是程序缺陷而不是外部故障，排查时需要知道是哪一种。
     */
    private static String brief(RuntimeException e) {
        String message = e.getMessage() == null ? "" : e.getMessage();
        int newline = message.indexOf('\n');
        if (newline > 0) {
            message = message.substring(0, newline);
        }
        String label = (e instanceof LlmException)
                ? message
                : e.getClass().getSimpleName() + ": " + message;
        return label.length() <= 90 ? label : label.substring(0, 90) + "…";
    }

    /**
     * 把被压掉的消息渲染成一段给模型读的文本。
     *
     * <p><b>为什么不直接把 {@code List<ChatMessage>} 传进去当对话？</b>
     * 因为那样模型会以为它正在<b>参与</b>这段对话，很可能接着往下说，
     * 而不是总结它。加一层"这是材料"的包装，任务边界才清楚。
     *
     * <p>工具结果做了截断 —— 理由见 {@link #TOOL_SNIPPET_CHARS}。
     * 注意这里的截断<b>不会</b>影响最终摘要的准确性：
     * 摘要本来就不该包含工具返回的细节（那些应该重新获取）。
     */
    private static String render(List<ChatMessage> messages) {
        StringBuilder sb = new StringBuilder(messages.size() * 64);
        for (ChatMessage message : messages) {
            switch (message.role()) {
                case USER -> sb.append("【用户】\n")
                        .append(nvl(message.content())).append("\n\n");
                case ASSISTANT -> {
                    if (message.hasToolCalls()) {
                        // 工具名和参数必须带上 —— 模型要靠它判断"上次做到哪了"。
                        // 而"调用了什么"恰恰是重新获取细节所需的全部信息
                        sb.append("【助手意图】\n").append(nvl(message.content())).append("\n");
                        sb.append("【助手】调用了工具：")
                                .append(renderCalls(message.toolCalls())).append("\n\n");
                    } else {
                        sb.append("【助手】\n")
                                .append(nvl(message.content())).append("\n\n");
                    }
                }
                case TOOL -> sb.append("【工具结果】\n")
                        .append(snippet(message.content())).append("\n\n");
                case SYSTEM -> {
                    // system 不参与压缩，不该出现在这里
                }
            }
        }
        return sb.toString();
    }

    private static String renderCalls(List<ToolCall> calls) {
        return calls.stream()
                .map(call -> call.name() + "(" + snippet(call.arguments(), 200) + ")")
                .collect(Collectors.joining("、"));
    }

    private static String snippet(String text) {
        return snippet(text, TOOL_SNIPPET_CHARS);
    }

    private static String snippet(String text, int limit) {
        if (text == null || text.isBlank()) {
            return "(空)";
        }
        if (text.length() <= limit) return text;
        String marker = "\n…（中间已省略）…\n";
        int available = Math.max(0, limit - marker.length());
        int head = available / 2;
        return text.substring(0, head) + marker + text.substring(text.length() - (available - head));
    }

    private static String nvl(String text) {
        return text == null ? "(空)" : text;
    }
}
