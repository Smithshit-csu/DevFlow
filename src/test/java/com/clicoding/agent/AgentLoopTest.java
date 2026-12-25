package com.clicoding.agent;

import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.ChatResponse;
import com.clicoding.llm.LlmProvider;
import com.clicoding.llm.Role;
import com.clicoding.llm.ToolCall;
import com.clicoding.llm.ToolDefinition;
import com.clicoding.tool.DefaultPermissionManager;
import com.clicoding.tool.JsonSchema;
import com.clicoding.tool.PermissionMode;
import com.clicoding.tool.Tool;
import com.clicoding.tool.ToolRegistry;
import com.clicoding.tool.ToolResult;
import com.clicoding.tool.Workspace;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Agent 循环的逻辑测试。
 *
 * <p><b>这些测试最大的价值是"能测"这件事本身。</b>
 * Day 4 之前，Agent 逻辑和网络、终端缠在一起，想测一次循环就得真的调 API ——
 * 慢、不稳定、花钱，而且没法构造"模型陷入死循环"这种边界场景。
 *
 * <p>现在 {@link AgentLoop} 只依赖 {@link LlmProvider} 和 {@link ToolRegistry}
 * 两个接口，塞一个脚本化的假 Provider 就能把任意场景跑一遍。
 * <b>这就是依赖倒置带来的可测试性 —— 不是抽象本身有价值，而是它换来的东西有价值。</b>
 *
 * <p>测试覆盖的四条终止条件，每一条都对应一种真实会发生的故障：
 * <table>
 *   <tr><th>测试</th><th>对应的现实故障</th></tr>
 *   <tr><td>正常完成</td><td>—</td></tr>
 *   <tr><td>工具调用后继续</td><td>—</td></tr>
 *   <tr><td>轮数上限</td><td>模型被一个无法完成的任务卡住，无限烧钱</td></tr>
 *   <tr><td>重复调用检测</td><td>模型反复用同样参数调同一个工具</td></tr>
 *   <tr><td>上下文耗尽</td><td>长任务把窗口撑爆，下一次请求直接被拒</td></tr>
 * </table>
 */
class AgentLoopTest {

    private static final int WINDOW = 64_000;

    /** 与被测实现保持一致的阈值。测试断言写"规格值"，不写"观察值" */
    private static final int LOOP_DETECT_THRESHOLD = 3;

    // ------------------------------------------------------------------
    // 正常路径
    // ------------------------------------------------------------------

    @Test
    @DisplayName("模型直接回答时，一轮就结束")
    void completesInOneRoundWhenNoToolCall() {
        ScriptedProvider provider = new ScriptedProvider()
                .enqueue(text("你好，有什么可以帮你？"));

        Conversation conv = newConversation();
        conv.addUser("你好");

        AgentResult result = run(provider, registry(), conv, 10);

        assertTrue(result.isCompleted());
        assertEquals(1, result.rounds());
        assertEquals("你好，有什么可以帮你？", result.finalText());
        // 历史应以 assistant 结尾，且结构健康
        assertEquals(Role.ASSISTANT, lastRole(conv));
        assertTrue(conv.validate().isEmpty(), "历史结构应正常：" + conv.validate());
    }

    @Test
    @DisplayName("工具结果回传后模型继续回答 —— 这是 Agent 与聊天机器人的分界")
    void feedsToolResultBackToModel() {
        ScriptedProvider provider = new ScriptedProvider()
                .enqueue(toolCall("call_1", "echo", "{\"text\":\"hi\"}"))
                .enqueue(text("我查到了：result-1"));

        Conversation conv = newConversation();
        conv.addUser("帮我看看");

        AgentResult result = run(provider, registry(new FakeTool("echo")), conv, 10);

        assertTrue(result.isCompleted());
        assertEquals(2, result.rounds());
        assertEquals("我查到了：result-1", result.finalText());

        // 【关键断言】第二次请求里必须带着 tool 执行结果 ——
        // 这正是 Day 5 补上的那一步，也是"模型能看到自己动作后果"的证据
        List<ChatMessage> secondRequest = provider.requestAt(1);
        ChatMessage toolMsg = secondRequest.get(secondRequest.size() - 1);
        assertEquals(Role.TOOL, toolMsg.role());
        assertEquals("call_1", toolMsg.toolCallId());
        assertEquals("result-1", toolMsg.content());

        // 而倒数第二条必须是带 tool_calls 的 assistant 消息 ——
        // 少了它，tool 消息就成了"找不到父亲的孤儿"，服务端会拒绝请求
        ChatMessage assistantMsg = secondRequest.get(secondRequest.size() - 2);
        assertEquals(Role.ASSISTANT, assistantMsg.role());
        assertEquals(1, assistantMsg.toolCalls().size());
        assertEquals("call_1", assistantMsg.toolCalls().get(0).id());
    }

    @Test
    @DisplayName("多轮工具调用后，历史里的配对关系完整无缺")
    void maintainsToolPairingAcrossRounds() {
        ScriptedProvider provider = new ScriptedProvider()
                .enqueue(toolCall("c1", "echo", "{\"text\":\"a\"}"))
                .enqueue(toolCall("c2", "echo", "{\"text\":\"b\"}"))
                .enqueue(toolCall("c3", "echo", "{\"text\":\"c\"}"))
                .enqueue(text("三个都查完了"));

        Conversation conv = newConversation();
        conv.addUser("依次查三次");

        AgentResult result = run(provider, registry(new FakeTool("echo")), conv, 10);

        assertEquals(4, result.rounds());
        // 每轮结束后校验一次历史：这比在最后校验一次更能定位问题出在哪一轮
        assertTrue(conv.validate().isEmpty(),
                "三轮工具调用后历史应无配对问题：" + conv.validate());
        // system(1) + user(1) + 3 组 (assistant tool_calls + tool 结果) + 最终回答(1)
        assertEquals(9, conv.messageCount());
    }

    @Test
    @DisplayName("一次返回多个工具调用时，逐个执行且全部回传")
    void executesAllParallelToolCalls() {
        ScriptedProvider provider = new ScriptedProvider()
                .enqueue(new ChatResponse(null, "tool_calls", ChatResponse.Usage.EMPTY, List.of(
                        new ToolCall("p1", "echo", "{\"text\":\"x\"}"),
                        new ToolCall("p2", "echo", "{\"text\":\"y\"}"))))
                .enqueue(text("两个都拿到了"));

        FakeTool tool = new FakeTool("echo");
        Conversation conv = newConversation();
        conv.addUser("并行查两个");

        AgentResult result = run(provider, registry(tool), conv, 10);

        assertEquals(2, tool.callCount(), "两个调用都要被执行");
        assertEquals(2, result.rounds());
        // 【重要】两个都得回传。少回传一个，服务端会因为数量不匹配直接拒绝下一次请求
        List<ChatMessage> secondRequest = provider.requestAt(1);
        long toolMsgCount = secondRequest.stream().filter(m -> m.role() == Role.TOOL).count();
        assertEquals(2, toolMsgCount, "两个调用都必须有对应的结果消息");
    }

    // ------------------------------------------------------------------
    // 终止条件
    // ------------------------------------------------------------------

    @Test
    @DisplayName("达到轮数上限时停止，并留下完整的收尾消息")
    void stopsAtMaxRounds() {
        // 模型永远在请求工具，从不给最终回答
        ScriptedProvider provider = new ScriptedProvider();
        for (int i = 0; i < 10; i++) {
            provider.enqueue(toolCall("c" + i, "echo", "{\"text\":\"" + i + "\"}"));
        }

        Conversation conv = newConversation();
        conv.addUser("无休止的任务");

        AgentResult result = run(provider, registry(new FakeTool("echo")), conv, 3);

        assertEquals(AgentResult.Status.MAX_ROUNDS, result.status());
        assertEquals(3, result.rounds());
        // 收尾消息很重要：否则下一次用户提问时，历史里会出现两个连续的 user 消息
        assertEquals(Role.ASSISTANT, lastRole(conv));
        assertTrue(conv.validate().isEmpty(), "中断后历史仍应健康：" + conv.validate());
    }

    @Test
    @DisplayName("模型原地打转时被检测并中断")
    void detectsRepeatedToolCalls() {
        // 参数完全相同的调用，连发多次 —— 现实中表现为"模型读了同一个文件 8 遍"
        ScriptedProvider provider = new ScriptedProvider();
        for (int i = 0; i < 6; i++) {
            provider.enqueue(toolCall("c" + i, "echo", "{\"text\":\"same\"}"));
        }

        Conversation conv = newConversation();
        conv.addUser("卡住的任务");

        AgentResult result = run(provider, registry(new FakeTool("echo")), conv, 10);

        assertEquals(AgentResult.Status.LOOP_DETECTED, result.status());
        // 【D-2 断言收紧】这里原本写的是 rounds <= 4，比"连续 3 次就中断"宽了一格 ——
        // 而正是这一格余量让一个 off-by-one 缺陷（实际要等到第 4 轮才触发）
        // 从测试里溜了过去。断言应该写成【文档宣称的那个值】，
        // 而不是"我看到的值再加点余量"—— 后者会让规格检查退化成回归快照
        assertEquals(LOOP_DETECT_THRESHOLD, result.rounds(),
                "第 " + LOOP_DETECT_THRESHOLD + " 次相同调用时就该中断，实际跑了 "
                        + result.rounds() + " 轮");
        assertEquals(Role.ASSISTANT, lastRole(conv));
        assertTrue(conv.validate().isEmpty(), "中断后历史仍应健康：" + conv.validate());
    }

    @Test
    @DisplayName("参数不同的连续调用不算重复 —— 依次读多个文件是正常行为")
    void differentArgumentsAreNotTreatedAsLoop() {
        ScriptedProvider provider = new ScriptedProvider();
        for (int i = 0; i < 5; i++) {
            provider.enqueue(toolCall("c" + i, "echo", "{\"text\":\"file" + i + ".txt\"}"));
        }
        provider.enqueue(text("五个文件都读完了"));

        Conversation conv = newConversation();
        conv.addUser("读五个文件");

        AgentResult result = run(provider, registry(new FakeTool("echo")), conv, 10);

        // 这一条守的是"误报"：如果检测逻辑写松了，正常的批量操作会被误判成死循环
        assertTrue(result.isCompleted(), "不该被误判为循环，实际状态：" + result.status());
        assertEquals(6, result.rounds());
    }

    @Test
    @DisplayName("上下文接近上限时主动停止")
    void stopsBeforeContextExhausted() {
        // 把窗口设得极小，让第一次检查就触发 ——
        // 这是"构造极端场景"的便利：真实环境里要撑爆 64K 窗口得聊很久，
        // 而单元测试里改一个数字就够了
        Conversation conv = new Conversation("系统提示", 10);
        conv.addUser("这个问题会撑爆上下文");
        ScriptedProvider provider = new ScriptedProvider().enqueue(text("回答"));

        AgentResult result = run(provider, registry(), conv, 10);

        assertEquals(AgentResult.Status.CONTEXT_EXHAUSTED, result.status());
        assertEquals(0, provider.requestCount(), "应在调用模型之前就停下，不该浪费一次请求");
    }

    /**
     * <b>【Day 11】接近上限时先压缩，腾出空间继续跑。</b>
     *
     * <p>和上面那条形成对照：同样是"上下文吃紧"，结果却不同 ——
     *
     * <table border="1">
     *   <tr><th>场景</th><th>为什么不同</th><th>结果</th></tr>
     *   <tr><td>{@code stopsBeforeContextExhausted}</td>
     *       <td>只有一条 user 消息，<b>没有可压的东西</b>
     *           （切点只能落在提问边界上，而唯一的边界就是开头）</td>
     *       <td>停止</td></tr>
     *   <tr><td>本测试</td>
     *       <td>多轮历史，<b>有东西可压</b></td>
     *       <td>压缩后继续</td></tr>
     * </table>
     *
     * <p>两条一起看，才说明"压缩是尽力而为的补救，不是万能的" ——
     * <b>救不回来时仍然要能干净地停下来</b>，而不是硬发一个注定被拒绝的请求。
     */
    @Test
    @DisplayName("【Day 11】接近上限且历史可压时，压缩后继续")
    void compactsInsteadOfStoppingWhenItCan() {
        Conversation conv = new Conversation("系统提示", 3000);
        fillRounds(conv, 6);

        assertTrue(conv.isNearLimit(), "前置条件：占用应当已经接近上限");
        int before = conv.estimatedTokens();

        ScriptedProvider provider = new ScriptedProvider().enqueue(text("我继续回答"));
        AgentResult result = run(provider, registry(), conv, 10);

        assertTrue(conv.hasSummary(), "应当发生过压缩");
        assertTrue(conv.estimatedTokens() < before,
                "压缩后占用应当下降：" + before + " → " + conv.estimatedTokens());
        assertTrue(result.isCompleted(),
                "腾出空间后应当继续跑完，而不是停止。实际状态：" + result.status());
    }

    /** 塞入若干轮"提问 → 请求调工具 → 结果 → 回答" */
    private static void fillRounds(Conversation conv, int rounds) {
        for (int i = 0; i < rounds; i++) {
            conv.addUser("第 " + i + " 个问题：" + "问".repeat(200));
            conv.addAssistantToolCalls(
                    List.of(new ToolCall("c" + i, "read_file", "{\"path\":\"a.java\"}")));
            conv.addToolResult("c" + i, "内容".repeat(200));
            conv.addAssistant("第 " + i + " 个回答：" + "答".repeat(200));
        }
    }

    // ------------------------------------------------------------------
    // 事件回调
    // ------------------------------------------------------------------

    @Test
    @DisplayName("轮次与工具事件按正确顺序回调")
    void emitsEventsInOrder() {
        ScriptedProvider provider = new ScriptedProvider()
                .enqueue(toolCall("c1", "echo", "{\"text\":\"x\"}"))
                .enqueue(text("完成"));

        List<String> events = new ArrayList<>();
        AgentListener listener = new AgentListener() {
            @Override
            public void onRoundStart(int round, int maxRounds) {
                events.add("roundStart:" + round);
            }

            @Override
            public void onTextDelta(String delta) {
                events.add("text");
            }

            @Override
            public void onToolCall(ToolCall call) {
                events.add("toolCall:" + call.name());
            }

            @Override
            public void onToolResult(ToolResult result) {
                events.add("toolResult");
            }
        };

        run(provider, registry(new FakeTool("echo")), newConversation(), 10, listener);

        assertEquals(List.of(
                "roundStart:1",
                "text",              // 第一轮模型说的话（这里为空串，但事件照发）
                "toolCall:echo",
                "toolResult",
                "roundStart:2",
                "text"
        ), events);
    }

    // ------------------------------------------------------------------
    // 测试替身
    // ------------------------------------------------------------------

    /** 带脚本的假 Provider：按顺序吐出预设的响应，并记录收到的每一次请求 */
    private static final class ScriptedProvider implements LlmProvider {

        private final Deque<ChatResponse> script = new ArrayDeque<>();
        private final List<List<ChatMessage>> requests = new ArrayList<>();

        ScriptedProvider enqueue(ChatResponse response) {
            script.addLast(response);
            return this;
        }

        @Override
        public ChatResponse chat(List<ChatMessage> messages, List<ToolDefinition> tools) {
            requests.add(List.copyOf(messages));
            if (script.isEmpty()) {
                throw new IllegalStateException(
                        "脚本已用完 —— 说明循环比预期多调用了一次模型（第 "
                                + (requests.size()) + " 次）");
            }
            return script.removeFirst();
        }

        List<ChatMessage> requestAt(int index) {
            return requests.get(index);
        }

        int requestCount() {
            return requests.size();
        }

        @Override
        public String providerName() {
            return "scripted";
        }

        @Override
        public String modelName() {
            return "scripted-model";
        }
    }

    /**
     * 假工具：不碰文件系统，只记录被调了几次。
     *
     * <p><b>【Day 13 起，计数器必须是原子的】</b> 这个类声明了
     * {@link #isReadOnly()} 为 {@code true}，而 Day 13 之后那意味着
     * {@code ToolRunner} 会<b>并发</b>调用它的 {@code execute}。
     *
     * <p>用普通 {@code int} 的话 {@code callCount++} 会竞争
     * （读-改-写三步，不是原子操作），于是"两个调用"偶尔只数到 1 ——
     * 而 {@code executesAllParallelToolCalls} 断言的就是 2。
     *
     * <p><b>这条测试是真的会抖，不是理论担忧</b>：Day 13 全量跑第一次就红了，
     * 报"两个调用都要被执行 expected: &lt;2&gt; but was: &lt;1&gt;"。
     * 它抓到的不是被测代码的缺陷，而是<b>测试替身自己没跟上新契约</b>：
     *
     * <blockquote>
     * 声明只读 = 承诺可以被并行调用（见 {@code Tool.isReadOnly()} 的说明）。
     * </blockquote>
     *
     * <p>生产工具全部满足这条（它们都是无状态的），所以这个坑只在测试里踩到 ——
     * 但值得留在注释里，因为下一个写假工具的人会遇到同一个问题。
     */
    private static final class FakeTool implements Tool {

        private final String name;
        private final AtomicInteger callCount = new AtomicInteger();

        FakeTool(String name) {
            this.name = name;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return "测试用工具";
        }

        @Override
        public Map<String, Object> parameterSchema() {
            return JsonSchema.object().string("text", "随便什么").build();
        }

        @Override
        public boolean isReadOnly() {
            return true;
        }

        @Override
        public ToolResult execute(Map<String, Object> arguments) {
            return ToolResult.ok("result-" + callCount.incrementAndGet());
        }

        int callCount() {
            return callCount.get();
        }
    }

    // ------------------------------------------------------------------
    // 辅助方法
    // ------------------------------------------------------------------

    private static Conversation newConversation() {
        return new Conversation("你是测试助手", WINDOW);
    }

    private static ToolRegistry registry(Tool... tools) {
        // AUTO 模式：这些测试关注的是【循环逻辑】，权限行为另有专门的测试类。
        // 这里必须显式指定而不是依赖默认值 —— 默认的 ASK 模式在测试环境里
        // 没有询问器，会导致所有写操作被拒绝，把循环测试全带偏
        ToolRegistry registry = new ToolRegistry(new DefaultPermissionManager(
                PermissionMode.AUTO, Workspace.currentDirectory()));
        for (Tool tool : tools) {
            registry.register(tool);
        }
        return registry;
    }

    private static AgentResult run(LlmProvider provider, ToolRegistry tools,
                                   Conversation conv, int maxRounds) {
        return run(provider, tools, conv, maxRounds, new AgentListener() {
        });
    }

    private static AgentResult run(LlmProvider provider, ToolRegistry tools,
                                   Conversation conv, int maxRounds, AgentListener listener) {
        // 【默认用规则压缩器】这类测试关注的是循环本身的行为，
        // 不该被"压缩要不要调模型"干扰 —— 用 LlmCompressor 的话，
        // 压缩会消耗掉 ScriptedProvider 的一个脚本响应，
        // 于是"循环调了几次模型"这个断言就失去了意义。
        //
        // （这一点是被测试自己抓出来的：加了 LLM 压缩之后，
        //   compactsInsteadOfStoppingWhenItCan 报"脚本已用完" ——
        //   那正是压缩在调模型的证据。）
        return run(provider, tools, conv, maxRounds, listener, new RuleBasedCompressor());
    }

    private static AgentResult run(LlmProvider provider, ToolRegistry tools,
                                   Conversation conv, int maxRounds, AgentListener listener,
                                   ContextCompressor compressor) {
        // stream=false：假 Provider 没有实现 chatStream，走默认降级路径也能工作，
        // 但显式用非流式让测试意图更清楚
        return new AgentLoop(provider, tools, false, maxRounds, compressor).run(conv, listener);
    }

    private static ChatResponse text(String content) {
        return new ChatResponse(content, "stop", ChatResponse.Usage.EMPTY, List.of());
    }

    private static ChatResponse toolCall(String id, String name, String arguments) {
        return new ChatResponse(null, "tool_calls", ChatResponse.Usage.EMPTY,
                List.of(new ToolCall(id, name, arguments)));
    }

    private static Role lastRole(Conversation conv) {
        List<ChatMessage> messages = conv.messages();
        return messages.get(messages.size() - 1).role();
    }
}
