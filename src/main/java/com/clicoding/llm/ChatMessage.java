package com.clicoding.llm;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * 一条对话消息。
 *
 * <p><b>关键认知：大模型 API 是"无状态"的。</b>
 * 服务端不保存任何对话历史，每次请求都必须把完整上下文重新发过去。
 * 所谓"多轮对话"，本质是我们自己在客户端维护一个 List&lt;ChatMessage&gt;
 * 并反复全量提交。这一点是理解 Agent 成本与上下文管理的起点。
 *
 * <p>用 record 的理由：消息一旦产生就代表历史事实，不应该被修改。
 * 需要"改变"时应该追加新消息，而不是改旧的 —— 这也是事件溯源（Event Sourcing）的思路，
 * Claude Code 的 transcript 文件就是按这个模型设计的。
 *
 * <p><b>Day 4 起，一条消息可以承载四种形态</b>：
 * <table border="1">
 *   <tr><th>role</th><th>content</th><th>toolCalls</th><th>含义</th></tr>
 *   <tr><td>system</td><td>提示词</td><td>-</td><td>角色设定</td></tr>
 *   <tr><td>user</td><td>用户输入</td><td>-</td><td>用户说话</td></tr>
 *   <tr><td>assistant</td><td>回复文本</td><td>-</td><td>模型正常回答</td></tr>
 *   <tr><td>assistant</td><td><b>null</b></td><td><b>有值</b></td><td><b>模型请求调用工具</b></td></tr>
 *   <tr><td>tool</td><td>执行结果</td><td>-</td><td><b>我们把工具结果回传给模型</b></td></tr>
 * </table>
 *
 * <p>注意第四行：模型请求调用工具时，{@code content} 是 <b>null</b> 而
 * {@code toolCalls} 有值 —— 这是协议规定的形态，不是数据缺失。
 * 历史上必须保留这条带 tool_calls 的 assistant 消息，
 * 因为后面的 tool 结果消息要靠 {@code tool_call_id} 和它配对。
 *
 * @param role       角色
 * @param content    文本内容；模型只请求工具调用时为 null
 * @param toolCalls  模型请求调用的工具列表，仅 assistant 消息可能有值
 * @param toolCallId 本消息回应的是哪一次工具调用，仅 tool 消息有值
 */
public record ChatMessage(
        Role role,
        String content,

        @JsonProperty("tool_calls")
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        List<ToolCall> toolCalls,

        @JsonProperty("tool_call_id")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String toolCallId
) {

    /**
     * 紧凑构造器：把 null 归一成空列表，并做防御性拷贝。
     *
     * <p>否则每个读 {@code toolCalls()} 的地方都要判空 —— 一个必然被漏掉的负担。
     * 在构造时归一化一次，后续代码就不用操心了（"把不变量固化在边界"）。
     */
    public ChatMessage {
        toolCalls = (toolCalls == null) ? List.of() : List.copyOf(toolCalls);
    }

    // ---- 静态工厂方法：比 new ChatMessage(...) 可读性更好 ----

    public static ChatMessage system(String content) {
        return new ChatMessage(Role.SYSTEM, content, null, null);
    }

    public static ChatMessage user(String content) {
        return new ChatMessage(Role.USER, content, null, null);
    }

    public static ChatMessage assistant(String content) {
        return new ChatMessage(Role.ASSISTANT, content, null, null);
    }

    /**
     * 一条"请求调用工具"的 assistant 消息。
     *
     * <p>content 传 null 是刻意为之：协议规定此时 assistant 没有说话，
     * 只有调用意图。有些实现会塞个空串，但 null 更准确地表达了语义，
     * 且主流服务端都接受。
     */
    public static ChatMessage assistantToolCalls(List<ToolCall> calls) {
        return new ChatMessage(Role.ASSISTANT, null, calls, null);
    }

    /**
     * 一条"边说边调工具"的 assistant 消息 —— <b>content 和 toolCalls 同时有值</b>。
     *
     * <p>模型经常这么干：先说一句"我先看看配置文件"，紧接着就发起调用。
     * 协议完全允许（这本就是从服务端返回来的形态），我们此前把 content 丢掉了。
     *
     * <p><b>丢掉它的代价是隐蔽的</b>：那句话在界面上看得到，
     * 但历史里没有、transcript 里没有，于是<b>摘要里也没有</b> ——
     * 模型自己再也看不到"我上次打算干什么"，只剩"我调用了 read_file"。
     * 压缩之后尤其明显：意图全丢，只剩一串工具名。
     *
     * <p>（第四轮审查的 P3-6。它从 Day 5 起就在，只是没人注意到 ——
     * <b>"界面上看得到"容易让人以为"系统知道"，而历史才是模型的全部世界。</b>）
     */
    public static ChatMessage assistantToolCalls(String content, List<ToolCall> calls) {
        return new ChatMessage(Role.ASSISTANT,
                (content == null || content.isBlank()) ? null : content, calls, null);
    }

    /**
     * 一条"工具执行结果"消息，用于回传给模型。
     *
     * <p>{@code toolCallId} 必须和当初那次 {@link ToolCall#id()} 一致 ——
     * 模型靠它把"我请求的"和"你给的"对上号。配对错了模型会彻底懵掉，
     * 而且不会报错，只会答非所问（又是一个隐性问题）。
     */
    public static ChatMessage tool(String toolCallId, String content) {
        return new ChatMessage(Role.TOOL, content, null, toolCallId);
    }

    /**
     * 内容为空白的消息会被接口拒绝，这里做统一兜底。
     *
     * <p><b>【踩坑记录】为什么必须加 {@code @JsonIgnore}？</b>
     * 不加的话，Jackson 会把它当成 JavaBean 约定的布尔 getter（{@code isXxx()}
     * 形式），序列化出一个多余的 {@code "empty": false} 字段：
     * <pre>
     *   {"role":"user","content":"你好","empty":false}
     *                                        ^^^^^^^^^^^^^ 协议里没这东西
     * </pre>
     * 服务端会忽略未知字段，<b>不报错、不警告</b>，所以这个 bug 能一直藏着 ——
     * 代价是每条消息每轮都多付几个 token。
     *
     * <p>这类问题的通用教训：<b>在序列化边界上，"能编译通过"和"发出去的字节正确"
     * 是两回事。</b> JavaBean 的隐式约定（getter 命名规则）会悄悄扩大序列化范围，
     * 唯一可靠的检查手段是<b>看实际发出的报文</b>。
     */
    @JsonIgnore
    public boolean isEmpty() {
        return content == null || content.isBlank();
    }

    /** 这条消息是否携带工具调用请求 */
    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }
}
