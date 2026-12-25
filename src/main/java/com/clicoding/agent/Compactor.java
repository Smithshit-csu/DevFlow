package com.clicoding.agent;

import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.Role;
import com.clicoding.llm.ToolCall;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 历史切分和规则摘要。两种压缩器共用安全切点计算，保持工具调用与结果完整配对。
 * 切点可位于 user 或 assistant；落在 tool 结果时向前退回其调用请求。
 * 工具专项压缩先行，摘要随后由规则或模型生成，实际应用后的统计由 Conversation 计算。
 */
public final class Compactor {

    // 摘要里每类内容保留多少字。
    // 数值不大是刻意的：摘要的职责是"让人想起有过这件事"，不是"复述内容"
    private static final int USER_PREVIEW = 100;
    private static final int ASSISTANT_PREVIEW = 100;
    private static final int TOOL_PREVIEW = 80;
    private static final int ARG_PREVIEW = 50;

    private Compactor() {
        // 工具类，禁止实例化
    }

    /**
     * 用<b>规则</b>压缩一段历史。
     *
     * <p>这是最基础、也最可靠的一条路：纯字符串处理，<b>不可能失败</b>。
     * 它的定位是"兜底"—— 当 LLM 摘要走不通时（网络抖了、限流了、
     * 甚至 API 余额不足），压缩这件事仍然必须能做成。
     *
     * @param messages   完整消息列表（含开头的 system）
     * @param keepBudget 保留区允许占用的 token 预算
     * @return 压缩结果；无法压缩时 {@link CompactResult#changed()} 为 false
     */
    public static CompactResult compact(List<ChatMessage> messages, int keepBudget) {
        Plan plan = plan(messages, keepBudget);
        if (!plan.canCompress()) {
            return CompactResult.none(TokenEstimator.estimateMessages(messages));
        }
        // trimmedCount 传 0：这个方法只管"切 + 摘要"，
        // 工具输出瘦身是独立的一步，由 ContextCompressor 组合进来
        return build(plan, ruleSummary(plan.dropped()), false, 0,
                TokenEstimator.estimateMessages(messages));
    }

    /**
     * 只算"切在哪、丢哪些、留哪些"，不生成摘要。
     *
     * <p><b>为什么要把这一步单独抽出来？</b>
     *
     * <p>因为切点的计算和摘要的生成是<b>两件独立的事</b>，
     * 而它们各自的变化原因完全不同：
     * <ul>
     *   <li><b>切点</b>由协议约束决定（不能切断 tool 配对、system 不能动）——
     *       这部分无论用哪种摘要方式都一样</li>
     *   <li><b>摘要</b>由质量要求决定 —— 规则版和 LLM 版天差地别</li>
     * </ul>
     *
     * <p>混在一起写的话，"换个摘要方式"就得连切点逻辑一起改 ——
     * 而切点那部分是整个压缩里<b>最容易写错、错了最难查</b>的地方
     * （切错了服务端会拒绝请求，且症状和压缩动作在时间上离得很远）。
     * 让它只有一份实现、所有摘要方式共用，是最省心的做法。
     *
     * <p>（这也解释了为什么 {@code LlmCompressor} 明明要另写一套摘要逻辑，
     * 却仍然复用这里的 {@code plan} —— <b>把易错的、不变的部分固定下来，
     * 让变化只发生在安全的地方。</b>）
     *
     * <p><b>关于"安全的切点"这个说法的演变</b>：最初实现的是"切在 user 消息上"，
     * 理由是"请求和结果之间绝不会夹着 user，所以以它为界一定安全"。
     * 那个推理没错，但它是<b>充分条件被当成了必要条件</b> ——
     * 真正的约束只是"别把 tool 结果和它的请求分开"，
     * 而 user 只是满足它的一种（比较保守的）位置。
     *
     * <p>用错了必要条件的代价很隐蔽：多轮对话里一切正常，
     * 单次长任务里压缩彻底失效。<b>规则写得比真实约束更严，
     * 不会报错，只会让某些场景悄悄不工作。</b>
     */
    public static Plan plan(List<ChatMessage> messages, int keepBudget) {
        // ---- 1. 保存开头的 system，它永远不参与压缩 ----
        //
        // system 是"程序设定"，不是"对话内容"（这个区分在 Day 3 的 clear()、
        // Day 10 的 transcript 里都立过）。把它压掉等于把 Agent 的身份设定删了。
        int bodyStart = 0;
        while (bodyStart < messages.size()
                && messages.get(bodyStart).role() == Role.SYSTEM) {
            bodyStart++;
        }
        List<ChatMessage> head = List.copyOf(messages.subList(0, bodyStart));
        List<ChatMessage> body = messages.subList(bodyStart, messages.size());

        if (body.isEmpty()) {
            return Plan.empty(head);
        }

        // ---- 2. 从后往前累计，算出"保留区"的起点 ----
        //
        // 为什么从后往前？因为要保留的是【最近】的一段，
        // 而"最近"只能从末尾往回数。正向数的话得先知道总量，
        // 而总量又依赖于切在哪 —— 从后往前就绕开了这个循环依赖。
        int used = 0;
        int cut = body.size();
        for (int i = body.size() - 1; i >= 0; i--) {
            int cost = TokenEstimator.estimateMessage(body.get(i));
            if (used + cost > keepBudget) {
                break;
            }
            used += cost;
            cut = i;
        }

        // ---- 2.5 【边界】一条都放不下时，至少留下最后一条 ----
        //
        // 什么时候会走到这里？最后一条消息本身就超过了保留预算 ——
        // 典型场景是一次 read_file 把一个大文件整个读进了上下文。
        //
        // 不处理的话 cut 会停在 body.size() 这个【非法下标】上，
        // 下一步 body.get(cut) 直接抛 IndexOutOfBoundsException。
        // （这个缺陷是测试 stopsBeforeContextExhausted 抓出来的。）
        //
        // 为什么是"至少留一条"而不是"返回 none"？
        // 因为压缩仍然有意义：前面那些旧消息会被降级成摘要，
        // 总量还是降下来了，只是保留区比预算大一点而已。
        // 返回 none 意味着放弃，而放弃的代价是整段对话作废。
        if (cut >= body.size()) {
            cut = body.size() - 1;
        }

        // ---- 3. 向前退到"不切断配对"的位置 ----
        //
        // 第 2 步算出的 cut 是"按 token 算刚好放得下"的位置，
        // 它可能落在一次工具调用中间。而真正的约束只有一个：
        // 【不能把一对 tool_calls / tool 结果切开。】
        //
        // 那"切开"具体发生在哪里？只在一种情况下：
        // **切点落在某条 tool 结果上，而它的请求（前面的 assistant）留在了被压掉的那一侧。**
        // 因为结果一定紧跟请求，所以只要切点不是 tool 消息，两侧的配对就各自完整。
        //
        // 【曾经这里写的是"退到最近的 user 消息"】—— 那是把一条"一定安全"的边界
        // 当成了"唯一安全"的边界。它在多轮对话里没问题，但代价在别处显形：
        //
        //   一次提问里跑十几轮工具调用的长任务（"修好失败的测试""重构 X"），
        //   整段历史里【只有一条 user】。无论怎么退都退到 0 →
        //   压缩判定"压不动" → 撞上窗口照样停止，前面所有工作上下文全废。
        //   而这恰恰是 coding agent 最常见的任务形态。
        //
        // （这是第四轮审查的 P1。它躲过了自带测试，因为测试的 fixture 每轮都塞一条
        //   user 消息 —— 形状恰好保证了"总能退到 user"，结构上测不到这个缺口。）
        while (cut > 0 && body.get(cut).role() == Role.TOOL) {
            cut--;
        }

        // cut 退到 0 说明整段历史都放得下（或者压根没有安全的切点），
        // 那就不该【摘要】—— 摘要要有意义，就必须真的丢掉东西。
        //
        // 但注意这里返回的 Plan 仍然带着完整的 body —— 因为调用方可能
        // 已经做过工具输出瘦身了，**瘦身的结果必须能被传出去**。
        //
        // （这个坑是端到端跑出来的：历史 26K、保留预算 19.2K，
        //   瘦身一步就把占用降到了预算以下，于是"不需要摘要"——
        //   而当时的实现直接返回了 none，把瘦身的成果整个丢掉，
        //   用户看到的是"当前历史不需要压缩"，而那明明做了一大轮瘦身。）
        if (cut <= 0) {
            return new Plan(head, List.of(), List.copyOf(body));
        }

        return new Plan(head,
                List.copyOf(body.subList(0, cut)),
                List.copyOf(body.subList(cut, body.size())));
    }

    /**
     * 把"计划 + 摘要"组装成最终结果，并算出压缩前后的估算占用。
     *
     * <p>摘要会被并入 system（见 {@code Conversation.composeSystem}），
     * 所以这里算 {@code tokensAfter} 时要把它的开销算进去 ——
     * 否则展示给用户的"省了多少"会偏乐观。
     */
    static CompactResult build(Plan plan, String summary, boolean degraded,
                               int trimmedCount, int tokensBefore) {
        // summary 允许为 null —— 表示"只做了工具瘦身，没有生成摘要"。
        // 这时 TokenEstimator.estimate(null) 返回 0，算出来的
        // tokensAfter 恰好反映瘦身的收益
        //
        // 【记账口径】把 head 和 kept 合成一个列表、只调一次 estimateMessages。
        // 分两次调会把 REPLY_PRIMING_OVERHEAD（回复起始开销）计两遍，
        // 于是"没压成"的时候会出现 1093 → 1096 这种毛刺 ——
        // savedTokens 有 max(0,…) 兜着，展示上无害，但口径不干净，
        // 而且将来任何"精确比较前后占用"的逻辑都会被它坑到。
        List<ChatMessage> after = new ArrayList<>(plan.head());
        after.addAll(plan.kept());
        int tokensAfter = TokenEstimator.estimateMessages(after)
                + TokenEstimator.estimate(summary);

        return new CompactResult(summary, plan.kept(), plan.dropped().size(),
                tokensBefore, tokensAfter, degraded, trimmedCount);
    }

    // 【关于 tokensBefore 为什么是参数而不是从 Plan 里取】
    //
    // Plan 是在【瘦身之后】的列表上算出来的，所以它的体积反映的是"瘦身后"。
    // 而用户想看的"省了多少"，分母必须是【操作之前】的大小 ——
    // 否则会出现"7K → 7K，省下 0"这种荒谬的展示：明明从 26K 降到了 7K。
    //
    // （这个 bug 是端到端跑出来的。单测里没有覆盖到，因为测试的输入
    //   通常不带大工具输出，瘦身前后差别不大 ——
    //   【又一次说明：统计口径错误往往只有在数据量大的时候才显形。】）

    /**
     * 压缩计划：切在哪、丢哪些、留哪些。
     *
     * @param head    开头的 system 消息（原样保留）
     * @param dropped 将被降级成摘要的部分
     * @param kept    原样保留的最近一段
     */
    public record Plan(List<ChatMessage> head, List<ChatMessage> dropped, List<ChatMessage> kept) {

        public Plan {
            head = List.copyOf(head);
            dropped = List.copyOf(dropped);
            kept = List.copyOf(kept);
        }

        static Plan empty(List<ChatMessage> head) {
            return new Plan(head, List.of(), List.of());
        }

        /** 有没有东西可压 —— 没有的话连摘要都不用生成 */
        public boolean canCompress() {
            return !dropped.isEmpty();
        }
    }

    // ------------------------------------------------------------------

    /**
     * 把被压掉的消息转成一段"发生了什么"的清单 —— <b>规则摘要</b>。
     *
     * <p><b>它的定位是兜底，不是主力。</b> 主力是 {@code LlmCompressor}
     * 那种调模型生成的语义摘要；这个方法负责在模型够不着的时候
     * （网络故障、限流、余额不足、响应为空）保证压缩这件事仍然能做成。
     *
     * <p>它的优势不是质量，而是<b>确定性</b>：纯字符串处理，
     * 给定输入必然得到输出，永远不会失败。在错误路径上，
     * "一定能成功"比"质量更高"重要得多。
     *
     * <p>摘要的措辞刻意把"这是有损的"写在最前面 ——
     * <b>模型必须知道它看到的不是全部</b>。
     * 如果它以为这就是完整历史，就可能基于"没看到"而做出错误判断
     * （比如"用户从没提过要求 X"，而实际上那是在被压缩的部分里说过的）。
     *
     * <p>这和 Day 5 的"响应流被截断要明确告知"、Day 10 的
     * "悬空工具调用要补一句说明"是同一条原则：
     * <b>信息不完整时，最危险的不是缺失本身，是缺失被当成了完整。</b>
     */
    public static String ruleSummary(List<ChatMessage> dropped) {
        StringBuilder sb = new StringBuilder();
        sb.append("[会话摘要 · 以下内容是程序生成的，不是原文]\n\n")
                .append("本次会话较早的部分（共 ").append(dropped.size())
                .append(" 条消息）已被压缩，只保留要点：\n\n");

        for (ChatMessage message : dropped) {
            String line = describe(message);
            if (line != null) {
                sb.append("- ").append(line).append('\n');
            }
        }
        return sb.toString();
    }

    /** 把一条消息降级成一行。返回 null 表示这条不值得记（比如空的 assistant） */
    private static String describe(ChatMessage message) {
        return switch (message.role()) {
            case USER -> "用户：" + preview(message.content(), USER_PREVIEW);
            case ASSISTANT -> describeAssistant(message);
            case TOOL -> describeToolResult(message.content());
            // system 不会出现在被压缩的区间里（第 1 步就把它摘出去了）
            case SYSTEM -> null;
        };
    }

    /**
     * 助手消息：可能只有话、可能只调工具、<b>也可能边说边调</b>。
     *
     * <p>第三种最容易被漏掉 —— 模型先说"我先看看配置文件"再发起调用，
     * 那句话是<b>意图</b>，而工具名只是<b>动作</b>。
     * 摘要里只剩下动作（"我调用了 read_file"）而丢掉意图的话，
     * 模型读完不知道为什么读、下一个该干什么。
     *
     * <p>所以这里排成 {@code 我：<意图> → 调用了 <动作>}，
     * 把"打算做什么"和"实际做了什么"都保住。
     */
    private static String describeAssistant(ChatMessage message) {
        String said = preview(message.content(), ASSISTANT_PREVIEW);
        if (!message.hasToolCalls()) {
            return "我：" + said;
        }
        String action = "调用了 " + describeCalls(message.toolCalls());
        return said.isEmpty() ? "我" + action : "我：" + said + " → " + action;
    }

    /**
     * 描述一次工具调用：<b>名字 + 参数</b>。
     *
     * <p>参数必须带上 —— 只记"调用了 read_file"几乎没有价值，
     * "读的是 pom.xml"才是模型之后可能需要的。
     * 这和 Day 4 决定把完整工具结果回传（而不是摘要）是同一个判断：
     * <b>让模型能看出"具体是什么"，而不只是"发生过什么"。</b>
     */
    private static String describeCalls(List<ToolCall> calls) {
        return calls.stream()
                .map(call -> call.name() + "(" + preview(call.arguments(), ARG_PREVIEW) + ")")
                .collect(Collectors.joining("、"));
    }

    /**
     * 描述一条工具结果：<b>先报规模，再给开头</b>。
     *
     * <p>规模（多少行）往往是模型最需要的信息 ——
     * "读到了 87 行"和"读到了 3 行"对它的判断影响很大，
     * 而具体内容它多数时候已经不需要了（要的话可以重新读一次）。
     */
    private static String describeToolResult(String content) {
        if (content == null || content.isBlank()) {
            return "工具结果：（空）";
        }
        long lines = content.lines().count();
        String size = lines > 1 ? lines + " 行" : content.length() + " 字符";
        return "工具结果（" + size + "）：" + preview(content, TOOL_PREVIEW);
    }

    /** 压成单行并截断 —— 摘要里每条只能占一行，换行会把结构撑坏 */
    private static String preview(String text, int limit) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String flat = text.replaceAll("\\s+", " ").strip();
        return flat.length() <= limit ? flat : flat.substring(0, limit) + "…";
    }
}
