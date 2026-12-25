package com.clicoding.agent;

import com.clicoding.llm.ChatMessage;

import java.util.List;

/**
 * 规则压缩器 —— 不调模型，用固定规则把每条消息降级成一行。
 *
 * <p><b>它的两个身份：</b>
 * <ol>
 *   <li><b>兜底</b> —— {@link LlmCompressor} 拿不到模型时降到这一档，
 *       保证"压缩"这件事永远能做成</li>
 *   <li><b>可选项</b> —— 用户主动选择它来省钱、或者在没有网络的环境里用</li>
 * </ol>
 *
 * <p>具体的压缩算法在 {@link Compactor} 里（那是个纯函数工具类），
 * 这里只负责<b>编排</b>：先瘦身工具输出，再算切点，最后生成摘要。
 *
 * <p><b>为什么要有这一层编排，而不是让 {@code Compactor} 直接做全部？</b>
 * 因为 {@code Compactor} 是<b>算法</b>（算切点、写摘要），
 * 而这个类是<b>策略</b>（这次压缩要经过哪几步）。
 * 把算法和策略分开，才能让 LLM 版复用同一套算法而只替换其中一步 ——
 * 这也是为什么 {@link Compactor#plan} 会被单独暴露出来。
 */
public final class RuleBasedCompressor implements ContextCompressor {

    @Override
    public CompactResult compress(List<ChatMessage> messages, int keepBudget) {
        // 【先记下操作前的大小】—— 后面展示"省了多少"要以它为分母。
        // 不能等算完 Plan 再取，因为那时列表已经瘦过身了
        int tokensBefore = TokenEstimator.estimateMessages(messages);

        // 第 ① 步：工具输出瘦身。
        //
        // 【顺序不能反】必须先瘦身再算切点。
        // 因为瘦身会大幅改变各条消息的体积 —— 一条 30000 字符的工具结果
        // 瘦身后只剩几十字符，如果按瘦身前的大小去算保留区，
        // 就会白白多压掉一堆本来放得下的对话内容。
        ToolOutputTrimmer.TrimResult trimmed = ToolOutputTrimmer.trim(messages, keepBudget);

        // 第 ② 步：算切点（这部分逻辑与 LLM 版完全共用）
        Compactor.Plan plan = Compactor.plan(trimmed.messages(), keepBudget);

        // 第 ③ 步：生成规则摘要。
        // 压不动时 summary 传 null —— 但 Plan 里仍然带着【瘦身后】的完整历史，
        // 所以这一步的成果不会白费（只瘦身不摘要也是一种有效的结果）
        String summary = plan.canCompress() ? Compactor.ruleSummary(plan.dropped()) : null;
        return Compactor.build(plan, summary, false, trimmed.trimmedCount(), tokensBefore);
    }

    @Override
    public String name() {
        return "规则摘要";
    }
}
