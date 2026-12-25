package com.clicoding.llm.openai;

import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.ChatRequest;
import com.clicoding.llm.ChatResponse;
import com.clicoding.llm.ToolCall;
import com.clicoding.llm.ToolDefinition;
import com.clicoding.tool.JsonSchema;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具调用协议的契约测试。
 *
 * <p><b>为什么这几条测试特别重要？</b>
 * 因为它们守的是"我们和服务端之间的约定"。这个约定一旦写错，
 * 症状不是编译报错，而是运行时的诡异行为：
 * <ul>
 *   <li>字段名写错（{@code toolCalls} vs {@code tool_calls}）→
 *       服务端收不到工具定义，模型永远不调用工具，而且不报错</li>
 *   <li>嵌套结构写错 → 服务端 400，错误信息还未必说得清楚</li>
 *   <li>分片拼接写错 → 参数变成半截 JSON，工具执行失败</li>
 * </ul>
 *
 * <p><b>这类"静默失败"的 bug，靠手工点几下很难发现，靠测试却能一眼锁定。</b>
 * 这也是单元测试最该投入的地方 —— 不是测"1+1=2"，而是测<b>契约与边界</b>。
 */
class ToolProtocolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // ------------------------------------------------------------------
    // 出方向：我们发给服务端的 JSON 必须符合协议
    // ------------------------------------------------------------------

    @Test
    @DisplayName("ToolCall 序列化成协议要求的嵌套结构")
    void toolCallSerialization() throws Exception {
        ToolCall call = new ToolCall("call_1", "read_file", "{\"path\":\"pom.xml\"}");

        JsonNode json = MAPPER.readTree(MAPPER.writeValueAsString(call));

        assertEquals("call_1", json.path("id").asText());
        assertEquals("function", json.path("type").asText());
        // 关键：name 和 arguments 必须嵌在 function 里，而不是挂在顶层
        assertEquals("read_file", json.path("function").path("name").asText());
        assertEquals("{\"path\":\"pom.xml\"}", json.path("function").path("arguments").asText());
        // 顶层不该出现这两个字段（@JsonIgnoreProperties 的作用）
        assertFalse(json.has("name"), "顶层不应出现 name，实际：" + json);
        assertFalse(json.has("arguments"), "顶层不应出现 arguments，实际：" + json);
    }

    @Test
    @DisplayName("ToolDefinition 序列化成 tools 数组要求的元素结构")
    void toolDefinitionSerialization() throws Exception {
        Map<String, Object> schema = JsonSchema.object()
                .string("path", "文件路径", true)
                .integer("limit", "最多读取行数")
                .build();
        ToolDefinition def = new ToolDefinition("read_file", "读取文件", schema);

        JsonNode json = MAPPER.readTree(MAPPER.writeValueAsString(def));

        assertEquals("function", json.path("type").asText());
        assertEquals("read_file", json.path("function").path("name").asText());
        assertEquals("读取文件", json.path("function").path("description").asText());

        JsonNode params = json.path("function").path("parameters");
        assertEquals("object", params.path("type").asText());
        assertEquals("string", params.path("properties").path("path").path("type").asText());
        assertEquals("integer", params.path("properties").path("limit").path("type").asText());
        // required 是独立数组，这是 JSON Schema 的设计，容易写错
        assertEquals("path", params.path("required").get(0).asText());
        assertEquals(1, params.path("required").size());
    }

    @Test
    @DisplayName("请求体里 tools 为空时该字段整体消失")
    void noToolsMeansNoField() throws Exception {
        List<ChatMessage> messages = List.of(ChatMessage.user("hi"));

        String withoutTools = MAPPER.writeValueAsString(
                ChatRequest.of("m", messages, 100, 0, false, List.of()));
        String withTools = MAPPER.writeValueAsString(
                ChatRequest.of("m", messages, 100, 0, false,
                        List.of(new ToolDefinition("t", "d", Map.of()))));

        assertFalse(MAPPER.readTree(withoutTools).has("tools"),
                "无工具时不该发 tools 字段，实际：" + withoutTools);
        assertTrue(MAPPER.readTree(withTools).has("tools"),
                "有工具时必须有 tools 字段，实际：" + withTools);
    }

    @Test
    @DisplayName("tool 角色的消息带上 tool_call_id")
    void toolMessageSerialization() throws Exception {
        ChatMessage msg = ChatMessage.tool("call_1", "文件内容如下……");

        JsonNode json = MAPPER.readTree(MAPPER.writeValueAsString(msg));

        assertEquals("tool", json.path("role").asText());
        assertEquals("call_1", json.path("tool_call_id").asText());
        assertEquals("文件内容如下……", json.path("content").asText());
        assertFalse(json.has("tool_calls"), "tool 消息不该有 tool_calls，实际：" + json);
    }

    @Test
    @DisplayName("模型请求调用工具时，assistant 消息的 content 是 null 而不是空串")
    void assistantToolCallMessageKeepsNullContent() throws Exception {
        ChatMessage msg = ChatMessage.assistantToolCalls(
                List.of(new ToolCall("call_1", "read_file", "{}")));

        JsonNode json = MAPPER.readTree(MAPPER.writeValueAsString(msg));

        assertEquals("assistant", json.path("role").asText());
        // null 和 "" 语义不同：null 表示"没有说话"，"" 表示"说了空话"
        assertTrue(json.path("content").isNull(), "content 应为 null，实际：" + json);
        assertEquals(1, json.path("tool_calls").size());
    }

    @Test
    @DisplayName("消息序列化时不得混入 JavaBean getter 产生的多余字段")
    void noAccidentalBeanProperties() throws Exception {
        // 【真实踩坑】isEmpty() 符合 JavaBean 的 isXxx() getter 约定，
        // 不加 @JsonIgnore 的话 Jackson 会写出一句 "empty": false ——
        // 服务端会忽略未知字段，所以不报错，只是每条消息每轮白付几个 token
        JsonNode json = MAPPER.readTree(
                MAPPER.writeValueAsString(ChatMessage.user("你好")));

        assertEquals("user", json.path("role").asText());
        assertEquals("你好", json.path("content").asText());
        assertEquals(2, json.size(),
                "消息体只该有 role 和 content 两个字段，实际：" + json);
        assertFalse(json.has("empty"), "isEmpty() 被误当成属性序列化了：" + json);
    }

    // ------------------------------------------------------------------
    // 入方向：解析服务端返回的工具调用
    // ------------------------------------------------------------------

    @Test
    @DisplayName("非流式响应能解析出 tool_calls")
    void parseNonStreamingToolCalls() {
        String json = """
                {
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "content": null,
                      "tool_calls": [{
                        "id": "call_abc",
                        "type": "function",
                        "function": {"name": "read_file", "arguments": "{\\"path\\":\\"pom.xml\\"}"}
                      }]
                    },
                    "finish_reason": "tool_calls"
                  }],
                  "usage": {"prompt_tokens": 100, "completion_tokens": 20, "total_tokens": 120}
                }
                """;

        ChatResponse response = OpenAiCompatibleProvider.parse(json);

        assertTrue(response.wantsToolCall());
        assertEquals(1, response.toolCalls().size());
        assertNull(response.content(), "只请求工具时 content 应为 null");
        assertEquals("call_abc", response.toolCalls().get(0).id());
        assertEquals("read_file", response.toolCalls().get(0).name());
        assertEquals("{\"path\":\"pom.xml\"}", response.toolCalls().get(0).arguments());
        assertEquals(100, response.usage().promptTokens());
    }

    @Test
    @DisplayName("普通文本回复不会被误判为工具调用")
    void plainTextIsNotAToolCall() {
        String json = """
                {"choices":[{"message":{"role":"assistant","content":"你好"},
                 "finish_reason":"stop"}],"usage":{}}
                """;

        ChatResponse response = OpenAiCompatibleProvider.parse(json);

        assertFalse(response.wantsToolCall());
        assertTrue(response.toolCalls().isEmpty());
        assertEquals("你好", response.content());
    }

    // ------------------------------------------------------------------
    // 流式：tool_calls 的分片拼接（Day 4 最容易写错的一段）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("流式 tool_calls 的分片能正确拼接")
    void streamToolCallsAreAssembled() {
        // 真实场景：arguments 被切成多片，id/name 只在首片出现
        String sse = """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"read_file","arguments":""}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\\"pa"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"th\\":\\"pom"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":".xml\\"}"}}]}}]}

                data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """;

        ChatResponse response = stream(sse);

        assertTrue(response.wantsToolCall());
        assertEquals(1, response.toolCalls().size());
        ToolCall call = response.toolCalls().get(0);
        assertEquals("call_1", call.id());
        assertEquals("read_file", call.name());
        // 拼接结果必须是完整的合法 JSON —— 这正是"不能边收边解析"的原因
        assertEquals("{\"path\":\"pom.xml\"}", call.arguments());
    }

    @Test
    @DisplayName("流式下并行调用多个工具时分片不会串台")
    void streamParallelToolCallsDoNotMix() {
        // index 0 和 index 1 的分片交错到达 —— 这是最容易写出并发 bug 的地方
        String sse = """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","function":{"name":"read_file","arguments":"{\\"path\\":"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_b","function":{"name":"list_dir","arguments":"{\\"dir\\":"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\\"a.txt\\"}"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"arguments":"\\"src\\"}"}}]}}]}

                data: [DONE]

                """;

        ChatResponse response = stream(sse);

        assertEquals(2, response.toolCalls().size());
        // TreeMap 保证按 index 排序，顺序稳定可预测
        assertEquals("read_file", response.toolCalls().get(0).name());
        assertEquals("{\"path\":\"a.txt\"}", response.toolCalls().get(0).arguments());
        assertEquals("list_dir", response.toolCalls().get(1).name());
        assertEquals("{\"dir\":\"src\"}", response.toolCalls().get(1).arguments());
    }

    @Test
    @DisplayName("【P1 回归】流被掐断时标记为 incomplete，而不是当成完整回答")
    void detectsTruncatedStream() {
        // 服务端或中间代理「优雅关闭连接」：有内容，但既没有 [DONE]，
        // 也没有 finish_reason。readLine() 只是返回 null，循环正常退出 ——
        // 修复前这种情况会被当成"模型说完了"，用户看到半句话且无任何提示
        String sse = """
                data: {"choices":[{"delta":{"content":"这是半句"}}]}

                data: {"choices":[{"delta":{"content":"话，后面没了"}}]}

                """;

        ChatResponse response = OpenAiCompatibleProvider.parseSse(
                streamOf(sse), delta -> {
                });

        assertTrue(response.isIncomplete(), "缺少结束标记时应判定为截断");
        assertEquals("这是半句话，后面没了", response.content());
        // 和"模型主动说到长度上限"是两回事 —— 那个属于协议内的正常情况
        assertFalse(response.isTruncated());
    }

    @Test
    @DisplayName("收到 [DONE] 的正常流不会被误判为截断")
    void completeStreamIsNotFlagged() {
        String sse = """
                data: {"choices":[{"delta":{"content":"完整回答"}}]}

                data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

                data: [DONE]

                """;

        ChatResponse response = OpenAiCompatibleProvider.parseSse(
                streamOf(sse), delta -> {
                });

        assertFalse(response.isIncomplete(), "有 [DONE] 就是正常结束");
        assertEquals("stop", response.finishReason());
    }

    @Test
    @DisplayName("有 finish_reason 但没有 [DONE] 也算正常结束")
    void finishReasonAloneIsEnough() {
        // 有些服务端不发 [DONE]，只给 finish_reason —— 不该误报截断
        String sse = """
                data: {"choices":[{"delta":{"content":"回答"}}]}

                data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

                """;

        ChatResponse response = OpenAiCompatibleProvider.parseSse(
                streamOf(sse), delta -> {
                });

        assertFalse(response.isIncomplete());
    }

    @Test
    @DisplayName("流式文本仍然即时回调，工具调用分片则不回调")
    void streamingStillPushesTextDeltas() {
        String sse = """
                data: {"choices":[{"delta":{"content":"你"}}]}

                data: {"choices":[{"delta":{"content":"好"}}]}

                data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

                data: [DONE]

                """;

        List<String> received = new ArrayList<>();
        ChatResponse response = OpenAiCompatibleProvider.parseSse(streamOf(sse), received::add);

        assertEquals(List.of("你", "好"), received, "每一片文本都应立刻回调");
        assertEquals("你好", response.content());
    }

    // ------------------------------------------------------------------

    private static ChatResponse stream(String sse) {
        return OpenAiCompatibleProvider.parseSse(streamOf(sse), delta -> {
        });
    }

    private static ByteArrayInputStream streamOf(String sse) {
        return new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8));
    }
}
