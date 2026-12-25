package com.clicoding.llm.openai;

import com.clicoding.config.AppConfig;
import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.ChatRequest;
import com.clicoding.llm.ChatResponse;
import com.clicoding.llm.LlmException;
import com.clicoding.llm.LlmProvider;
import com.clicoding.llm.StreamCallback;
import com.clicoding.llm.ToolCall;
import com.clicoding.llm.ToolDefinition;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * OpenAI 兼容协议的 Provider 实现。
 *
 * <p>适用于所有遵循 OpenAI {@code /chat/completions} 规范的服务：
 * DeepSeek、Kimi、通义千问、智谱 GLM、Ollama、vLLM……
 * 差异只在 baseUrl 和 model 名，协议完全一致 —— 这正是适配器模式的价值。
 */
public final class OpenAiCompatibleProvider implements LlmProvider {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 建连超时：TCP 握手的最长等待，防止网络不通时长时间挂起 */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);

    /** 请求超时：模型生成可能很慢，但也不能无限等 */
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(3);

    /** 流式请求超时给得更宽，因为长回复可能持续好几分钟 */
    private static final Duration STREAM_TIMEOUT = Duration.ofMinutes(5);

    /** SSE 数据行的前缀。协议规定是 "data:"，冒号后可以有一个空格 */
    private static final String DATA_PREFIX = "data:";

    /** 服务端用这个标记表示"流结束"。注意它不是 JSON，不能丢给 Jackson 解析 */
    private static final String DONE_MARKER = "[DONE]";

    /** 错误响应体在日志里的截断长度，避免刷屏 */
    private static final int MAX_ERROR_BODY = 512;

    /** debug 模式下单行日志的截断长度 */
    private static final int MAX_DEBUG_LINE = 400;

    private final AppConfig config;
    private final HttpClient httpClient;

    public OpenAiCompatibleProvider(AppConfig config) {
        this.config = config;
        // 【面试点】HttpClient 是线程安全且持有连接池的，必须复用！
        // 每次请求都 new 一个会导致连接无法复用（失去 HTTP keep-alive 优势），
        // 且大量对象堆积会拖慢 GC。所以它在构造器里创建一次，随 Provider 存活。
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public ChatResponse chat(List<ChatMessage> messages, List<ToolDefinition> tools) {
        return chat(messages, tools, config.maxTokens());
    }

    @Override
    public int maxOutputTokens() { return config.maxTokens(); }

    @Override
    public ChatResponse chat(List<ChatMessage> messages, List<ToolDefinition> tools, int maxTokens) {
        ChatRequest request = ChatRequest.of(
                config.model(), messages, Math.max(1, Math.min(maxTokens, config.maxTokens())), config.temperature(), false, tools);

        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(config.chatCompletionsUrl()))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + config.apiKey())
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(toJson(request), StandardCharsets.UTF_8))
                .build();

        debugLog("请求 →", toJson(request));

        HttpResponse<InputStream> response = sendStreaming(httpRequest);
        try (InputStream body = new com.clicoding.os.DeadlineInputStream(response.body(), REQUEST_TIMEOUT)) {
            if (response.statusCode() != 200) throw new LlmException(
                    describeError(response.statusCode(), readBodyQuietly(body)), response.statusCode());
            byte[] bytes = body.readNBytes(4_194_305);
            if (bytes.length > 4_194_304) throw new LlmException("模型响应超过 4 MiB 读取额度");
            return parse(new String(bytes, StandardCharsets.UTF_8));
        } catch (IOException e) { throw new LlmException("读取模型响应失败：" + e.getMessage(), e); }
    }

    // ------------------------------------------------------------------
    // 流式对话（SSE）
    // ------------------------------------------------------------------

    /**
     * 流式对话补全。
     *
     * <p>与非流式的唯一区别在两点：
     * <ol>
     *   <li>请求体里 {@code stream=true}</li>
     *   <li><b>用 {@code BodyHandlers.ofInputStream()} 而不是 {@code ofString()}</b></li>
     * </ol>
     *
     * <p>第二点是整个流式的关键。{@code ofString()} 会阻塞到<b>整个响应体接收完毕</b>
     * 才返回 —— 那时候模型早就把话说完了一遍，流式就完全失去意义。
     * 而 {@code ofInputStream()} 在<b>响应头到达时就立刻返回</b>，
     * body 是一个可以边读边到的字节流。这才是"边生成边显示"的物理基础。
     */
    @Override
    public ChatResponse chatStream(List<ChatMessage> messages, List<ToolDefinition> tools,
                                   StreamCallback callback) {
        ChatRequest request = ChatRequest.of(
                config.model(), messages, config.maxTokens(), config.temperature(), true, tools);

        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(config.chatCompletionsUrl()))
                .timeout(STREAM_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + config.apiKey())
                // SSE 的标准 MIME 类型，服务端据此选择流式返回
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(toJson(request), StandardCharsets.UTF_8))
                .build();

        debugLog("请求(流式) →", toJson(request));

        HttpResponse<InputStream> response = sendStreaming(httpRequest);

        // 注意：这里必须先把错误响应体读完，否则连接不会释放
        if (response.statusCode() != 200) {
            throw new LlmException(
                    describeError(response.statusCode(), readBodyQuietly(
                            new com.clicoding.os.DeadlineInputStream(response.body(), REQUEST_TIMEOUT))),
                    response.statusCode());
        }
        return parseSse(new com.clicoding.os.DeadlineInputStream(response.body(), STREAM_TIMEOUT), callback);
    }

    /**
     * 解析 SSE 流。
     *
     * <p><b>SSE（Server-Sent Events）协议格式</b>，服务端推送的报文长这样：
     * <pre>
     *   data: {"choices":[{"delta":{"content":"你"},"index":0}]}
     *   &lt;空行&gt;
     *   data: {"choices":[{"delta":{"content":"好"},"index":0}]}
     *   &lt;空行&gt;
     *   data: [DONE]
     * </pre>
     *
     * <p>三条规则：
     * <ul>
     *   <li>以 {@code data:} 开头的行携带数据，其它字段（{@code event:}/{@code id:}/{@code retry:}）我们不用</li>
     *   <li><b>空行表示一个事件结束</b>。这里逐行处理，空行直接跳过即可</li>
     *   <li>{@code [DONE]} 是结束标记，<b>它不是合法 JSON</b>，必须先判断再解析</li>
     * </ul>
     *
     * <p>和非流式的另一个区别：增量内容在 {@code delta.content} 里，
     * 而完整响应在 {@code message.content} 里。
     *
     * <p><b>流式下的 tool_calls 是分片到达的，这是本节最难处理的地方。</b>
     * 文本流可以"收到一段显示一段"，但工具调用的 {@code arguments} 是 JSON，
     * 在拼完之前根本无法解析。真实数据长这样（一次 read_file 调用被切成 3 片）：
     * <pre>
     *   {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1",
     *                "function":{"name":"read_file","arguments":""}}]}}]}
     *   {"choices":[{"delta":{"tool_calls":[{"index":0,
     *                "function":{"arguments":"{\"pa"}}]}}]}
     *   {"choices":[{"delta":{"tool_calls":[{"index":0,
     *                "function":{"arguments":"th\":\"pom.xml\"}"}}]}}]}
     * </pre>
     *
     * <p>三条规则：
     * <ol>
     *   <li>{@code index} 是<b>分组键</b>。模型并行调用多个工具时，
     *       不同 index 的分片会交错到达，必须分开累积</li>
     *   <li>{@code id} 和 {@code function.name} <b>只在第一个分片出现</b>，
     *       后续分片里没有 —— 不能指望每片都有完整信息</li>
     *   <li>{@code arguments} 要<b>字符串拼接</b>，不是覆盖。它们是同一个 JSON 的不同片段</li>
     * </ol>
     */
    // 包级可见（而非 private）是刻意的：SSE 分片累积是最容易悄悄出错的一段逻辑，
    // 必须能脱离网络直接喂数据测试。为了可测试性放宽可见性，是常见且值得的取舍
    static ChatResponse parseSse(InputStream body, StreamCallback callback) {
        StringBuilder content = new StringBuilder();
        String finishReason = "stop";
        ChatResponse.Usage usage = ChatResponse.Usage.EMPTY;
        ToolCallAccumulator toolCalls = new ToolCallAccumulator();

        // 【P1 修复】判断"这个流是正常结束还是被中途掐断"。
        //
        // 之前只在循环因 IOException 退出时才认为是异常，但服务端或中间代理
        // 「优雅关闭连接」（正常 FIN，没发 [DONE]）时，readLine() 只是返回 null，
        // 循环正常结束 —— 半截回答会被当成完整回答静默接受，
        // 用户看到断句且无任何提示，模型下一轮还会基于残缺历史继续推理。
        //
        // 现在同时记录两个"正常结束"的证据，两个都没有就判定为截断
        boolean sawDoneMarker = false;
        boolean sawFinishReason = false;

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(body, StandardCharsets.UTF_8))) {

            String line;
            while ((line = com.clicoding.os.BoundedReader.readLine(reader, 262_144, true)) != null) {
                if (line.isEmpty()) {
                    continue;                       // 事件分隔符
                }
                if (!line.startsWith(DATA_PREFIX)) {
                    continue;                       // 非 data 字段
                }
                String payload = line.substring(DATA_PREFIX.length()).trim();
                if (payload.isEmpty()) {
                    continue;
                }
                if (DONE_MARKER.equals(payload)) {
                    debugLog("SSE ←", DONE_MARKER);
                    sawDoneMarker = true;
                    break;                          // 流正常结束
                }

                // debug 打在解析之前：即使某个数据块解析失败，也能看到它原始长什么样
                debugLog("SSE ←", payload);

                JsonNode chunk;
                try {
                    chunk = MAPPER.readTree(payload);
                } catch (JsonProcessingException e) {
                    // 单个数据块损坏不该炸掉整个流 —— 跳过它，继续读后面的
                    continue;
                }

                // usage 通常只在最后一个数据块出现，且那时 choices 是空数组，
                // 所以必须先处理 usage 再判断 choices 是否为空
                JsonNode usageNode = chunk.path("usage");
                if (!usageNode.isMissingNode() && !usageNode.isNull()) {
                    usage = parseUsage(usageNode);
                }

                JsonNode choices = chunk.path("choices");
                if (!choices.isArray() || choices.isEmpty()) {
                    continue;
                }

                JsonNode choice = choices.get(0);
                JsonNode deltaNode = choice.path("delta");

                String delta = deltaNode.path("content").asText("");
                if (!delta.isEmpty()) {
                    if (content.length() + delta.length() > 2_097_152) throw new IOException("模型正文超过 2 MiB 字符额度");
                    content.append(delta);
                    callback.onToken(delta);        // 立刻推给界面
                }

                // 工具调用的分片只累积不回调 —— 半截 JSON 给了界面也没法用
                JsonNode callDelta = deltaNode.path("tool_calls");
                if (callDelta.isArray() && !callDelta.isEmpty()) {
                    toolCalls.accept(callDelta);
                }

                String fr = choice.path("finish_reason").asText("");
                if (!fr.isEmpty()) {
                    sawFinishReason = true;
                    finishReason = fr;
                }
            }
        } catch (IOException e) {
            // 流中途断开（网络抖动、服务端超时）会走到这里。
            // 此时已经收到的部分内容仍然有效，但这里选择抛出，
            // 由上层决定是丢弃还是保留 —— Day 2 先简单处理。
            throw new LlmException("读取流式响应失败：" + e.getMessage(), e);
        }

        // 【P1 修复】既没见到 [DONE] 也没见到 finish_reason —— 说明连接是被掐断的。
        // 标记成 incomplete 而不是抛异常：已经收到的内容仍然有价值，
        // 让上层决定是提示用户还是丢弃，比直接炸掉更灵活
        if (!sawDoneMarker && !sawFinishReason) {
            finishReason = ChatResponse.FINISH_INCOMPLETE;
        }

        // content 为 null 而非空串：模型只请求工具调用时确实没有说话，
        // 这个语义要让上层看得见（ChatMessage 的 assistantToolCalls 依赖它）
        String text = content.isEmpty() ? null : content.toString();
        return new ChatResponse(text, finishReason, usage, toolCalls.finish());
    }

    /**
     * 流式 tool_calls 的分片累积器。
     *
     * <p>为什么用 {@link TreeMap} 而不是 HashMap？
     * 因为并行工具调用的执行顺序应当<b>稳定且可预测</b>。
     * HashMap 的遍历顺序在不同 JVM 版本、不同 key 哈希下都可能不同 ——
     * 而工具执行顺序会影响副作用结果（比如先写文件再读文件 vs 反过来）。
     * <b>凡是顺序会影响结果的地方，都必须用有序容器显式固定住。</b>
     */
    private static final class ToolCallAccumulator {

        private final Map<Integer, String> idByIndex = new HashMap<>();
        private final Map<Integer, String> nameByIndex = new HashMap<>();
        /** 用 StringBuilder 而不是 String 拼接：arguments 可能被切成几十片，
         *  每次 String 相加都会创建新对象，O(n²) 的字符拷贝 */
        private final Map<Integer, StringBuilder> argsByIndex = new TreeMap<>();
        private long totalArgumentChars;

        void accept(JsonNode callDeltas) {
            for (JsonNode delta : callDeltas) {
                int index = delta.path("index").asInt(0);
                if (index < 0 || index >= 256) throw new LlmException("工具调用数量或索引超过限制");

                // id 和 name 只在首片出现，后续分片里是缺字段而不是空串，
                // 所以必须用 hasNonNull 判断，不能用 asText("") 的返回值判断
                if (delta.hasNonNull("id")) {
                    if (delta.path("id").asText().length() > 256) throw new LlmException("工具调用 ID 超限");
                    idByIndex.put(index, delta.path("id").asText());
                }
                JsonNode fn = delta.path("function");
                if (fn.hasNonNull("name")) {
                    if (fn.path("name").asText().length() > 128) throw new LlmException("工具名称超限");
                    nameByIndex.put(index, fn.path("name").asText());
                }
                if (fn.hasNonNull("arguments")) {
                    totalArgumentChars += fn.path("arguments").asText().length();
                    if (totalArgumentChars > 1_048_576) throw new LlmException("工具参数总量超过 1 MiB 字符额度");
                    if ((argsByIndex.containsKey(index) ? argsByIndex.get(index).length() : 0)
                            + fn.path("arguments").asText().length() > 262_144)
                        throw new LlmException("工具参数超过 256 KiB 字符额度");
                    argsByIndex.computeIfAbsent(index, k -> new StringBuilder())
                            .append(fn.path("arguments").asText());
                }
            }
        }

        List<ToolCall> finish() {
            List<ToolCall> result = new ArrayList<>(argsByIndex.size());
            for (Map.Entry<Integer, StringBuilder> e : argsByIndex.entrySet()) {
                int index = e.getKey();
                String name = nameByIndex.get(index);
                if (name == null || name.isBlank()) {
                    // 连名字都没有的分片组是坏数据，丢掉比传下去更安全
                    continue;
                }
                // id 理论上必有，但个别服务端会省略。给个兜底值保证
                // tool_call_id 的配对环境不会因为 null 而失效
                String id = idByIndex.getOrDefault(index, "call_" + index);
                result.add(new ToolCall(id, name, e.getValue().toString()));
            }
            return result;
        }
    }

    private HttpResponse<InputStream> sendStreaming(HttpRequest request) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            throw new LlmException("网络请求失败：" + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("请求被中断", e);
        }
    }

    /** 读取错误响应体。失败本身不该再抛异常，否则会掩盖真正的错误原因 */
    private String readBodyQuietly(InputStream in) {
        try (in) {
            return new String(in.readNBytes(MAX_ERROR_BODY * 4), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "(无法读取响应体: " + e.getMessage() + ")";
        }
    }

    // ------------------------------------------------------------------
    // HTTP 收发
    // ------------------------------------------------------------------

    private String toJson(ChatRequest request) {
        try {
            return MAPPER.writeValueAsString(request);
        } catch (JsonProcessingException e) {
            throw new LlmException("请求体序列化失败：" + e.getMessage(), e);
        }
    }

    /**
     * debug 日志：打印与服务端之间传输的<b>原始报文</b>。
     *
     * <p><b>为什么需要它？</b>
     * 协议类的 bug 有个共同特点：<b>不报错，只是行为不对</b>。
     * 字段名写错、结构嵌套错、某个字段悄悄消失了 —— 全都不抛异常。
     * 靠"多问几个问题看看效果"很难定位，唯一可靠的手段是
     * <b>看实际发出去的字节到底是什么</b>。
     *
     * <p>用环境变量而不是配置项，是因为这属于"排查问题的临时手段"，
     * 不该出现在正常的配置体系里。同时刻意打到 {@code System.err} ——
     * stdout 是给用户看的界面，诊断信息混进去会污染输出
     * （也方便重定向：{@code 2> debug.log} 就能单独存下来）。
     *
     * <p>开启方式：{@code CLICODING_DEBUG=1}
     */
    private static void debugLog(String label, String content) {
        if (System.getenv("CLICODING_DEBUG") == null) {
            return;
        }
        String oneLine = content.replace("\n", " ");
        String shown = oneLine.length() <= MAX_DEBUG_LINE
                ? oneLine
                : oneLine.substring(0, MAX_DEBUG_LINE) + "…(" + oneLine.length() + " 字符)";
        System.err.println("[debug] " + label + " " + shown);
    }

    // ------------------------------------------------------------------
    // 响应解析：用 Jackson 树模型，因为响应结构嵌套且字段可能缺失
    // ------------------------------------------------------------------

    static ChatResponse parse(String json) {
        debugLog("响应 ←", json);
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (JsonProcessingException e) {
            throw new LlmException("响应不是合法 JSON：" + truncate(json), e);
        }

        // 有些服务出错时也返回 200，把错误写在 body 里，这里兜一下
        if (root == null || !root.isObject()) throw new LlmException("模型响应根必须是 JSON 对象");
        if (root.has("error")) {
            throw new LlmException("服务返回错误：" + root.path("error").path("message").asText(root.path("error").toString()));
        }

        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw new LlmException("响应中没有 choices 字段：" + truncate(json));
        }

        JsonNode choice = choices.get(0);
        JsonNode message = choice.path("message");

        // content 可能是 null（例如模型只返回了工具调用）。
        // 这里刻意保留 null 而不是兜底成空串 —— 上层要靠"content 为 null 且有 tool_calls"
        // 这个组合来判断"模型没有说话，只是在请求工具"
        JsonNode contentNode = message.path("content");
        String content = (contentNode.isMissingNode() || contentNode.isNull())
                ? null : contentNode.asText();

        // 【面试点】协议字段是 snake_case（finish_reason），Java 侧是 camelCase，
        // 边界层做转换，业务代码不用感知协议命名风格
        String finishReason = choice.path("finish_reason").asText("stop");

        return new ChatResponse(content, finishReason,
                parseUsage(root.path("usage")), parseToolCalls(message.path("tool_calls")));
    }

    /**
     * 解析消息里的工具调用数组（非流式：参数已经是完整的，不需要拼接）。
     *
     * <p>注意这里对齐了 {@link ToolCall} 的"扁平"数据模型与协议的"嵌套"结构：
     * Java 侧拿到的是 {@code (id, name, arguments)} 三元组，
     * 而协议里 name 和 arguments 藏在 {@code function} 对象内部。
     * <b>在边界处完成这种形状转换，是防腐层的典型职责。</b>
     */
    private static List<ToolCall> parseToolCalls(JsonNode node) {
        if (!node.isArray() || node.isEmpty()) {
            return List.of();
        }
        List<ToolCall> calls = new ArrayList<>(node.size());
        for (JsonNode call : node) {
            JsonNode fn = call.path("function");
            String name = fn.path("name").asText("");
            if (name.isBlank()) {
                continue;       // 没有函数名的调用无法执行，丢弃
            }
            calls.add(new ToolCall(
                    call.path("id").asText(""),
                    name,
                    fn.path("arguments").asText("{}")));
        }
        return calls;
    }

    private static ChatResponse.Usage parseUsage(JsonNode usage) {
        if (usage.isMissingNode() || usage.isNull()) {
            return ChatResponse.Usage.EMPTY;
        }
        return new ChatResponse.Usage(
                usage.path("prompt_tokens").asInt(0),
                usage.path("completion_tokens").asInt(0),
                usage.path("total_tokens").asInt(0));
    }

    // ------------------------------------------------------------------
    // 错误信息友好化
    // ------------------------------------------------------------------

    private String describeError(int status, String body) {
        // switch 表达式（Java 14+）：箭头语法没有贯穿着落（fall-through），更安全
        String hint = switch (status) {
            case 400 -> "请求参数有误（可能是模型名不存在）";
            case 401 -> "API Key 无效或未配置";
            case 403 -> "无权访问该模型或该地区";
            case 404 -> "接口地址不存在，请检查 baseUrl 配置：" + config.baseUrl();
            case 429 -> "请求过于频繁或账户余额不足";
            default -> status >= 500 ? "服务端异常，请稍后重试" : "请求被拒绝";
        };
        return "HTTP " + status + " - " + hint + "\n" + truncate(body);
    }

    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= MAX_ERROR_BODY ? s : s.substring(0, MAX_ERROR_BODY) + "...(已截断)";
    }

    // ------------------------------------------------------------------

    @Override
    public String providerName() {
        return "openai-compatible";
    }

    @Override
    public String modelName() {
        return config.model();
    }

    @Override
    public void close() {
        // Java 21 起 HttpClient 实现了 AutoCloseable，可以主动释放内部资源
        httpClient.close();
    }
}
