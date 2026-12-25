package com.clicoding.agent;

import com.clicoding.llm.ChatMessage;

import java.util.List;

/**
 * 一次压缩的结果。
 *
 * <p>它同时服务于三个用途，这也是为什么它把中间数据也留下来：
 * <ul>
 *   <li><b>给界面看</b> —— {@code tokensBefore / tokensAfter} 直接回答
 *       "省了多少"，这是用户唯一关心的数字</li>
 *   <li><b>给 Conversation 用</b> —— {@code summary} 和 {@code kept}
 *       是重建历史所需的全部材料</li>
 *   <li><b>给持久化用</b> —— {@code summary} 要写进 transcript
 *       （Day 10 预留的"未知类型跳过"机制正是为它准备的）</li>
 * </ul>
 *
 * <p><b>为什么用 {@code summary == null} 表示"没有压缩"，
 * 而不是加一个 boolean？</b>
 * 因为"压缩后得到的摘要"和"有没有压缩过"是同一件事的两面 ——
 * 有摘要就必然压过，没压过就必然没有摘要。
 * 用两个字段表达一件事实，就给了它们<b>不一致</b>的可能
 * （isChanged=true 而 summary=null），而那是不该存在的状态。
 * <b>让非法状态无法表示</b>，比事后校验它更省心。
 *
 * @param summary      生成的摘要；为 null 表示这次没有压缩
 * @param kept         保留区（原样保留的最近一段消息，不含 system）
 * @param droppedCount 被压掉的消息条数
 * @param tokensBefore 压缩前的估算占用
 * @param tokensAfter  压缩后的估算占用
 */
public record CompactResult(
        String summary,
        List<ChatMessage> kept,
        int droppedCount,
        int tokensBefore,
        int tokensAfter,

        /**
         * 这次摘要是"降级"来的 —— 本想用模型生成，但它没成功，退回了规则摘要。
         *
         * <p><b>为什么要把这件事记下来？</b> 因为两种摘要的质量差距很大，
         * 而用户在意的正是质量。降级了却不说，他会以为"压缩后模型怎么变笨了"
         * 是我们没做好，而不是"这次没连上模型"这个具体原因。
         *
         * <p>它也是排查问题的线索：如果日志里频繁出现降级，
         * 说明那段时期的网络或额度有问题 —— <b>一个能解释"为什么这次效果不好"的字段，
         * 比事后翻日志猜要省事得多。</b>
         */
        boolean degraded,

        /**
         * 顺带瘦身掉的工具结果条数（把大块内容换成"可重新获取"的引用）。
         *
         * <p>单独记这个数是因为<b>压缩的收益往往主要来自这里</b>：
         * 一次 {@code read_file} 就是上万 token，而它周边那些对话内容加起来可能才几百。
         * 不分开记的话，用户看到"省了 15K"会以为是摘要的功劳，
         * 而实际上摘要只贡献了一小部分 —— <b>归因错了，下次想优化就不知道该往哪使劲。</b>
         */
        int trimmedCount
) {

    public CompactResult {
        kept = (kept == null) ? List.of() : List.copyOf(kept);
    }

    /** 没有发生压缩（历史还放得下，或找不到安全的切点） */
    static CompactResult none(int tokens) {
        return new CompactResult(null, List.of(), 0, tokens, tokens, false, 0);
    }

    /**
     * 这次操作有没有真的改变历史。
     *
     * <p><b>两种情况都算"改了"</b>：
     * <ul>
     *   <li>生成了摘要（丢掉了若干条消息）</li>
     *   <li>只瘦身了工具输出，没生成摘要</li>
     * </ul>
     *
     * <p>第二个条件是补上的 —— 最初只判断 {@code summary != null}，
     * 于是"瘦身完发现不需要摘要了"这种情况下，瘦身的成果会被调用方整个丢弃，
     * 用户还会看到一句"当前历史不需要压缩"。
     * <b>做了事却说自己没做，比不做事更让人困惑。</b>
     */
    public boolean changed() {
        return (summary != null && droppedCount > 0) || trimmedCount > 0;
    }

    /** 省下来的 token 估算值 */
    public int savedTokens() {
        return Math.max(0, tokensBefore - tokensAfter);
    }

    /**
     * 压缩后的占比（1.0 表示没变）。
     *
     * <p>用来看"这一刀切得值不值"：如果压完还有原来的 80%，
     * 说明被压掉的部分本来就不大，这次压缩几乎白做。
     */
    public double remainingRatio() {
        return tokensBefore <= 0 ? 1.0 : (double) tokensAfter / tokensBefore;
    }
}
