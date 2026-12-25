package com.clicoding.hook;

/**
 * 一个 hook 对当前事件的裁决。
 *
 * <p><b>注意它有三种产出，而不是"允许/拒绝"两种：</b>
 * 允许、拦截、<b>故障</b>。第三种是故意留出来的 ——
 * "hook 自己坏了"和"hook 说不行"是完全不同的两件事，
 * 如果合并成一种，{@link HookRunner} 就没法按事件语义裁定失败方向
 * （{@code PreToolUse} 故障要拦、{@code PostToolUse} 故障要放）。
 *
 * <p>这也是 Day 3 那条原则的又一次落地：
 * <b>类型能表达的区分越多，下游猜错的机会就越少。</b>
 * 用一个 {@code block("hook 崩了")} 表达故障，等于逼着调度层去解析原因字符串。
 *
 * @param allowed 是否放行
 * @param reason  拦截原因（{@code allowed=false} 且非故障时有值）——
 *                会回传给模型 / 显示给用户
 * @param note    给用户看的附注（比如 hook 的 stdout），不进模型上下文
 * @param fault   hook 自身是否出了故障（超时、崩溃、退出码异常）——
 *                此时 {@code reason} 里是故障描述，{@code allowed} 的值
 *                <b>还没定</b>，由 {@link HookRunner} 按事件语义最终裁定
 */
public record HookDecision(boolean allowed, String reason, String note, boolean fault) {

    /** 放行 */
    public static HookDecision allow() {
        return new HookDecision(true, null, null, false);
    }

    /** 放行，但给用户带一句话（比如 hook 的 stdout 输出） */
    public static HookDecision allowWithNote(String note) {
        return new HookDecision(true, null, note, false);
    }

    /** 拦截。reason 会回传 —— 模型看到它才能换思路，而不是原地重试 */
    public static HookDecision block(String reason) {
        return new HookDecision(false, reason == null || reason.isBlank() ? "被 hook 拦截" : reason,
                null, false);
    }

    /**
     * hook 自身故障。allowed 的占位值是 {@code true}，但注意它<b>不代表最终结论</b> ——
     * {@code fault=true} 时 HookRunner 会重新裁定。
     *
     * <p>占位取 true 而不是 false：万一有调用方忘了看 {@code fault} 标志，
     * 默认后果是"少拦了一个"而不是"把用户的正常工作挡住了"——
     * 通知类事件占绝大多数，这个默认方向的爆炸半径更小。
     */
    public static HookDecision fault(String description) {
        return new HookDecision(true,
                description == null || description.isBlank() ? "hook 执行故障" : description,
                null, true);
    }
}
