package com.clicoding.session;

import com.clicoding.agent.CompactResult;
import com.clicoding.agent.SubAgentRecorder;
import com.clicoding.llm.ChatMessage;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * 把子 Agent 的过程写成旁路文件（Day 13）—— {@link SubAgentRecorder} 的实现。
 *
 * <p>放在 {@code session} 包，因为它要碰文件系统；而接口定义在 {@code agent} 包
 * （依赖倒置的常规手法，理由见接口的类注释）。
 *
 * <p><b>实现本身很薄</b>：真正干活的是 {@link Transcript} ——
 * 它早就实现了 {@link com.clicoding.agent.MessageSink}，能把自己序列化成 JSONL。
 * 这里只做两件事：<b>决定文件放哪</b>，以及<b>把 Transcript 适配成
 * {@code Recorder}</b>（补一个 location、把 close 对上号）。
 *
 * <p>这是 Day 10 那个决定的红利：当时把消息出口定义成接口，
 * 而不是"直接调 Transcript.append"。于是今天要加一种全新的记录去处，
 * {@code Conversation} 一行都不用改 —— 它只管往出口发消息，
 * 出口把消息送去哪里是出口自己的事。
 */
public final class SessionSubAgentRecorder implements SubAgentRecorder {

    private final SessionStore store;
    private final String model;

    /**
     * 子任务的编号。
     *
     * <p>用原子类型而不是普通 int：虽然当前只读工具会并发（{@code ToolRunner}），
     * 而 {@code open} 是在主线程调用的 —— 但"当前"是会变的，
     * 而编号撞车意味着<b>两份记录互相覆盖</b>（{@code Transcript.open} 用
     * {@code CREATE_NEW}，第二次会直接失败）。
     * 一个不会出错的计数器比一个"暂时不会出错的"更省心。
     */
    private final AtomicInteger counter = new AtomicInteger();

    /**
     * 当前会话的取得方式 —— <b>晚绑定</b>。
     *
     * <p>因为存在时序问题：{@code TaskTool} 在 {@code Main} 里就要装配好，
     * 而"当前是哪个会话"要到 {@code Repl} 启动、甚至用户选完
     * {@code --resume} 之后才知道。
     *
     * <p>手法和 {@code DefaultPermissionManager.setPrompter} 一样。
     * <b>失败方向也是安全的</b>：没接上就返回 null，退化成"不记录"，
     * 而不会写到一个错误的位置上去。
     */
    private volatile Supplier<Transcript> current = () -> null;

    public SessionSubAgentRecorder(SessionStore store, String model) {
        this.store = store;
        this.model = model;
    }

    /** 稍后接入"当前会话"的来源。由 {@code Main} 在 Repl 建好之后调用 */
    public void attach(Supplier<Transcript> current) {
        this.current = (current == null) ? () -> null : current;
    }

    @Override
    public Recorder open(String label) {
        Transcript parent = current.get();
        // 没有会话（--no-session）、父会话已经收尾、或者元数据读不出来 —— 都不记录。
        // 三种情况都不该让子 Agent 跑不成，所以统一退化成 null
        if (parent == null || parent.isClosed() || parent.meta() == null) {
            return null;
        }

        try {
            return new LiveRecorder(store.createSubAgent(
                    parent.meta().id(), counter.incrementAndGet(), label, model));
        } catch (IOException e) {
            // 磁盘满、权限不足、文件名非法 —— 记录是附加能力，出问题就降级。
            // 不往终端打任何东西：调用方（子 Agent）正在跑，
            // 而这句话对用户没有可操作性
            return null;
        }
    }

    /**
     * 一份正在写入的记录。
     *
     * <p>四个 {@code onXxx} 全部原样转发给 {@link Transcript} ——
     * 子 Agent 也会有 {@code clear} / {@code rollback} / {@code compact} 吗？
     * 前两个不会（它只跑一个任务），第三个<b>会</b>：
     * 子 Agent 一样可能跑长、一样会在接近窗口上限时压缩。
     * 转发而不是挑着实现，就是为了不必去论证"哪些事件不会发生" ——
     * 那种论证在功能变化之后会悄悄失效，而失效的表现是记录文件里
     * 缺了一段却没有任何提示。
     */
    private record LiveRecorder(Transcript transcript) implements Recorder {

        @Override
        public void onAppend(ChatMessage message) {
            transcript.onAppend(message);
        }

        @Override
        public void onClear() {
            transcript.onClear();
        }

        @Override
        public void onRollbackLast() {
            transcript.onRollbackLast();
        }

        @Override
        public void onCompact(CompactResult result) {
            transcript.onCompact(result);
        }

        @Override
        public String location() {
            return transcript.file().toString();
        }

        @Override
        public void close(String reason) {
            // Transcript.close 本身幂等（见它的实现），
            // 所以正常路径和异常路径各调一次也不会写出两条结束记录
            transcript.close(reason);
        }
    }
}
