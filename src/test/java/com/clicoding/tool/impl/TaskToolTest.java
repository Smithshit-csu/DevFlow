package com.clicoding.tool.impl;

import com.clicoding.agent.AgentListener;
import com.clicoding.agent.ToolRunner;
import com.clicoding.llm.ToolCall;
import com.clicoding.tool.DefaultPermissionManager;
import com.clicoding.tool.JsonSchema;
import com.clicoding.tool.PermissionMode;
import com.clicoding.tool.SubAgentRunner;
import com.clicoding.tool.Tool;
import com.clicoding.tool.ToolRegistry;
import com.clicoding.tool.ToolResult;
import com.clicoding.tool.Workspace;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task 工具自身的职责测试（Day 13）。
 *
 * <p><b>这里刻意不跑真正的 Agent 循环</b> —— 塞一个假的 {@link SubAgentRunner}，
 * 只验证这个工具自己该负责的四件事：
 * <ol>
 *   <li>参数校验与默认值</li>
 *   <li><b>给子 Agent 挑哪些工具</b>（只读 / 全功能 / 排除自己）</li>
 *   <li>把报告拼成什么样的 ToolResult</li>
 *   <li>失败时给出可操作的指引</li>
 * </ol>
 * 至于"循环跑起来对不对"，那是 {@code AgentSubAgentRunner} 的测试要管的。
 *
 * <p>这正是 {@link SubAgentRunner} 这层接口换来的东西：把一个需要
 * 网络 + 文件系统 + 完整循环的测试，变成了一次纯内存的调用。
 */
class TaskToolTest {

    @Test
    @DisplayName("默认模式是只读 —— 子 Agent 拿不到任何写工具")
    void defaultsToReadOnlySubset() throws Exception {
        FakeRunner runner = new FakeRunner();
        TaskTool tool = new TaskTool(runner);
        tool.setToolSource(() -> List.of(
                fake("read_file", true), fake("grep", true),
                fake("write_file", false), fake("bash", false)));

        ToolResult result = tool.execute(Map.of("prompt", "找出所有 TODO"));

        assertTrue(result.success());
        assertEquals(List.of("read_file", "grep"), toolNames(runner.lastRequest),
                "默认只读：写工具必须一个都不给");
    }

    @Test
    @DisplayName("mode=full 时给全部工具")
    void fullModeGrantsEverything() throws Exception {
        FakeRunner runner = new FakeRunner();
        TaskTool tool = new TaskTool(runner);
        tool.setToolSource(() -> List.of(
                fake("read_file", true), fake("write_file", false)));

        tool.execute(Map.of("prompt", "改掉这个 bug", "mode", "full"));

        assertEquals(List.of("read_file", "write_file"), toolNames(runner.lastRequest));
    }

    /**
     * <b>禁止递归 —— 这条是必须的，不是"防一手"。</b>
     *
     * <p>没有它，一个把自己拆成两半的子 Agent 会无限套娃下去：
     * 每个子 Agent 都能再派两个，指数增长，直到烧完额度或者耗尽内存。
     * 而且<b>这种事故没有任何前兆</b> —— 界面上一片安静，
     * 只有账单在涨。
     */
    @Test
    @DisplayName("子 Agent 的工具集里永远没有 task 自己 —— 禁止递归")
    void neverGrantsItself() throws Exception {
        FakeRunner runner = new FakeRunner();
        TaskTool tool = new TaskTool(runner);
        // 关键：把 task 自己也放进"全部工具"里 —— 这正是 Main 里的真实情形
        tool.setToolSource(() -> List.of(
                fake("read_file", true), fake("write_file", false), tool));

        tool.execute(Map.of("prompt", "随便查点什么", "mode", "full"));

        List<String> names = toolNames(runner.lastRequest);
        assertFalse(names.contains("task"),
                "无论如何都不能把 task 给子 Agent，实际：" + names);
        assertEquals(List.of("read_file", "write_file"), names);
    }

    @Test
    @DisplayName("prompt 为空时给出可操作的指引，而不是一句参数错误")
    void rejectsEmptyPromptWithGuidance() throws Exception {
        TaskTool tool = new TaskTool(new FakeRunner());
        tool.setToolSource(() -> List.of(fake("read_file", true)));

        ToolResult result = tool.execute(Map.of("description", "查点东西"));

        assertFalse(result.success());
        // 关键不是"报错了"，而是"模型读完知道该怎么改"——
        // 它必须明白子 Agent 看不到对话，所以背景要自己写进去
        assertTrue(result.content().contains("看不到"),
                "错误信息应当解释【为什么】必须写 prompt：" + result.content());
    }

    @Test
    @DisplayName("mode 写错时报错并列出可选值")
    void rejectsUnknownMode() throws Exception {
        TaskTool tool = new TaskTool(new FakeRunner());
        tool.setToolSource(() -> List.of(fake("read_file", true)));

        ToolResult result = tool.execute(Map.of("prompt", "查点东西", "mode", "readonly"));

        assertFalse(result.success());
        // "readonly" 少一个连字符 —— 这是真实会发生的拼写。
        // 静默当成默认值就糟了：用户以为给了写权限，实际没有
        assertTrue(result.content().contains("read-only"), result.content());
        assertTrue(result.content().contains("full"), result.content());
    }

    @Test
    @DisplayName("成功时报告进正文，统计进附注 —— 两者不混在一起")
    void putsReportInContentAndStatsInNote() throws Exception {
        FakeRunner runner = new FakeRunner();
        runner.report = new SubAgentRunner.Report(
                true, "结论：一共有 7 处 TODO。", 5, 12, 3200, "/tmp/sub/1.找TODO.jsonl");
        TaskTool tool = new TaskTool(runner);
        tool.setToolSource(() -> List.of(fake("read_file", true)));

        ToolResult result = tool.execute(Map.of("prompt", "找出所有 TODO"));

        assertTrue(result.success());
        assertEquals("结论：一共有 7 处 TODO。", result.content(),
                "正文必须是【原样的报告】—— 它要进模型的历史");
        assertTrue(result.note().contains("5 轮"), result.note());
        assertTrue(result.note().contains("12 次工具调用"), result.note());
        assertTrue(result.note().contains("1.找TODO.jsonl"),
                "附注里要给出过程记录的位置，用户才能事后翻：" + result.note());
    }

    @Test
    @DisplayName("没有记录文件时不显示那一行 —— 而不是显示 null")
    void omitsRecordLineWhenAbsent() throws Exception {
        FakeRunner runner = new FakeRunner();
        runner.report = new SubAgentRunner.Report(true, "结论", 2, 3, 500, null);
        TaskTool tool = new TaskTool(runner);
        tool.setToolSource(() -> List.of(fake("read_file", true)));

        ToolResult result = tool.execute(Map.of("prompt", "查"));

        assertFalse(result.note().contains("null"), result.note());
        assertFalse(result.note().contains("过程记录"), result.note());
    }

    @Test
    @DisplayName("子 Agent 失败时返回失败结果，正文就是错误说明")
    void propagatesFailure() throws Exception {
        FakeRunner runner = new FakeRunner();
        runner.report = SubAgentRunner.Report.failure("模型调用失败：连接超时", 120);
        TaskTool tool = new TaskTool(runner);
        tool.setToolSource(() -> List.of(fake("read_file", true)));

        ToolResult result = tool.execute(Map.of("prompt", "查"));

        assertFalse(result.success());
        assertTrue(result.content().contains("连接超时"), result.content());
    }

    @Test
    @DisplayName("description 缺失时用 prompt 开头兜底，而不是拒绝执行")
    void fallsBackToPromptWhenDescriptionMissing() throws Exception {
        FakeRunner runner = new FakeRunner();
        TaskTool tool = new TaskTool(runner);
        tool.setToolSource(() -> List.of(fake("read_file", true)));

        ToolResult result = tool.execute(Map.of("prompt", "找出所有 TODO 并归纳"));

        assertTrue(result.success(), "为一个展示字段让整次调用失败是本末倒置");
        assertTrue(runner.lastRequest.description().contains("找出所有 TODO"),
                "兜底的描述来自 prompt：" + runner.lastRequest.description());
    }

    @Test
    @DisplayName("工具来源没接上时明确说是程序问题，不让模型白试")
    void reportsWiringProblemExplicitly() throws Exception {
        // 故意不调用 setToolSource —— 模拟 Main 里漏了一行
        TaskTool tool = new TaskTool(new FakeRunner());

        ToolResult result = tool.execute(Map.of("prompt", "查"));

        assertFalse(result.success());
        assertTrue(result.content().contains("程序"),
                "必须点明是装配问题 —— 否则模型会以为是自己参数写错了，"
                        + "然后徒劳地换个说法重试。实际：" + result.content());
    }

    /**
     * <b>第六轮审查 P1 的修复点。</b>
     *
     * <p>无参 {@code isReadOnly()} 只回答"这个工具<b>可能</b>有副作用吗"，
     * 而 {@code task} 的答案取决于 {@code mode}。
     * 回到"恒为 true"会让 {@code task(mode=full)} 被当成只读调用 ——
     * 那正是静默丢改动的入口。
     */
    @Test
    @DisplayName("【第六轮 P1】只读与否取决于 mode —— 带参数的那个版本说了算")
    void isReadOnlyDependsOnMode() {
        TaskTool tool = new TaskTool(new FakeRunner());

        assertTrue(tool.isReadOnly(Map.of("prompt", "查一下")),
                "默认（不写 mode）是只读模式，应当免审批、可并发");

        assertTrue(tool.isReadOnly(Map.of("prompt", "查一下", "mode", "read-only")));
        assertTrue(tool.isReadOnly(Map.of("prompt", "查一下", "mode", "READ-ONLY")),
                "大小写不敏感");

        assertFalse(tool.isReadOnly(Map.of("prompt", "改一下", "mode", "full")),
                "full 模式能改文件 —— 必须被当成有副作用的调用");

        // 无参版本给的是【保守答案】：它答不了"这次"，就答"可能"
        assertFalse(tool.isReadOnly(),
                "无参版本必须保守 —— 恒 true 就是那个 P1");
    }

    /**
     * <b>这条测试复现的是真实的危害场景。</b>
     *
     * <p>模型同一轮发两个 {@code task(mode=full)}（工具描述里明确写着
     * "几件互不相关的小事可以在同一轮里发出多个 task 调用，它们会并行执行"），
     * 两个子 Agent 各自"读→改→写"同一个文件 ——
     * 原子替换保证文件不撕裂，但<b>后写者基于旧内容，先写者那笔
     * 用户已经批准过的修改静默消失</b>，而两条工具结果都报成功。
     *
     * <p>用"同时在场数"来断言，而不是看结果对不对 ——
     * 这种缺陷的症状是"结果都成功，只是少了一笔改动"，
     * 从结果上根本看不出来。
     */
    @Test
    @DisplayName("【第六轮 P1】两个 full 模式 task 绝不能并发 —— 它们会同时改同一个文件")
    void fullModeTasksNeverRunConcurrently() {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();

        TaskTool tool = new TaskTool(trackingRunner(inFlight, maxInFlight));
        tool.setToolSource(() -> List.of(tool, fake("read_file", true)));

        runThrough(registry(tool),
                call("t1", "改 A", "full"),
                call("t2", "改 B", "full"));

        assertEquals(1, maxInFlight.get(),
                "两个 full 子 Agent 同时在场 —— 它们会覆盖彼此的修改");
    }

    @Test
    @DisplayName("只读模式的多个 task 仍然并发 —— 常见路径的性能不能被这次修复拖累")
    void readOnlyTasksStillRunConcurrently() {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();

        TaskTool tool = new TaskTool(trackingRunner(inFlight, maxInFlight));
        tool.setToolSource(() -> List.of(tool, fake("read_file", true)));

        runThrough(registry(tool),
                call("t1", "查 A", "read-only"),
                call("t2", "查 B", "read-only"),
                call("t3", "查 C", null));

        assertTrue(maxInFlight.get() > 1,
                "只读子 Agent 必须仍然并发（这是默认路径，也是 A2 性能的来源），实际峰值 "
                        + maxInFlight.get());
    }

    @Test
    @DisplayName("full 的 task 和它前后的读操作保持顺序 —— 不被并发打乱")
    void fullTaskKeepsSurroundingOrder() {
        List<String> log = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();

        ProbeReadTool reader = new ProbeReadTool("read_it", log, inFlight, maxInFlight);

        TaskTool tool = new TaskTool(request -> {
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            log.add("start:task");
            sleepQuietly(30);
            log.add("end:task");
            inFlight.decrementAndGet();
            return new SubAgentRunner.Report(true, "done", 1, 1, 30, null);
        });
        // 子集必须非空 —— 全空时 TaskTool 会在调用 runner 之前就报"程序装配问题"
        tool.setToolSource(() -> List.of(tool, reader));

        runThrough(registry(tool, reader),
                call("r1", "读一次", null, "read_it"),
                call("t1", "改一次", "full"),
                call("r2", "再读一次", null, "read_it"));

        // 写操作必须夹在两次读之间 —— 这是 ToolRunner 承诺过的不变量，
        // 而 full 的 task 就是一次写操作
        assertEquals(List.of(
                "start:read_it", "end:read_it",
                "start:task", "end:task",
                "start:read_it", "end:read_it"), log);
    }

    @Test
    @DisplayName("describeAction 说清楚要启动什么、什么模式")
    void describesActionForPermissionPrompt() throws Exception {
        TaskTool tool = new TaskTool(new FakeRunner());

        String readOnly = tool.describeAction(Map.of("prompt", "查", "description", "找 TODO"));
        assertTrue(readOnly.contains("找 TODO"), readOnly);
        assertTrue(readOnly.contains("只读") || readOnly.contains("read-only"), readOnly);

        String full = tool.describeAction(
                Map.of("prompt", "改", "description", "重构", "mode", "full"));
        assertTrue(full.contains("full"), full);
    }

    // ------------------------------------------------------------------
    // 调度相关测试的替身与辅助
    // ------------------------------------------------------------------

    /**
     * 会记账的子 Agent runner：记录"同时在场数"，并往共享日志里写 start/end。
     *
     * <p>用它来证明"两个 full 子 Agent 没有同时跑" ——
     * 光看结果对不对是不够的，因为这种缺陷的症状是
     * <b>"两条结果都成功，只是少了一笔改动"</b>。
     */
    private static SubAgentRunner trackingRunner(AtomicInteger inFlight,
                                                 AtomicInteger maxInFlight) {
        return request -> {
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            sleepQuietly(80);
            inFlight.decrementAndGet();
            return new SubAgentRunner.Report(
                    true, "已完成：" + request.description(), 1, 1, 80, null);
        };
    }

    /** 一个只读的探针工具，把自己被调用的事实写进共享日志 */
    private static final class ProbeReadTool implements Tool {

        private final String name;
        private final List<String> log;
        private final AtomicInteger inFlight;
        private final AtomicInteger maxInFlight;

        ProbeReadTool(String name, List<String> log,
                      AtomicInteger inFlight, AtomicInteger maxInFlight) {
            this.name = name;
            this.log = log;
            this.inFlight = inFlight;
            this.maxInFlight = maxInFlight;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return "测试用只读探针";
        }

        @Override
        public Map<String, Object> parameterSchema() {
            return JsonSchema.object().build();
        }

        @Override
        public boolean isReadOnly() {
            return true;
        }

        @Override
        public ToolResult execute(Map<String, Object> arguments) {
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            log.add("start:" + name);
            sleepQuietly(30);
            log.add("end:" + name);
            inFlight.decrementAndGet();
            return ToolResult.ok("ok");
        }
    }

    /** AUTO 模式：这些测试关注调度，权限行为另有专门的测试类 */
    private static ToolRegistry registry(Tool... tools) {
        ToolRegistry registry = new ToolRegistry(new DefaultPermissionManager(
                PermissionMode.AUTO, Workspace.currentDirectory()));
        for (Tool tool : tools) {
            registry.register(tool);
        }
        return registry;
    }

    /** 造一个 task 调用。{@code mode} 为 null 表示不写这个参数（走默认值） */
    private static ToolCall call(String id, String description, String mode) {
        return call(id, description, mode, "task");
    }

    private static ToolCall call(String id, String description, String mode, String toolName) {
        StringBuilder json = new StringBuilder("{\"description\":\"").append(description)
                .append("\",\"prompt\":\"").append(description).append("\"");
        if (mode != null) {
            json.append(",\"mode\":\"").append(mode).append("\"");
        }
        json.append("}");
        return new ToolCall(id, toolName, json.toString());
    }

    private static void runThrough(ToolRegistry registry, ToolCall... calls) {
        new ToolRunner(registry).run(List.of(calls), new AgentListener() {
        });
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------
    // 测试替身
    // ------------------------------------------------------------------

    /** 假的子 Agent runner：不跑循环，只记下收到的请求并回一个预设的报告 */
    private static final class FakeRunner implements SubAgentRunner {

        private Request lastRequest;
        private Report report = new SubAgentRunner.Report(true, "（默认报告）", 1, 1, 10, null);

        @Override
        public Report run(Request request) {
            this.lastRequest = request;
            return report;
        }
    }

    /** 只带名字和只读标记的工具 —— 这两个属性正是 task 挑子集时用到的全部 */
    private static Tool fake(String name, boolean readOnly) {
        return new Tool() {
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
                return ToolResult.ok("ok");
            }
        };
    }

    private static List<String> toolNames(SubAgentRunner.Request request) {
        List<String> names = new ArrayList<>();
        for (Tool tool : request.tools()) {
            names.add(tool.name());
        }
        return names;
    }
}
