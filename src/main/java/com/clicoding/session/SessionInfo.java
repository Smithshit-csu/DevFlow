package com.clicoding.session;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/**
 * 一个会话的摘要 —— 列表页上显示的一行。
 *
 * <p>由 {@code SessionStore.list()} 从 transcript 文件里<b>扫描</b>出来
 * （见 {@code Transcript.summarize}），不加载完整消息。
 *
 * <p>字段的时间既有 {@link Instant} 又有 {@code boolean}，是刻意区分两件事：
 * <ul>
 *   <li>{@code ended} —— 文件里有没有 end 记录，这是<b>事实</b></li>
 *   <li>{@code endedAt} —— 那次结束发生在什么时候，这是<b>细节</b>（可能缺失）</li>
 * </ul>
 * 如果只留 {@code endedAt}，用 null 同时表示"没正常结束"和"结束了但不知道时间"，
 * 调用方就分不清这两种情况了 —— 而这恰恰是恢复时最需要知道的区别。
 *
 * @param id          会话 id（也是文件名去掉后缀）
 * @param file        transcript 文件路径
 * @param startedAt   会话开始时间。<b>保证非空</b> —— 元数据缺失或损坏时退回文件修改时间，
 *                    因为"排序键为空"会让列表顺序变得随机，比不精确更糟
 * @param endedAt     正常结束的时间；未正常结束或记录缺失时为 null
 * @param ended       是否有 end 记录
 * @param model       当时使用的模型；未知为 null
 * @param messageCount 消息条数（已重放 clear / rollback）
 * @param preview     第一条用户消息的摘要；没有则 null
 * @param sizeBytes   文件大小
 * @param problems    读取这个文件时发现的问题
 */
public record SessionInfo(
        String id,
        Path file,
        Instant startedAt,
        Instant endedAt,
        boolean ended,
        String model,
        int messageCount,
        String preview,
        long sizeBytes,
        List<String> problems
) {

    /**
     * 上一次会话没有正常收尾 —— 被强制关闭、崩溃，或者断电。
     *
     * <p>这个信息值得在列表上标出来：它解释了"为什么这段历史看起来戛然而止"，
     * 否则用户会以为是自己记错了，或者程序丢了数据。
     */
    public boolean unfinished() {
        return !ended;
    }

    public boolean unreadable() {
        return !problems.isEmpty();
    }
}
