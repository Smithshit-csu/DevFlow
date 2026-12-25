package com.clicoding.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 模型发起的一次"工具调用请求"。
 *
 * <p><b>这是 Agent 与聊天机器人的分水岭。</b>
 * 普通聊天里模型只能输出文本；而在 Function Calling（函数调用）机制下，
 * 模型可以输出一个结构化的"我想调用某个函数，参数是这些"的请求。
 * 注意：<b>模型并不执行任何东西</b>，它只是"说"要调用 ——
 * 真正执行的是我们自己的代码，执行结果再由我们塞回对话里。
 * 模型始终只是个文本生成器，这是理解 Agent 的关键。
 *
 * <p><b>协议格式</b>（OpenAI 兼容）：
 * <pre>
 *   {
 *     "id": "call_abc123",
 *     "type": "function",
 *     "function": {
 *       "name": "read_file",
 *       "arguments": "{\"path\": \"pom.xml\"}"
 *     }
 *   }
 * </pre>
 *
 * <p>三个容易踩的点：
 * <ul>
 *   <li>{@code type} 恒为 {@code "function"}，是协议的历史包袱（早期还设计过别的类型）</li>
 *   <li>{@code arguments} 是 <b>JSON 字符串，不是 JSON 对象</b> —— 服务端不解析参数语义，
 *       只当字符串搬运。所以这里保持原始字符串形态，解析交给工具层</li>
 *   <li>{@code id} 是服务端生成的，回传执行结果时<b>必须原样带上</b>，
 *       否则模型无法把结果和请求配对（并行调用多个工具时尤其致命）</li>
 * </ul>
 *
 * <p><b>为什么 @JsonIgnoreProperties 忽略了 name / arguments？</b>
 * 因为 record 的三个组件访问器默认都会被序列化到<b>顶层</b>，而协议要求它们
 * 嵌套在 {@code function} 里。用 {@link JsonProperty} 方法拼出嵌套结构，
 * 再把顶层多出来的两个字段忽略掉，这样既能保持扁平的 Java 数据模型
 * （用起来是 {@code call.name()}），又能产出正确嵌套的 JSON。
 */
@JsonIgnoreProperties({"name", "arguments"})
public record ToolCall(String id, String name, String arguments) {

    /** 协议固定值。早期规范设计过其他调用类型，实际只用到了 function */
    private static final String TYPE_FUNCTION = "function";

    @JsonProperty("type")
    public String wireType() {
        return TYPE_FUNCTION;
    }

    @JsonProperty("function")
    public Function function() {
        return new Function(name, arguments);
    }

    /** 只用于序列化的嵌套结构，业务代码不直接碰它 */
    public record Function(String name, String arguments) {
    }

    /** arguments 为空时（无参数工具）按空 JSON 对象处理，省得调用方到处判空 */
    public String argumentsOrEmptyObject() {
        return (arguments == null || arguments.isBlank()) ? "{}" : arguments;
    }
}
