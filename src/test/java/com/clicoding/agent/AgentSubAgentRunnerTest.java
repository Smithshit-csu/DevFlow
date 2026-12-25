package com.clicoding.agent;

import com.clicoding.hook.HookRunner;
import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.ChatResponse;
import com.clicoding.llm.LlmProvider;
import com.clicoding.llm.Role;
import com.clicoding.llm.ToolCall;
import com.clicoding.llm.ToolDefinition;
import com.clicoding.tool.DefaultPermissionManager;
import com.clicoding.tool.JsonSchema;
import com.clicoding.tool.PermissionMode;
import com.clicoding.tool.SubAgentRunner;
import com.clicoding.tool.Tool;
import com.clicoding.tool.ToolResult;
import com.clicoding.tool.Workspace;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 子 Agent 执行器的测试（Day 13）。
 *
 * <p>和 {@code AgentLoopTest} 一样用脚本化的假 Provider ——
 * 一个子 Agent 跑起来要经过"建会话、建工具表、跑循环、拼报告"四步，
 * 而其中唯一需要外部世界的是模型调用。<b>把它换成脚本，整条链路就成了
 * 一次纯内存运算</b>，可以反复跑、断言每一步的中间状态。
 *
 * <p>这里最该盯住的两件事：
 * <ol>
 *   <li><b>上下文隔离</b> —— 子 Agent 的第一条消息必须只有任务说明，
 *       不能夹带主对话的任何东西。这条一旦破了，子 Agent 的全部价值
 *       （把探索挡在主线之外）就没了</li>
 *   <li><b>失败要说出来</b> —— 没跑完的子 Agent 必须在自己那份报告里
 *       承认没跑完，否则主 Agent 会把半截探索当成完整结论</li>
 * </ol>
 */
class AgentSubAgentRunnerTest {

    private static final int WINDOW = 64_000;

    @Test
    @DisplayName("正常跑完时，报告就是模型的最终回答")
    void returnsFinalAnswerAsReport() {
        ScriptedProvider provider = new ScriptedProvider()
                .enqueue(text("结论：一共有 7 处 TODO，集中在 tools 目录。"));

        SubAgentRunner.Report report = run(provider, List.of(fake("grep", true)), "找出所有 TODO");

        assertTrue(report.success());
        assertEquals("结论：一共有 7 处 TODO，集中在 tools 目录。", report.text());
        assertEquals(1, report.rounds());
        assertTrue(report.elapsedMillis() >= 0);
    }

    /**
     * <b>本类最重要的一条。</b>
     *
     * <p>它钉住的是子 Agent 存在的理由：主对话的那些消息
     * （用户问了什么、前面读了哪些文件、上一步的结论）
     * <b>一条都不能出现在子 Agent 的上下文里</b>。
     */
    @Test
    @DisplayName("子 Agent 看不到主对话 —— 它的上下文只有 system + 任务说明")
    void doesNotSeeParentConversation() {
        ScriptedProvider provider = new ScriptedProvider().enqueue(text("查完了"));

        run(provider, List.of(fake("grep", true)), "只查 tools 目录");

        List<ChatMessage> firstRequest = provider.requestAt(0);
        assertEquals(2, firstRequest.size(),
                "应当只有 system 和一条 user，实际：" + describe(firstRequest));
        assertEquals(Role.SYSTEM, firstRequest.get(0).role());
        assertEquals(Role.USER, firstRequest.get(1).role());
        assertEquals("只查 tools 目录", firstRequest.get(1).content(),
                "那条 user 必须是原样的任务说明 —— 不能有任何额外包装");
    }

    @Test
    @DisplayName("子 Agent 的系统提示词说的是子 Agent 的规矩，不是主 Agent 的")
    void usesSubAgentSystemPrompt() {
        ScriptedProvider provider = new ScriptedProvider().enqueue(text("查完了"));

        run(provider, List.of(fake("grep", true)), "查点东西");

        String system = provider.requestAt(0).get(0).content();
        // 三条约束各自对应一种真实会发生的失效：
        // 不知道背景 → 答非所问；试图提问 → 卡死；报告写成聊天 → 浪费主上下文
        assertTrue(system.contains("子 Agent"), system);
        assertTrue(system.contains("看不到主对话") || system.contains("看不到主对话的历史"),
                "必须写明它看不到历史：" + system);
        assertTrue(system.contains("无法与用户交互"), "必须写明它不能提问：" + system);
        // 只读子集时，还要明确告诉它"不能改，要改就写进报告"
        assertTrue(system.contains("只能查看"), "只读模式要写明边界：" + system);
    }

    @Test
    @DisplayName("全功能子 Agent 的提示词里没有只读那段")
    void fullModePromptOmitsReadOnlyNote() {
        ScriptedProvider provider = new ScriptedProvider().enqueue(text("改完了"));

        run(provider, List.of(fake("grep", true), fake("write_file", false)), "改点东西");

        String system = provider.requestAt(0).get(0).content();
        assertFalse(system.contains("只能查看"),
                "给了写工具还说'你不能修改'，就是自相矛盾的提示词：" + system);
    }

    @Test
    @DisplayName("工具调用次数与轮数被如实统计 —— 用户靠它判断结论可信度")
    void countsRoundsAndToolCalls() {
        ScriptedProvider provider = new ScriptedProvider()
                .enqueue(toolCall("c1", "grep", "{}"))
                .enqueue(toolCall("c2", "grep", "{}"))
                .enqueue(text("查完了"));

        SubAgentRunner.Report report = run(provider, List.of(fake("grep", true)), "查两轮");

        assertEquals(3, report.rounds(), "三次模型调用对应三轮");
        assertEquals(2, report.toolCalls(), "两次工具调用要如实计数");
        assertTrue(report.summary().contains("3 轮"), report.summary());
    }

    /**
     * <b>没跑完必须写在报告里。</b>
     *
     * <p>子 Agent 被"重复调用检测"拦停时，它前面的发现是真的、但探索是半截的。
     * 主 Agent 只看到那段文字，如果不告诉它"这是半截"，
     * 它会基于一个残缺的结论继续往下做 —— 而错误会一路传播下去。
     */
    @Test
    @DisplayName("被重复调用检测中断时，报告里明确写出未正常结束")
    void reportsAbnormalTermination() {
        ScriptedProvider provider = new ScriptedProvider();
        for (int i = 0; i < 5; i++) {
            provider.enqueue(toolCall("c" + i, "grep", "{\"q\":\"same\"}"));
        }

        SubAgentRunner.Report report = run(provider, List.of(fake("grep", true)), "卡住的任务");

        assertFalse(report.success());
        assertTrue(report.text().contains("未正常结束"),
                "必须点明没跑完，否则主 Agent 会把半截探索当成完整结论：" + report.text());
        assertTrue(report.text().contains("重复"), report.text());
    }

    /**
     * <b>【第七轮审查】被中断时，报告里必须留着模型已经查到的结论。</b>
     *
     * <p>原先的实现从历史里倒着找"最后一条有内容的 assistant 消息"，
     * 而 {@code AgentLoop} 在每一种非正常结束前都会<b>先补一条合成收尾消息</b>
     * （{@code [达到轮数上限] …}、{@code [循环已中断] …}）——
     * 于是报告正文里<b>只剩下那句停止通告</b>，
     * 子 Agent 前几轮真正查出来的东西一条都带不回来。
     *
     * <p>两个事实一叠加，症状比"没有报告"更糟：主 Agent 被告知
     * "这份报告不完整"，却看不到任何<b>已经查到的</b>内容，
     * 只能把这个任务整个重做一遍。
     */
    @Test
    @DisplayName("【第七轮】被中断时，报告必须包含模型此前说过的话")
    void keepsModelTextWhenInterrupted() {
        ScriptedProvider provider = new ScriptedProvider()
                // 第一轮：模型说了话，然后开始查
                .enqueue(textAndToolCall("我先看看 tool 目录里有哪些工具类", "c0", "grep"))
                // 之后原地打转，触发重复调用检测
                .enqueue(toolCall("c1", "grep", "{\"q\":\"same\"}"))
                .enqueue(toolCall("c2", "grep", "{\"q\":\"same\"}"))
                .enqueue(toolCall("c3", "grep", "{\"q\":\"same\"}"));

        SubAgentRunner.Report report = run(provider, List.of(fake("grep", true)), "卡住的任务");

        assertFalse(report.success());
        assertTrue(report.text().contains("未正常结束"), report.text());
        assertTrue(report.text().contains("我先看看 tool 目录里有哪些工具类"),
                "已经查到的内容必须留在报告里 —— 否则主 Agent 只能整个重做：" + report.text());
    }

    @Test
    @DisplayName("达到轮数上限时同样标明未完成")
    void reportsMaxRounds() {
        ScriptedProvider provider = new ScriptedProvider();
        for (int i = 0; i < 10; i++) {
            // 参数各不相同，避开重复调用检测，只触发轮数上限
            provider.enqueue(toolCall("c" + i, "grep", "{\"q\":\"" + i + "\"}"));
        }

        SubAgentRunner.Report report = run(provider, List.of(fake("grep", true)), "永远查不完", 2);

        assertFalse(report.success());
        assertTrue(report.text().contains("未正常结束"), report.text());
        assertTrue(report.text().contains("轮数上限"), report.text());
    }

    @Test
    @DisplayName("模型调用失败时返回失败报告，而不是抛异常")
    void turnsModelFailureIntoFailedReport() {
        // 脚本为空 —— ScriptedProvider 会抛 IllegalStateException
        ScriptedProvider provider = new ScriptedProvider();

        SubAgentRunner.Report report = run(provider, List.of(fake("grep", true)), "查点东西");

        assertFalse(report.success());
        assertTrue(report.text().contains("子 Agent 执行失败"), report.text());
        // 失败信息要能指导下一步，而不是只说"失败了"
        assertTrue(report.text().contains("更具体"), report.text());
    }

    // ------------------------------------------------------------------
    // 进度（第六轮审查 R6-P3-3）
    // ------------------------------------------------------------------

    /**
     * <b>它守的是"用户知道它还在动"。</b>
     *
     * <p>子 Agent 的过程不显示在终端上（并发时会交错），代价是长任务里
     * 用户面对一段完全静止的等待 —— 而静止会被理解成卡死，
     * 下一步动作通常是 Ctrl+C。
     *
     * <p>这条测试不用等 5 秒，也不需要任何测试专用的钩子 ——
     * 因为规则本身是"从第二轮起"，用一个三轮的假子 Agent 就能走完。
     * <b>一个需要等 5 秒才能证明的规则，会在几个月后被人删掉。</b>
     */
    @Test
    @DisplayName("【R6-P3-3】子 Agent 从第二轮起报进度")
    void reportsProgressFromSecondRound() {
        ScriptedProvider provider = new ScriptedProvider()
                .enqueue(toolCall("c1", "grep", "{}"))
                .enqueue(toolCall("c2", "grep", "{}"))
                .enqueue(text("查完了"));

        List<String> reports = new ArrayList<>();
        SubAgentProgress progress = (label, rounds, toolCalls, elapsed) ->
                reports.add(label + " / " + rounds + " 轮 / " + toolCalls + " 次调用");

        run(provider, List.of(fake("grep", true)), "查点东西", 8,
                SubAgentRecorder.NONE, progress);

        // 标签用的是 Request.description（不是 prompt）——
        // 那是给人扫一眼的短标签，同样会出现在 task 的调用行和完成附注里，
        // 三处保持一致，用户才能把它们对上号
        assertEquals(List.of(
                "测试任务 / 2 轮 / 1 次调用",
                "测试任务 / 3 轮 / 2 次调用"
        ), reports, "三轮的子 Agent 应当报两次（第 2、3 轮）");
    }

    @Test
    @DisplayName("【R6-P3-3】一轮就答完的子 Agent 一行都不报 —— 那不是进展，是噪音")
    void staysQuietForFastSubAgent() {
        ScriptedProvider provider = new ScriptedProvider().enqueue(text("直接答完了"));

        List<String> reports = new ArrayList<>();
        run(provider, List.of(fake("grep", true)), "简单问题", 8,
                SubAgentRecorder.NONE, (label, r, t, e) -> reports.add(label));

        assertTrue(reports.isEmpty(),
                "常见的快路径不该被进度行打扰，实际报了：" + reports);
    }

    // ------------------------------------------------------------------
    // 记录
    // ------------------------------------------------------------------

    @Test
    @DisplayName("开了记录器时，子 Agent 的每条消息都进了记录")
    void writesMessagesToRecorder() {
        ScriptedProvider provider = new ScriptedProvider()
                .enqueue(toolCall("c1", "grep", "{}"))
                .enqueue(text("查完了"));

        FakeRecorder recorder = new FakeRecorder();
        SubAgentRunner.Report report = run(provider, List.of(fake("grep", true)), "查点东西",
                8, recorder);

        assertTrue(report.success());
        assertNotNull(report.recordLocation(), "报告里要带上记录位置");
        // 【4 条而不是 5 条 —— system 不在里面】
        // 这不是遗漏，而是 Day 10 立下的规矩：Conversation 构造时
        // 刻意不把 system 消息通知给出口（它是"程序设定"，不是"对话内容"）。
        // 主 transcript 因此能"恢复时用当前的提示词"，
        // 而子 Agent 的记录沿用了同一条规则。
        //
        // 代价是：翻记录时看不到子 Agent 当时的系统提示词。
        // 这个代价可以接受 —— 它是 SubAgentPrompt 按工具集推导出来的，
        // 没有任何会话相关的信息，重放同样的工具集就能还原
        assertEquals(4, recorder.messages.size(),
                "user + assistant(tool_calls) + tool + assistant(回答)：" + recorder.messages);
        assertEquals("查点东西", recorder.messages.get(0).content());
        assertEquals(1, recorder.closeCount, "记录必须被收尾");
    }

    @Test
    @DisplayName("记录器返回 null 时子 Agent 照跑 —— 记录是附加能力")
    void runsFineWithoutRecorder() {
        ScriptedProvider provider = new ScriptedProvider().enqueue(text("查完了"));

        // FakeRecorder.NONE 语义：open 返回 null
        SubAgentRunner.Report report = run(provider, List.of(fake("grep", true)), "查点东西",
                8, label -> null);

        assertTrue(report.success(), "没有记录不该影响任务本身");
        assertEquals("查完了", report.text());
    }

    @Test
    @DisplayName("失败路径也要收尾记录 —— 否则文件里永远缺一条结束标记")
    void closesRecorderEvenOnFailure() {
        ScriptedProvider provider = new ScriptedProvider();
        FakeRecorder recorder = new FakeRecorder();

        run(provider, List.of(fake("grep", true)), "查点东西", 8, recorder);

        assertEquals(1, recorder.closeCount, "异常路径的 finally 也必须关掉记录");
    }

    // ------------------------------------------------------------------
    // 测试替身
    // ------------------------------------------------------------------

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
                throw new IllegalStateException("脚本已用完");
            }
            return script.removeFirst();
        }

        List<ChatMessage> requestAt(int index) {
            return requests.get(index);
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

    /** 记录器替身：把消息收进内存，并数一数 close 被调了几次 */
    private static final class FakeRecorder implements SubAgentRecorder {

        private final List<ChatMessage> messages = new ArrayList<>();
        private int closeCount;

        @Override
        public Recorder open(String label) {
            return new Recorder() {
                @Override
                public void onAppend(ChatMessage message) {
                    messages.add(message);
                }

                @Override
                public String location() {
                    return "/fake/sub/1.jsonl";
                }

                @Override
                public void close(String reason) {
                    closeCount++;
                }
            };
        }
    }

    private static final class FakeTool implements Tool {

        private final String name;
        private final boolean readOnly;

        FakeTool(String name, boolean readOnly) {
            this.name = name;
            this.readOnly = readOnly;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return "测试用";
        }

        @Override
        public Map<String, Object> parameterSchema() {
            return JsonSchema.object().build();
        }

        @Override
        public boolean isReadOnly() {
            return readOnly;
        }

        @Override
        public ToolResult execute(Map<String, Object> arguments) {
            return ToolResult.ok("fake-result");
        }
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static SubAgentRunner.Report run(LlmProvider provider, List<Tool> tools, String prompt) {
        return run(provider, tools, prompt, 8, SubAgentRecorder.NONE);
    }

    private static SubAgentRunner.Report run(LlmProvider provider, List<Tool> tools, String prompt,
                                             int maxRounds) {
        return run(provider, tools, prompt, maxRounds, SubAgentRecorder.NONE);
    }

    private static SubAgentRunner.Report run(LlmProvider provider, List<Tool> tools, String prompt,
                                             int maxRounds, SubAgentRecorder recorder) {
        return run(provider, tools, prompt, maxRounds, recorder, SubAgentProgress.NONE);
    }

    private static SubAgentRunner.Report run(LlmProvider provider, List<Tool> tools, String prompt,
                                             int maxRounds, SubAgentRecorder recorder,
                                             SubAgentProgress progress) {
        Workspace workspace = Workspace.currentDirectory();
        AgentSubAgentRunner runner = new AgentSubAgentRunner(
                provider,
                // AUTO 模式：这些测试关注的是子 Agent 的组装与报告，
                // 权限行为另有专门的测试类
                new DefaultPermissionManager(PermissionMode.AUTO, workspace),
                new RuleBasedCompressor(),
                Path.of("."),
                WINDOW,
                recorder,
                HookRunner.NONE,
                progress);
        return runner.run(new SubAgentRunner.Request("测试任务", prompt, tools, maxRounds));
    }

    private static Tool fake(String name, boolean readOnly) {
        return new FakeTool(name, readOnly);
    }

    private static ChatResponse text(String content) {
        return new ChatResponse(content, "stop", ChatResponse.Usage.EMPTY, List.of());
    }

    private static ChatResponse toolCall(String id, String name, String arguments) {
        return new ChatResponse(null, "tool_calls", ChatResponse.Usage.EMPTY,
                List.of(new ToolCall(id, name, arguments)));
    }

    /** "边说边调工具" —— 模型先说了句话，再发起调用 */
    private static ChatResponse textAndToolCall(String text, String id, String name) {
        return new ChatResponse(text, "tool_calls", ChatResponse.Usage.EMPTY,
                List.of(new ToolCall(id, name, "{}")));
    }

    private static String describe(List<ChatMessage> messages) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : messages) {
            sb.append(m.role()).append(' ');
        }
        return sb.toString();
    }
}
