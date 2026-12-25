package com.clicoding.hook;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hook 调度台的测试。
 *
 * <p>重点是<b>失败方向</b>（PreToolUse 故障→拦、其余故障→放）——
 * 这是整个 hook 系统最重要的一处判断，也是最容易在重构中被改错的一处。
 * 用假 Hook（返回值可控）测调度逻辑，{@code CommandHook} 的真实进程行为另有测试。
 */
class HookRunnerTest {

    /** 可编程的假 hook：预设决策、记录被调用过几次 */
    private static final class FakeHook implements Hook {
        private final HookEvent event;
        private final String toolPattern;
        private final List<HookDecision> decisions = new ArrayList<>();
        int calls;

        FakeHook(HookEvent event, HookDecision... decisions) {
            this(event, null, decisions);
        }

        FakeHook(HookEvent event, String toolPattern, HookDecision... decisions) {
            this.event = event;
            this.toolPattern = toolPattern;
            this.decisions.addAll(List.of(decisions));
        }

        @Override
        public HookEvent event() {
            return event;
        }

        @Override
        public boolean matches(HookContext context) {
            return toolPattern == null || toolPattern.equals(context.toolName());
        }

        @Override
        public HookDecision run(HookContext context) {
            calls++;
            // 预设决策用完就重复最后一个（多数测试只给一个）
            return decisions.isEmpty() ? HookDecision.allow()
                    : decisions.get(Math.min(calls - 1, decisions.size() - 1));
        }
    }

    /** 抛异常的假 hook —— 模拟"实现类违约"（说好不抛却抛了） */
    private static final class ThrowingHook implements Hook {
        @Override
        public HookEvent event() {
            return HookEvent.PRE_TOOL_USE;
        }

        @Override
        public boolean matches(HookContext context) {
            return true;
        }

        @Override
        public HookDecision run(HookContext context) {
            throw new IllegalStateException("boom");
        }
    }

    @Test
    @DisplayName("事件过滤：只有同事件的 hook 会被跑")
    void filtersByEvent() {
        FakeHook pre = new FakeHook(HookEvent.PRE_TOOL_USE, HookDecision.allow());
        FakeHook post = new FakeHook(HookEvent.POST_TOOL_USE, HookDecision.allow());
        HookRunner runner = new HookRunner(List.of(pre, post));

        runner.run(HookContext.beforeTool("bash", Map.of()));

        assertEquals(1, pre.calls);
        assertEquals(0, post.calls);
    }

    @Test
    @DisplayName("matcher 过滤：工具名对不上的 hook 不跑")
    void filtersByMatcher() {
        FakeHook forBash = new FakeHook(HookEvent.PRE_TOOL_USE, "bash", HookDecision.allow());
        FakeHook forWrite = new FakeHook(HookEvent.PRE_TOOL_USE, "write_file", HookDecision.allow());
        HookRunner runner = new HookRunner(List.of(forBash, forWrite));

        runner.run(HookContext.beforeTool("bash", Map.of()));

        assertEquals(1, forBash.calls);
        assertEquals(0, forWrite.calls);
    }

    @Test
    @DisplayName("block 短路：第一个说不行之后，后面的 hook 不再跑")
    void blockShortCircuits() {
        FakeHook blocker = new FakeHook(HookEvent.PRE_TOOL_USE, HookDecision.block("禁止动这个文件"));
        FakeHook after = new FakeHook(HookEvent.PRE_TOOL_USE, HookDecision.allow());
        HookRunner runner = new HookRunner(List.of(blocker, after));

        HookDecision result = runner.run(HookContext.beforeTool("write_file", Map.of()));

        assertFalse(result.allowed());
        assertTrue(result.reason().contains("禁止动这个文件"), result.reason());
        assertEquals(1, blocker.calls);
        assertEquals(0, after.calls); // 短路的关键断言
    }

    @Test
    @DisplayName("多个 hook 的附注汇总成一条 note")
    void aggregatesNotes() {
        FakeHook a = new FakeHook(HookEvent.POST_TOOL_USE, HookDecision.allowWithNote("跑了格式化"));
        FakeHook b = new FakeHook(HookEvent.POST_TOOL_USE, HookDecision.allowWithNote("跑了测试"));
        HookRunner runner = new HookRunner(List.of(a, b));

        HookDecision result = runner.run(
                HookContext.afterTool("write_file", Map.of(), "ok"));

        assertTrue(result.allowed());
        assertTrue(result.note().contains("跑了格式化"), result.note());
        assertTrue(result.note().contains("跑了测试"), result.note());
    }

    @Test
    @DisplayName("【失败方向】PreToolUse 故障 = 拦截（fail-closed）")
    void preToolUseFaultBlocks() {
        HookRunner runner = new HookRunner(List.of(
                new FakeHook(HookEvent.PRE_TOOL_USE, HookDecision.fault("脚本崩了"))));

        HookDecision result = runner.run(HookContext.beforeTool("bash", Map.of()));

        assertFalse(result.allowed(), "把关人病了不等于把关人撤了");
        assertTrue(result.reason().contains("脚本崩了"), result.reason());
        assertTrue(result.reason().contains("拒绝放行"), result.reason());
    }

    @Test
    @DisplayName("【失败方向】PostToolUse / UserPromptSubmit 故障 = 放行 + 警告（fail-open）")
    void notificationFaultAllows() {
        HookRunner post = new HookRunner(List.of(
                new FakeHook(HookEvent.POST_TOOL_USE, HookDecision.fault("通知脚本超时"))));
        HookDecision postResult = post.run(
                HookContext.afterTool("write_file", Map.of(), "ok"));
        assertTrue(postResult.allowed(), "工具事实已发生，拦也拦不回");
        assertTrue(postResult.note().contains("通知脚本超时"), String.valueOf(postResult.note()));

        HookRunner prompt = new HookRunner(List.of(
                new FakeHook(HookEvent.USER_PROMPT_SUBMIT, HookDecision.fault("拼写检查挂了"))));
        HookDecision promptResult = prompt.run(HookContext.beforePrompt("你好"));
        assertTrue(promptResult.allowed(), "输入侧的增强类故障不该挡住用户的正常工作");
    }

    @Test
    @DisplayName("故障但按事件语义放行后，后面的 hook 继续跑")
    void continuesAfterFailOpenFault() {
        FakeHook broken = new FakeHook(HookEvent.POST_TOOL_USE, HookDecision.fault("坏了"));
        FakeHook healthy = new FakeHook(HookEvent.POST_TOOL_USE, HookDecision.allowWithNote("正常"));
        HookRunner runner = new HookRunner(List.of(broken, healthy));

        HookDecision result = runner.run(HookContext.afterTool("bash", Map.of(), "ok"));

        assertTrue(result.allowed());
        assertEquals(1, healthy.calls, "fail-open 的故障不该中断整条链");
        assertTrue(result.note().contains("正常"), result.note());
        assertTrue(result.note().contains("坏了"), result.note()); // 故障降级成附注，不能静默
    }

    @Test
    @DisplayName("实现类抛异常 / 返回 null 都按故障处理 —— 调度层不信任任何实现")
    void treatsExceptionAndNullAsFault() {
        HookRunner throwing = new HookRunner(List.of(new ThrowingHook()));
        HookDecision fromException = throwing.run(HookContext.beforeTool("bash", Map.of()));
        assertFalse(fromException.allowed(), "PreToolUse 的异常要 fail-closed");
        assertTrue(fromException.reason().contains("boom"), fromException.reason());

        HookDecision fromNull = new HookRunner(List.of(new Hook() {
            @Override
            public HookEvent event() {
                return HookEvent.PRE_TOOL_USE;
            }

            @Override
            public boolean matches(HookContext context) {
                return true;
            }

            @Override
            public HookDecision run(HookContext context) {
                return null;
            }
        })).run(HookContext.beforeTool("bash", Map.of()));
        assertFalse(fromNull.allowed());
        assertTrue(fromNull.reason().contains("null"), fromNull.reason());
    }

    @Test
    @DisplayName("一个 hook 都没有时直接放行（HookRunner.NONE 的语义）")
    void emptyRunnerAllows() {
        HookDecision result = HookRunner.NONE.run(HookContext.beforeTool("bash", Map.of()));
        assertTrue(result.allowed());
        assertFalse(result.fault());
    }

    @Test
    @DisplayName("返回值里 fault 永远是 false —— 三态在调度台内部消化完")
    void neverLeaksFaultToCallers() {
        HookRunner runner = new HookRunner(List.of(
                new FakeHook(HookEvent.POST_TOOL_USE, HookDecision.fault("x"))));
        HookDecision result = runner.run(HookContext.afterTool("bash", Map.of(), "ok"));
        assertFalse(result.fault(), "调用方只需要理解允许/拦截两态");
    }

    @Test
    @DisplayName("并发触发时 hook 被串行化 —— 用户脚本不承诺线程安全")
    void serializesConcurrentRuns() throws Exception {
        AtomicBoolean inFlight = new AtomicBoolean(false);
        AtomicBoolean overlapped = new AtomicBoolean(false);
        Hook slow = new Hook() {
            @Override
            public HookEvent event() {
                return HookEvent.POST_TOOL_USE;
            }

            @Override
            public boolean matches(HookContext context) {
                return true;
            }

            @Override
            public HookDecision run(HookContext context) {
                if (!inFlight.compareAndSet(false, true)) {
                    overlapped.set(true);
                }
                try {
                    Thread.sleep(30);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                inFlight.set(false);
                return HookDecision.allow();
            }
        };
        HookRunner runner = new HookRunner(List.of(slow));

        Thread t1 = Thread.ofVirtual().start(() ->
                runner.run(HookContext.afterTool("a", Map.of(), "1")));
        Thread t2 = Thread.ofVirtual().start(() ->
                runner.run(HookContext.afterTool("b", Map.of(), "2")));
        t1.join();
        t2.join();

        assertFalse(overlapped.get(), "两个 hook 调用不该在时间上重叠");
    }
}
