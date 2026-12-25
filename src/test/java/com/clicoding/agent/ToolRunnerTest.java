package com.clicoding.agent;

import com.clicoding.llm.ToolCall;
import com.clicoding.tool.DefaultPermissionManager;
import com.clicoding.tool.JsonSchema;
import com.clicoding.tool.PermissionMode;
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
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具执行调度的测试（Day 13）。
 *
 * <p><b>并发代码的测试难点在于"怎么知道它真的并发了"。</b>
 * 一个写成串行的实现会让所有结果断言<b>全部通过</b> —— 顺序对了、
 * 内容对了、什么都是对的，唯一错的是它没有变快。
 * 这种缺陷在功能测试里完全不可见。
 *
 * <p>所以这里的核心手法是<b>栅栏（barrier）</b>：让每个调用在工具里
 * 等其余调用到齐再一起放行。
 * <ul>
 *   <li>真并发 → 大家都到齐，栅栏放行，全部成功</li>
 *   <li>串行 → 第一个等到超时也没有同伴，栅栏破裂，测试失败</li>
 * </ul>
 * 它把"同时在场"这件难以观察的事，变成了一次确定性的等待。
 *
 * <p>另一条主线是<b>顺序</b>：并发跑完之后，结果必须按请求的顺序收回。
 * 这条用"睡不同时长"来验证 —— 先完成的如果先返回，顺序就是错的。
 */
class ToolRunnerTest {

    // ------------------------------------------------------------------
    // 并发：只读调用同时跑
    // ------------------------------------------------------------------

    @Test
    @DisplayName("连续的只读调用会并发执行")
    void runsReadOnlyCallsConcurrently() {
        // 【必须用 CyclicBarrier 而不是 CountDownLatch】
        // 两者长得像但语义相反：CountDownLatch 是"等别人调 countDown"，
        // 而这里需要的是"等 N 方到齐"—— 那正是 CyclicBarrier 的定义。
        // （第一版用错了，结果是三个线程都在等一个永远不会归零的计数器，
        //   测试超时失败 —— 而它报出来的现象（"它们是串行跑的"）
        //   恰好是真的会误导人的那种。）
        CyclicBarrier allArrived = new CyclicBarrier(3);
        ProbeTool reader = new ProbeTool("read_many", true, 0).withBarrier(allArrived);

        ToolRunner runner = new ToolRunner(registry(reader));
        List<ToolRunner.Outcome> outcomes = runner.run(
                List.of(call("c1", "read_many", "1"),
                        call("c2", "read_many", "2"),
                        call("c3", "read_many", "3")),
                new AgentListener() {
                });

        for (ToolRunner.Outcome outcome : outcomes) {
            assertTrue(outcome.result().success(),
                    "三个调用应当同时在场并一起放行。实际：" + outcome.result().content());
        }
        // 【为什么这里能断言确切的 3】因为栅栏保证了因果：
        // 每个线程都是"先记账、再等待"，而三个都在等待就说明三个都记过账了。
        // 这条断言同时也在验证"上限至少是 3"—— 万一有人把 MAX_CONCURRENT 改成 1，
        // 前一条会先失败（超时），这一条会补上第二重保险
        assertEquals(3, reader.maxInFlight.get(),
                "三个调用必须同时在场，否则栅栏不可能放行");
    }

    @Test
    @DisplayName("并发度受上限约束，不会把调用一次性全放出去")
    void capsConcurrency() {
        // 6 个调用、每个睡 150ms。上限是 4 —— 如果实现是无脑全放，
        // 这里会看到 6。断言用区间而不是精确值：精确值依赖线程启动速度，
        // 在负载高的机器上会抖，而区间已经足够守住"上限生效"这件事
        ProbeTool reader = new ProbeTool("read_many", true, 150);

        ToolRunner runner = new ToolRunner(registry(reader));
        runner.run(sixCalls("read_many"), new AgentListener() {
        });

        int peak = reader.maxInFlight.get();
        assertTrue(peak <= ToolRunner.MAX_CONCURRENT,
                "同时在场数不该超过上限 " + ToolRunner.MAX_CONCURRENT + "，实际 " + peak);
        assertTrue(peak >= 3,
                "应当真的并发过（否则这个上限测试毫无意义），实际 " + peak);
    }

    // ------------------------------------------------------------------
    // 顺序：结果按请求顺序收回
    // ------------------------------------------------------------------

    @Test
    @DisplayName("结果顺序与请求顺序一致，即使完成顺序相反")
    void preservesRequestOrderWhenCompletionOrderDiffers() {
        // 第一个调用最慢、最后一个最快 —— 如果实现是"谁先完成谁先返回"，
        // 拿到的顺序就会正好反过来的
        ProbeTool slow = new ProbeTool("slow_read", true, 150);
        ProbeTool fast = new ProbeTool("fast_read", true, 5);

        ToolRunner runner = new ToolRunner(registry(slow, fast));
        List<ToolRunner.Outcome> outcomes = runner.run(
                List.of(call("c1", "slow_read", "first"),
                        call("c2", "fast_read", "second")),
                new AgentListener() {
                });

        assertEquals("c1", outcomes.get(0).call().id());
        assertEquals("c2", outcomes.get(1).call().id());
        assertTrue(outcomes.get(0).result().content().contains("first"));
        assertTrue(outcomes.get(1).result().content().contains("second"));
    }

    // ------------------------------------------------------------------
    // 串行：写操作与它的前后关系
    // ------------------------------------------------------------------

    @Test
    @DisplayName("写操作单独成批，且不被并发")
    void runsWritesSerially() {
        ProbeTool writer = new ProbeTool("write_it", false, 60);

        ToolRunner runner = new ToolRunner(registry(writer));
        runner.run(List.of(call("w1", "write_it", "a"),
                        call("w2", "write_it", "b"),
                        call("w3", "write_it", "c")),
                new AgentListener() {
                });

        assertEquals(1, writer.maxInFlight.get(),
                "写操作之间绝不能并发 —— 先写后写的结果取决于顺序");
    }

    /**
     * <b>这是本类最重要的一条测试。</b>
     *
     * <p>它守的是 {@link ToolRunner} 那个"切连续段"而不是"按类型分组"的决定。
     * 把 {@code 读 → 写 → 读} 错误地调度成 {@code (读,读) → 写}，
     * 会让第二次读看到写之前的内容 —— 而且<b>不会报任何错</b>，
     * 只是结果悄悄不对。
     */
    @Test
    @DisplayName("读 → 写 → 读 时，前后两次读分别落在写的两侧")
    void keepsWritesBetweenTheReadsAroundThem() {
        List<String> log = Collections.synchronizedList(new ArrayList<>());
        ProbeTool reader = new ProbeTool("read_it", true, 20).loggingTo(log);
        ProbeTool writer = new ProbeTool("write_it", false, 20).loggingTo(log);

        ToolRunner runner = new ToolRunner(registry(reader, writer));
        runner.run(List.of(call("r1", "read_it", "before"),
                        call("w1", "write_it", "middle"),
                        call("r2", "read_it", "after")),
                new AgentListener() {
                });

        // 用事件序列断言，而不是时间戳 —— 序列是确定的，时间戳不是
        assertEquals(List.of(
                "start:read_it:before",
                "end:read_it:before",
                "start:write_it:middle",
                "end:write_it:middle",
                "start:read_it:after",
                "end:read_it:after"
        ), log, "写操作必须夹在两次读之间，不能被提前或推后");
    }

    @Test
    @DisplayName("两个只读段被写操作隔开时，分成三批执行")
    void splitsIntoThreeBatchesAroundWrite() {
        List<String> log = Collections.synchronizedList(new ArrayList<>());
        ProbeTool reader = new ProbeTool("read_it", true, 40).loggingTo(log);
        ProbeTool writer = new ProbeTool("write_it", false, 10).loggingTo(log);

        ToolRunner runner = new ToolRunner(registry(reader, writer));
        runner.run(List.of(call("r1", "read_it", "a"),
                        call("r2", "read_it", "b"),
                        call("w1", "write_it", "c"),
                        call("r3", "read_it", "d")),
                new AgentListener() {
                });

        // 前两个读应当并发（它们都在写开始之前结束）
        int writeStart = log.indexOf("start:write_it:c");
        assertTrue(log.indexOf("end:read_it:a") < writeStart, "第一个读应在写之前结束");
        assertTrue(log.indexOf("end:read_it:b") < writeStart, "第二个读也应在写之前结束");
        // 而写之后的读必须在写结束之后
        assertTrue(log.indexOf("start:read_it:d") > log.indexOf("end:write_it:c"),
                "写之后的读必须在写结束之后才开始");
    }

    // ------------------------------------------------------------------
    // 边界情况
    // ------------------------------------------------------------------

    @Test
    @DisplayName("未知工具名单独成批，拿到可读的错误")
    void unknownToolBecomesItsOwnBatch() {
        ProbeTool reader = new ProbeTool("read_it", true, 5);

        ToolRunner runner = new ToolRunner(registry(reader));
        List<ToolRunner.Outcome> outcomes = runner.run(
                List.of(call("c1", "read_it", "a"),
                        call("c2", "no_such_tool", "{}"),
                        call("c3", "read_it", "b")),
                new AgentListener() {
                });

        assertEquals(3, outcomes.size(), "无论成败，结果条数必须和请求一致");
        assertTrue(outcomes.get(1).result().success() == false);
        assertTrue(outcomes.get(1).result().content().contains("不存在"),
                "应当给出可读的错误：" + outcomes.get(1).result().content());
    }

    @Test
    @DisplayName("回调按请求顺序发生，且都在调用线程上")
    void callbacksAreOrderedAndSingleThreaded() {
        ProbeTool reader = new ProbeTool("read_it", true, 30);
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        String caller = Thread.currentThread().getName();

        AgentListener listener = new AgentListener() {
            @Override
            public void onToolCall(ToolCall call) {
                events.add("call:" + call.id() + ":" + Thread.currentThread().getName());
            }

            @Override
            public void onToolResult(ToolResult result) {
                events.add("result:" + Thread.currentThread().getName());
            }
        };

        new ToolRunner(registry(reader)).run(
                List.of(call("c1", "read_it", "a"), call("c2", "read_it", "b")), listener);

        assertEquals(List.of(
                "call:c1:" + caller,
                "call:c2:" + caller,
                "result:" + caller,
                "result:" + caller
        ), events, "回调必须按顺序、在调用线程上发生 —— 否则输出会交错");
    }

    @Test
    @DisplayName("一个工具抛异常不影响同批的其他调用，且结果条数不变")
    void oneFailureDoesNotAffectTheBatch() {
        ProbeTool reader = new ProbeTool("read_it", true, 5);
        ProbeTool bomb = new ProbeTool("boom", true, 5).failing();

        ToolRunner runner = new ToolRunner(registry(reader, bomb));
        List<ToolRunner.Outcome> outcomes = runner.run(
                List.of(call("c1", "read_it", "a"),
                        call("c2", "boom", "b"),
                        call("c3", "read_it", "c")),
                new AgentListener() {
                });

        assertEquals(3, outcomes.size(), "结果条数必须与请求一致 —— 少一条会让下一次请求被拒");
        assertTrue(outcomes.get(0).result().success());
        assertTrue(!outcomes.get(1).result().success(), "抛异常的那个应当是失败结果");
        assertTrue(outcomes.get(2).result().success(), "同批的其他调用不该受影响");
    }

    @Test
    @DisplayName("空调用列表返回空结果")
    void emptyInputYieldsEmptyOutput() {
        ProbeTool reader = new ProbeTool("read_it", true, 0);
        assertTrue(new ToolRunner(registry(reader)).run(List.of(), new AgentListener() {
        }).isEmpty());
    }

    // ------------------------------------------------------------------
    // 测试替身
    // ------------------------------------------------------------------

    /**
     * 探针工具：记录"同时在场数"和开始/结束事件。
     *
     * <p>计数器用原子的而不是普通的 int —— 它被多个线程同时写，
     * 而普通 int 的 {@code ++} 不是原子操作（读-改-写三步）。
     * <b>在并发测试里用非线程安全的记账工具，测出来的东西是不可信的。</b>
     */
    private static final class ProbeTool implements Tool {

        private final String name;
        private final boolean readOnly;
        private final long sleepMillis;
        private final AtomicInteger inFlight = new AtomicInteger();
        private final AtomicInteger maxInFlight = new AtomicInteger();
        private List<String> log = Collections.synchronizedList(new ArrayList<>());

        private CyclicBarrier barrier;
        private boolean failing;

        ProbeTool(String name, boolean readOnly, long sleepMillis) {
            this.name = name;
            this.readOnly = readOnly;
            this.sleepMillis = sleepMillis;
        }

        ProbeTool withBarrier(CyclicBarrier barrier) {
            this.barrier = barrier;
            return this;
        }

        ProbeTool loggingTo(List<String> shared) {
            this.log = shared;
            return this;
        }

        ProbeTool failing() {
            this.failing = true;
            return this;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return "测试用探针工具";
        }

        @Override
        public Map<String, Object> parameterSchema() {
            return JsonSchema.object().string("id", "调用标识").build();
        }

        @Override
        public boolean isReadOnly() {
            return readOnly;
        }

        @Override
        public ToolResult execute(Map<String, Object> arguments) throws Exception {
            String id = String.valueOf(arguments.get("id"));
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            log.add("start:" + name + ":" + id);

            try {
                if (barrier != null) {
                    // 【关键】带超时的等待。串行执行时它会抛 TimeoutException，
                    // 于是测试拿到一个明确的失败，而不是永远挂在那里 ——
                    // 一个会挂死的测试比一个失败的测试糟糕得多，
                    // 它会拖垮整条流水线，还让人以为是被测代码慢
                    try {
                        barrier.await(2, TimeUnit.SECONDS);
                    } catch (TimeoutException | BrokenBarrierException e) {
                        return ToolResult.error("没有等到其他调用 —— 说明它们是串行跑的");
                    }
                }
                if (sleepMillis > 0) {
                    Thread.sleep(sleepMillis);
                }
                if (failing) {
                    throw new IllegalStateException("故意炸的");
                }
                return ToolResult.ok(name + ":" + id);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return ToolResult.error("被中断");
            } finally {
                inFlight.decrementAndGet();
                log.add("end:" + name + ":" + id);
            }
        }
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static ToolRegistry registry(Tool... tools) {
        // AUTO 模式：这些测试关注的是【调度】，权限行为另有专门测试类。
        // 用默认的 ASK 会在没有询问器的测试环境里拒绝一切写操作，
        // 把"写操作的串行性"这个测试目标整个带偏
        ToolRegistry registry = new ToolRegistry(
                new DefaultPermissionManager(PermissionMode.AUTO, Workspace.currentDirectory()));
        for (Tool tool : tools) {
            registry.register(tool);
        }
        return registry;
    }

    private static ToolCall call(String id, String name, String argId) {
        return new ToolCall(id, name, "{\"id\":\"" + argId + "\"}");
    }

    private static List<ToolCall> sixCalls(String name) {
        List<ToolCall> calls = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            calls.add(call("c" + i, name, "v" + i));
        }
        return calls;
    }
}
