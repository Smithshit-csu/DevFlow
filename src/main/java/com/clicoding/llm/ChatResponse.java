package com.clicoding.llm;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;

/**
 * 对话补全的响应（已从协议原始 JSON 中提取出我们关心的部分）。
 *
 * <p>为什么不直接把原始 JSON 到处传？
 * 因为上层（Agent 循环）只关心"模型说了什么""是否要调用工具"，
 * 不应该知道 {@code choices[0].message.content} 这种协议细节。
 * 在边界处完成"协议 → 领域模型"的转换，是防腐层（Anti-Corruption Layer）的思想。
 *
 * @param content      模型回复的文本；只请求调用工具时为 null
 * @param finishReason 结束原因：stop=正常结束 / length=达到 max_tokens 被截断 / tool_calls=请求调用工具
 * @param usage        token 用量，用于成本统计
 * @param toolCalls    模型请求调用的工具列表，正常回复时为空列表
 */
public record ChatResponse(String content, String finishReason, Usage usage, List<ToolCall> toolCalls) {

    /**
     * 流式响应被中途掐断的标记（不是协议里的值，是我们自己约定的）。
     *
     * <p>触发条件：流读完了，但<b>既没收到 {@code [DONE]} 标记，也没收到
     * {@code finish_reason} 字段</b> —— 说明连接是被服务端或中间代理
     * 提前关闭的，已经收到的内容只是半句话。
     *
     * <p><b>为什么需要这个？</b> 因为这种截断<b>不会抛异常</b>：
     * 连接被"优雅关闭"时 {@code readLine()} 只是返回 null，循环正常退出。
     * 结果就是半截回答被当成完整回答静默接受 —— 用户看到断句、模型基于
     * 残缺历史继续推理，而且没有任何错误信号。
     */
    public static final String FINISH_INCOMPLETE = "incomplete";

    /** 紧凑构造器：同 ChatMessage，把 null 归一成空列表 */
    public ChatResponse {
        toolCalls = (toolCalls == null) ? List.of() : List.copyOf(toolCalls);
    }

    /** 便利构造器：不带工具调用的普通回复，让非 Agent 场景的调用更简洁 */
    public ChatResponse(String content, String finishReason, Usage usage) {
        this(content, finishReason, usage, null);
    }

    /**
     * Token 用量。
     *
     * <p>Token 是模型处理文本的最小单位，约等于 0.75 个英文单词 / 1~2 个汉字。
     * 计费和上下文窗口限制都按 token 算，所以这是 Agent 必须监控的指标。
     */
    public record Usage(int promptTokens, int completionTokens, int totalTokens) {

        public static final Usage EMPTY = new Usage(0, 0, 0);
    }

    /**
     * 回复是否因为长度上限被硬截断。
     *
     * <p>{@code @JsonIgnore} 是防御性的：{@code ChatResponse} 目前只解析不序列化，
     * 但 Day 10 存 transcript 时会序列化它 —— 到时候 {@code isXxx()} 命名
     * 会让 Jackson 凭空多写一个 {@code "truncated"} 字段。
     * <b>在命名违反直觉的地方提前标注，比将来被咬一口再回来补要好。</b>
     */
    @JsonIgnore
    public boolean isTruncated() {
        return "length".equals(finishReason);
    }

    /**
     * 流是否被中途掐断（没收到 {@code [DONE]}，也没收到 {@code finish_reason}）。
     *
     * <p>和 {@link #isTruncated()} 的区别：
     * <ul>
     *   <li>{@code isTruncated} —— 模型<b>主动</b>说"我还没说完就到了长度上限"，
     *       属于协议内的正常情况，调大 max_tokens 即可</li>
     *   <li>{@code isIncomplete} —— <b>连接断了</b>，模型根本不知道自己被打断了，
     *       属于传输层故障，重试才有意义</li>
     * </ul>
     */
    @JsonIgnore
    public boolean isIncomplete() {
        return FINISH_INCOMPLETE.equals(finishReason);
    }

    /**
     * 模型是否想调用工具。
     *
     * <p><b>为什么不直接判断 {@code !toolCalls.isEmpty()}？</b>
     * 因为两个信号都要看。有些服务端在流式模式下会把 finish_reason 置空，
     * 有些则可能返回 tool_calls 但 finish_reason 是 stop 的异常情况。
     * 任一成立就认为需要处理工具调用，是更宽容也更安全的判断。
     */
    public boolean wantsToolCall() {
        return "tool_calls".equals(finishReason) || !toolCalls.isEmpty();
    }

    /** 回复的文本内容，null 时返回空串，避免调用方到处判空 */
    public String contentOrEmpty() {
        return content == null ? "" : content;
    }
}
