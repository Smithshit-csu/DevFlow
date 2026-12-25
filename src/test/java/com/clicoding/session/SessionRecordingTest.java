package com.clicoding.session;

import com.clicoding.agent.AgentListener;
import com.clicoding.agent.AgentLoop;
import com.clicoding.agent.Conversation;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 端到端：跑一轮真实的 Agent 循环，看磁盘上到底记下了什么。
 *
 * <p><b>为什么需要这层测试？</b>
 *
 * <p>Day 10 的持久化有一个极易出现的失效模式：<b>漏记</b>。
 * 从用户提问到最终回答，消息要经过 {@code Repl.addUser}、
 * {@code AgentLoop.addAssistantToolCalls}、{@code AgentLoop.addToolResult}、
 * {@code AgentLoop.addAssistant} 好几个不同的地方 ——
 * 只要其中任何一处没经过 {@code Conversation.append}，那条消息就不会落盘，
 * 而<b>程序不会有任何异常</b>，只会在某天 {@code --resume} 时表现为
 * "历史里少了一段"。
 *
 * <p>单测 {@code Transcript} 只能证明"给它消息它能写对"，
 * 证明不了"该给的消息一条不少"。只有把整条链路串起来跑一遍，
 * 数一数文件里的记录条数，才能钉住这个不变量。
 *
 * <p>这里唯一没有覆盖的是 {@code Repl} —— 它需要真实终端。
 * 但它对持久化的贡献只有一个 {@code addUser}，由本测试的调用方角色覆盖。
 */
class SessionRecordingTest {

    @TempDir
    Path tempDir;

    /** 一轮完整循环：提问 → 模型要求调用工具 → 工具执行 → 模型给出结论 */
    @Test
    void fullAgentRoundIsRecordedInOrder() throws IOException {
        ScriptedProvider provider = new ScriptedProvider()
                .enqueue(toolCall("call_1", "echo", "{\"text\":\"hi\"}"))
                .enqueue(text("我查到了：result-1"));

        Transcript transcript = newTranscript();
        Conversation conv = new Conversation("你是助手", 64_000, transcript);
        ToolRegistry tools = registry(PermissionMode.AUTO, new EchoTool());

        conv.addUser("帮我看看");                       // Repl 的职责
        new AgentLoop(provider, tools, false).run(conv, silentListener());
        transcript.close("exit");

        Transcript.Loaded loaded = Transcript.read(transcript.file());

        // 【核心断言】历史里有几条消息，文件里就该有几条 —— 一条不多一条不少
        assertEquals(conv.messageCount() - 1, loaded.messageCount(),
                "内存里的历史（去掉不进文件的 system）必须和文件里完全一致");

        List<ChatMessage> messages = loaded.messages();
        assertEquals(Role.USER, messages.get(0).role());
        assertEquals("帮我看看", messages.get(0).content());

        // 工具调用的请求必须原样记下来 —— 后面那条 tool 结果靠 id 和它配对，
        // 丢了它模型就会彻底懵掉（而且不会报错，只会答非所问）
        assertEquals(Role.ASSISTANT, messages.get(1).role());
        assertTrue(messages.get(1).hasToolCalls());
        assertEquals("echo", messages.get(1).toolCalls().get(0).name());
        assertEquals("call_1", messages.get(1).toolCalls().get(0).id());

        assertEquals(Role.TOOL, messages.get(2).role());
        assertEquals("call_1", messages.get(2).toolCallId());
        assertEquals("result-1", messages.get(2).content());

        assertEquals(Role.ASSISTANT, messages.get(3).role());
        assertEquals("我查到了：result-1", messages.get(3).content());

        assertTrue(loaded.problems().isEmpty(), "实际：" + loaded.problems());
    }

    /**
     * <b>system prompt 不进 transcript。</b>
     *
     * <p>它是"程序设定"而不是"对话内容"，恢复时应当用<b>当前</b>的程序设定
     * ——用户可能换了模型、改了项目指令、或者我们发布了新版提示词，
     * 这些改动理应在恢复后生效，而不是被一份三天前的快照盖回去。
     *
     * <p>它也<u>不会</u>丢：模型名、工作目录、开始时间都记在会话元数据里。
     */
    @Test
    void systemPromptIsNotStored() throws IOException {
        Transcript transcript = newTranscript();
        Conversation conv = new Conversation("这段提示词不该出现在文件里", 64_000, transcript);
        conv.addUser("你好");
        transcript.close("exit");

        String raw = java.nio.file.Files.readString(transcript.file());
        assertFalse(raw.contains("这段提示词不该出现在文件里"),
                "system prompt 不该写进 transcript");
        assertEquals(1, Transcript.read(transcript.file()).messageCount());
    }

    /** 权限拒绝也要记 —— 它同样是这次对话的一部分，模型下次靠它避免重蹈覆辙 */
    @Test
    void deniedToolCallIsRecordedToo() throws IOException {
        ScriptedProvider provider = new ScriptedProvider()
                .enqueue(toolCall("call_1", "echo", "{\"text\":\"hi\"}"))
                .enqueue(text("好的，那我不执行了"));

        Transcript transcript = newTranscript();
        Conversation conv = new Conversation("你是助手", 64_000, transcript);
        // READ_ONLY 模式：非只读工具一律拒绝
        ToolRegistry tools = registry(PermissionMode.READ_ONLY, new EchoTool(false));

        conv.addUser("帮我执行一下");
        new AgentLoop(provider, tools, false).run(conv, silentListener());
        transcript.close("exit");

        Transcript.Loaded loaded = Transcript.read(transcript.file());
        assertEquals(4, loaded.messageCount(), "被拒绝的那次调用也要留下完整记录");

        String toolResult = loaded.messages().get(2).content();
        assertTrue(toolResult.contains("拒绝") || toolResult.contains("只读"),
                "拒绝的原因要记下来，模型才能换个思路。实际：" + toolResult);
    }

    /** 恢复出来的历史必须和原始的一模一样 —— 这是持久化唯一真正的要求 */
    @Test
    void recoveredHistoryIsIdenticalToTheOriginal() throws IOException {
        SessionStore store = SessionStore.at(tempDir.resolve("projects"), tempDir.resolve("work"));

        ScriptedProvider provider = new ScriptedProvider()
                .enqueue(toolCall("call_1", "echo", "{\"text\":\"hi\"}"))
                .enqueue(text("结论：result-1"));

        Transcript original = store.create("test-model");
        Conversation conv = new Conversation("你是助手", 64_000, original);
        ToolRegistry tools = registry(PermissionMode.AUTO, new EchoTool());

        conv.addUser("第一问");
        new AgentLoop(provider, tools, false).run(conv, silentListener());
        original.close("exit");

        // 恢复
        Transcript resumed = store.resume(original.meta().id(), "test-model");
        Conversation restored = new Conversation("你是助手", 64_000, resumed);
        restored.restore(resumed.entries().stream().map(Transcript.Entry::message).toList());

        assertEquals(conv.messages().size(), restored.messages().size(),
                "恢复出来的消息条数必须一致");
        for (int i = 1; i < conv.messages().size(); i++) {   // 跳过 system（本地各自生成）
            assertEquals(conv.messages().get(i), restored.messages().get(i),
                    "第 " + i + " 条消息应该逐字段一致");
        }
        assertTrue(restored.validate().isEmpty(),
                "恢复出来的历史必须是合法序列：" + restored.validate());

        resumed.close("exit");
    }

    /** /clear 之后恢复，拿到的应该是空历史 */
    @Test
    void clearedHistoryRecoversEmpty() throws IOException {
        SessionStore store = SessionStore.at(tempDir.resolve("projects"), tempDir.resolve("work"));

        Transcript original = store.create("m");
        Conversation conv = new Conversation("你是助手", 64_000, original);
        conv.addUser("清空之前说的");
        conv.addAssistant("清空之前答的");
        conv.clear();
        conv.addUser("清空之后说的");
        original.close("exit");

        Transcript resumed = store.resume(original.meta().id(), "m");
        assertEquals(1, resumed.messageCount());
        assertEquals("清空之后说的", resumed.entries().get(0).message().content());
        resumed.close("exit");
    }

    /** 请求失败回滚后，文件里不该留下那条孤立的提问 */
    @Test
    void rolledBackQuestionDoesNotSurviveRecovery() throws IOException {
        SessionStore store = SessionStore.at(tempDir.resolve("projects"), tempDir.resolve("work"));

        Transcript original = store.create("m");
        Conversation conv = new Conversation("你是助手", 64_000, original);
        conv.addUser("会失败的一问");
        assertTrue(conv.rollbackLastUser(), "回滚本身应当成功");
        original.close("exit");

        Transcript resumed = store.resume(original.meta().id(), "m");
        assertEquals(0, resumed.messageCount(),
                "回滚掉的提问不该在恢复后复活 —— 那会让模型看到一条没有回复的孤零零的提问");
        resumed.close("exit");
    }

    /** 恢复会自动换一个新会话文件，并把来源记在元数据里 */
    @Test
    void resumeStartsANewFileLinkedToItsSource() throws IOException {
        SessionStore store = SessionStore.at(tempDir.resolve("projects"), tempDir.resolve("work"));

        Transcript original = store.create("m");
        original.onAppend(ChatMessage.user("原始会话"));
        original.close("exit");

        Transcript resumed = store.resume(original.meta().id(), "m");
        assertNotEquals(original.file(), resumed.file());
        assertEquals(original.meta().id(), resumed.meta().resumedFrom());
        resumed.close("exit");

        assertEquals(2, store.list().size(), "两个会话文件都在");
    }

    // ------------------------------------------------------------------
    // 测试替身
    // ------------------------------------------------------------------

    private Transcript newTranscript() throws IOException {
        return Transcript.open(tempDir.resolve("s.jsonl"),
                SessionMeta.create("s", "test-model", tempDir), List.of());
    }

    private static ToolRegistry registry(PermissionMode mode, Tool... tools) {
        ToolRegistry registry = new ToolRegistry(
                new DefaultPermissionManager(mode, new Workspace(Path.of(""))));
        for (Tool tool : tools) {
            registry.register(tool);
        }
        return registry;
    }

    /** 只读的测试工具 */
    private static final class EchoTool implements Tool {
        private final boolean readOnly;
        private int callCount;

        EchoTool() {
            this(true);
        }

        EchoTool(boolean readOnly) {
            this.readOnly = readOnly;
        }

        @Override
        public String name() {
            return "echo";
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
            return readOnly;
        }

        @Override
        public ToolResult execute(Map<String, Object> arguments) {
            callCount++;
            return ToolResult.ok("result-" + callCount);
        }
    }

    /** 脚本化的假 Provider：按顺序吐出预设的响应，用完还调就报错 */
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
                throw new IllegalStateException("脚本用完了 —— 循环比预期多调了一次模型");
            }
            return script.removeFirst();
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

    private static ChatResponse text(String content) {
        return new ChatResponse(content, "stop", ChatResponse.Usage.EMPTY, List.of());
    }

    private static ChatResponse toolCall(String id, String name, String arguments) {
        return new ChatResponse(null, "tool_calls", ChatResponse.Usage.EMPTY,
                List.of(new ToolCall(id, name, arguments)));
    }

    private static AgentListener silentListener() {
        return new AgentListener() {
            @Override
            public void onRoundStart(int round, int maxRounds) {
            }

            @Override
            public void onRoundEnd() {
            }

            @Override
            public void onTextDelta(String delta) {
            }

            @Override
            public void onToolCall(ToolCall call) {
            }

            @Override
            public void onToolResult(ToolResult result) {
            }

            @Override
            public void onWarning(String message) {
            }
        };
    }
}
