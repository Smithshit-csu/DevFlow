package com.clicoding.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

/**
 * 发给模型的"工具说明书"。
 *
 * <p><b>模型是怎么知道有哪些工具的？</b>
 * 不是训练时记住的，而是每次请求时随 {@code tools} 字段一起发过去的。
 * 所以"给 Agent 加一个新工具"不需要重新训练模型 ——
 * 只要在请求里多描述一个函数，模型立刻就会用了。
 * 这是 Function Calling 机制最巧妙的地方，也是 MCP（Model Context Protocol）
 * 能成立的基础：协议标准化了"描述工具"这件事，工具就能跨程序共享。
 *
 * <p><b>description 是最重要的字段。</b>
 * 模型完全靠自然语言描述来判断"什么时候该用这个工具"。
 * 描述写得含糊，模型就会在错误的场景调用它，或者该调用时想不到它。
 * 实践中，<b>调优工具描述比调优代码更能提升 Agent 的成功率</b>。
 *
 * <p><b>序列化格式</b>：
 * <pre>
 *   {
 *     "type": "function",
 *     "function": {
 *       "name": "read_file",
 *       "description": "读取文件内容……",
 *       "parameters": { "type": "object", "properties": {...}, "required": [...] }
 *     }
 *   }
 * </pre>
 *
 * @param name       工具名，模型调用时用它来指代。约定用蛇形命名（read_file），
 *                   因为主流模型的训练数据里函数名多是这个风格
 * @param description 自然语言描述：这个工具做什么、什么时候用、有什么限制
 * @param parameters  JSON Schema 格式的参数说明
 */
@JsonIgnoreProperties({"name", "description", "parameters"})
public record ToolDefinition(String name, String description, Map<String, Object> parameters) {

    @JsonProperty("type")
    public String wireType() {
        return "function";
    }

    @JsonProperty("function")
    public FunctionSpec function() {
        return new FunctionSpec(name, description, parameters);
    }

    /** 只用于序列化的嵌套结构 */
    public record FunctionSpec(String name, String description, Map<String, Object> parameters) {
    }
}
