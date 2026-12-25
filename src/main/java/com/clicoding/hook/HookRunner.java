package com.clicoding.hook;

import java.util.ArrayList;
import java.util.List;

/**
 * Hook 的调度台 —— 按事件找到 hook、逐个执行、汇总裁决、裁定失败方向。
 *
 * <p><b>它回答三个问题</b>：
 * <ol>
 *   <li><b>跑哪些</b>：事件匹配 + matcher 匹配的那些，按注册顺序</li>
 *   <li><b>怎么汇总</b>：任何一个说拦就拦，并且<b>短路</b> —— 后面的 hook 不再跑</li>
 *   <li><b>坏了怎么办</b>：按事件语义裁定（{@code PreToolUse} 拦、其余放），
 *       这是 Day 13 预告里"hook 的失败方向"那个问题的答案</li>
 * </ol>
 *
 * <h3>为什么要短路，而不是"跑完全部再汇总"？</h3>
 *
 * <p>PreToolUse 的 hook 往往<b>自己就有副作用</b>（起进程、写日志、发请求）。
 * 第一个把关人已经说"不行"了，还让后面几个继续跑，只是白白多付成本、
 * 多产生几次副作用。而"第一个说不行就不行"也正是门卫语义的直觉。
 *
 * <h3>为什么要串行化？（{@link #lock}）</h3>
 *
 * <p>Day 13 之后，同一批工具调用可能在多个虚拟线程上并发执行
 * （{@code ToolRunner} 的并发批），它们会<b>同时</b>触发 PostToolUse。
 * 而用户配置的 hook 是任意脚本 —— 两个"跑测试"的 hook 同时启动，
 * 轻则互相踩构建目录，重则一个把另一个的产物删了。
 *
 * <p><b>hook 的作者从没承诺过线程安全，我们就不该替他并发。</b>
 * 串行化放在资源（hook 执行）这一侧，而不是指望每个调用点记得加锁 ——
 * 和 Day 13 的 askLock / outputLock 是同一条原则。
 */
public final class HookRunner {

    /** 一个 hook 都没有的空跑器 —— 不用 null 判断，是"可选依赖"的标准做法 */
    public static final HookRunner NONE = new HookRunner(List.of());

    private final List<Hook> hooks;
    private final Object lock = new Object();

    public HookRunner(List<Hook> hooks) {
        this.hooks = List.copyOf(hooks);
    }

    /** 已注册的 hook（用于 /hooks 之类的展示） */
    public List<Hook> hooks() {
        return hooks;
    }

    /**
     * 在给定事件上跑一遍 hook。
     *
     * @return 最终裁决。{@code fault=false} 时 allowed/reason 就是结论；
     *         本方法保证<b>返回值里的 fault 永远是 false</b> ——
     *         故障在这里就被裁定成允许或拦截了，调用方不需要理解三态
     */
    public HookDecision run(HookContext context) {
        List<Hook> matched = new ArrayList<>();
        for (Hook hook : hooks) {
            try {
                if (hook.event() == context.event() && hook.matches(context)) matched.add(hook);
            } catch (RuntimeException e) {
                return settleFault(context.event(), "Hook 匹配检查异常：" + e.getClass().getSimpleName());
            }
        }
        if (matched.isEmpty()) {
            return HookDecision.allow();
        }

        synchronized (lock) {
            List<String> notes = new ArrayList<>();
            for (Hook hook : matched) {
                HookDecision decision;
                try {
                    decision = hook.run(context);
                } catch (Exception e) {
                    // 实现类违约（说好不抛却抛了）也按故障处理 ——
                    // 调度层不信任任何一个具体实现
                    decision = HookDecision.fault(
                            hook.getClass().getSimpleName() + " 抛出异常："
                                    + e.getClass().getSimpleName() + ": " + e.getMessage());
                }
                if (decision == null) {
                    decision = HookDecision.fault(hook.getClass().getSimpleName() + " 返回了 null");
                }

                if (decision.fault()) {
                    HookDecision settled = settleFault(context.event(), decision.reason());
                    if (!settled.allowed()) {
                        return settled;
                    }
                    // 故障但按事件语义放行 —— 把故障描述降级成附注，继续跑后面的 hook
                    addNote(notes, "[hook 故障] " + decision.reason());
                    continue;
                }
                if (!decision.allowed()) {
                    return decision;
                }
                addNote(notes, decision.note());
            }
            return notes.isEmpty() ? HookDecision.allow()
                    : HookDecision.allowWithNote(String.join("\n", notes));
        }
    }

    /**
     * hook 自身故障时的失败方向 —— <b>整个 hook 系统最重要的一处判断</b>。
     *
     * <p>没有统一答案，按事件语义分：
     * <ul>
     *   <li>{@code PreToolUse}：hook 是<b>把关人</b>。用户配了它，就是要求
     *       "这件事必须先过检查"。把关人病了 ≠ 把关人撤了 ——
     *       <b>fail-closed</b>（拦）。误拦的代价是用户看一眼错误提示、
     *       去修自己的 hook；漏放的代价是未经检查的写操作已经落盘</li>
     *   <li>{@code PostToolUse} / {@code UserPromptSubmit}：hook 是<b>通知 / 增强</b>。
     *       工具已经执行完了，拦也拦不回；输入还没发出去，但拦下它只会挡住
     *       用户的正常工作 —— <b>fail-open</b>（放），把故障说清楚即可</li>
     * </ul>
     *
     * <p>一句话记法：<b>拦截型 hook 故障时依然拦截，通知型 hook 故障时保持沉默之外的
     * 一切照旧。</b>判断依据是"这个 hook 在场是为了挡住什么，还是为了多做点什么"。
     */
    private static HookDecision settleFault(HookEvent event, String description) {
        String message = "hook 执行故障：" + description;
        if (event.failClosedOnFault()) {
            return HookDecision.block(message
                    + "\n（PreToolUse 的 hook 是执行前的检查关卡，关卡自身出错时拒绝放行。"
                    + "请修复 hook 后重试。）");
        }
        return HookDecision.allowWithNote("⚠ " + message + "（此事件的 hook 属于通知/增强类，已放行）");
    }

    private static void addNote(List<String> notes, String note) {
        if (note != null && !note.isBlank()) {
            notes.add(note.trim());
        }
    }
}
