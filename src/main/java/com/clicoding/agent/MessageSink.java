package com.clicoding.agent;

import com.clicoding.llm.ChatMessage;

/**
 * 消息出口（Message Sink）—— 会话历史每发生一次变化时被通知。
 *
 * <p><b>为什么需要它，而不是直接在 Repl / AgentLoop 里调落盘？</b>
 *
 * <p>Day 10 要给会话做持久化：每条消息产生时都要写进 transcript 文件。
 * 最直接的做法是在产生消息的每个地方补一行 {@code transcript.append(...)} ——
 * 但那些位置散落在 {@code Repl.chat()}、{@code AgentLoop.executeToolCalls()}
 * 等好几个类里，而<b>漏掉任何一处都不会报错</b>：
 * 程序照常运行，只是持久化文件里少了几条消息。
 * 等到某天用 {@code --resume} 恢复时，才发现历史缺了一块 ——
 * 而那时已经无从追查是哪一步漏的。
 *
 * <p>把"通知"抽成一个出口，由 {@link Conversation} 在每次改变历史时统一触发，
 * 就成了<b>结构上不可能漏</b>的设计：所有消息都必须经过 Conversation，
 * 而 Conversation 保证每次都会通知出口。
 * <b>与其要求每个调用方都记得，不如让类自己保证</b> ——
 * 这正是 Day 3 把历史从 Repl 收进 Conversation 时立下的规矩。
 *
 * <p><b>依赖倒置</b>：接口定义在 {@code agent} 包（核心），
 * 实现（写 JSONL 文件的 {@code Transcript}）在 {@code session} 包（外围）。
 * 核心不知道外围的存在，所以核心可以脱离文件系统做单元测试 ——
 * 测试里传 {@link #NONE} 就行。这和 {@code AgentListener}、{@code PermissionPrompter}
 * 是同一个手法。
 *
 * <p><b>和 {@code AgentListener} 的分工</b>：
 * <ul>
 *   <li>{@code AgentListener} 报告的是<b>过程</b>（第几轮、正在调什么工具、文本增量）——
 *       面向展示，可以丢、可以合并、可以只在流式模式下触发</li>
 *   <li>{@code MessageSink} 报告的是<b>状态</b>（历史里多/少了一条消息）——
 *       面向记录，必须完整、必须与内存中的历史严格一致</li>
 * </ul>
 * 两者的消费者和时效性完全不同，混在一起会导致"为了日志好看而改展示逻辑"这种荒唐事。
 *
 * <p><b>三个方法全部 default，是有意的</b>：出口不必关心所有事件。
 * 一个只做统计的出口只覆盖 {@code onAppend} 就够了，
 * 不必被迫实现两个空方法。
 */
public interface MessageSink {

    /**
     * 空出口：不需要持久化时使用（单元测试、子 Agent、{@code --no-session}）。
     *
     * <p>用常量而不是每次 {@code new} 一个匿名类，省去无谓的分配 ——
     * 它会在每次消息追加时被引用。
     */
    MessageSink NONE = new MessageSink() {
    };

    /**
     * 历史末尾追加了一条消息。
     *
     * <p><b>实现必须吞掉自己的异常。</b> 落盘失败不该让对话中断 ——
     * 用户正在和模型交互，磁盘满了是"少了一份记录"，不是"任务失败"。
     * 但这不等于静默：实现应当把问题记下来（{@code Transcript} 就是这么做的），
     * 由界面在合适时机提示一次。
     */
    default void onAppend(ChatMessage message) {
    }

    /**
     * 历史被清空（保留 system prompt）。
     *
     * <p><b>为什么"清空"也是一种要被记录的事件？</b>
     *
     * <p>因为 transcript 是<b>只追加</b>的日志，一旦写下就不再修改 ——
     * 这是它能抗崩溃的前提（见 {@code Transcript} 的类注释）。
     * 那"清空历史"这个指令怎么表达？<b>把"清空"本身写成一条新记录</b>，
     * 恢复时按顺序重放，遇到 clear 就把之前收集的消息丢掉。
     *
     * <p>这叫<b>事件溯源（Event Sourcing）</b>：
     * 不存"当前状态"，存"导致状态变化的事件序列"，状态由重放得出。
     * 好处是任何一次状态变化都有据可查 —— 出问题时能回答
     * "这条消息是什么时候消失的"，而不是面对一个被就地修改过的文件发呆。
     */
    default void onClear() {
    }

    /**
     * 撤回最后一条消息（请求失败时的回滚）。
     *
     * <p>和 {@link #onClear()} 同理：日志里那条 user 消息<b>已经写出去了</b>，
     * 不能擦掉，只能追加一条"撤回"事件。恢复时重放到这里，
     * 就把前一条消息弹出。
     */
    default void onRollbackLast() {
    }

    /**
     * 历史被压缩（Day 11）。
     *
     * <p><b>压缩也是一种历史变化</b>，而且是最不容易察觉的一种：
     * 它不像 {@code clear} 那样把消息全删掉，而是把一批消息<b>替换</b>成一段摘要。
     * 如果不记录，恢复时就会看到一个"从中间开始"的对话 ——
     * 中间那段不是丢了，是被压缩了，但文件里没有任何痕迹能说明这件事。
     *
     * <p>这正是 Day 10 在 {@code Transcript.read} 里预留
     * "未知记录类型跳过"那套机制的用途：它让今天能加一种新事件，
     * 而不影响任何已经写好的旧会话文件。
     */
    default void onCompact(CompactResult result) {
    }
}
