package com.clicoding.tool;

import com.clicoding.hook.Hook;
import com.clicoding.hook.HookContext;
import com.clicoding.hook.HookDecision;
import com.clicoding.hook.HookEvent;
import com.clicoding.hook.HookRunner;
import com.clicoding.llm.ToolCall;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * hook 挂进 {@link ToolRegistry} 的集成测试 —— 测的是<b>挂接点</b>，不是 hook 本身。
 *
 * <p>{@code HookRunnerTest} / {@code CommandHookTest} 已经把调度和跨进程协议测过了，
 * 这里回答的是另一个问题：<b>那两个触发点真的接对了吗</b> ——
 * PreToolUse 是不是真的排在权限检查之前、PostToolUse 的拦截是不是真的不改写成败、
 * 被拦下的调用是不是真的没执行。
 *
 * <p>为什么值得单独立一个测试类：手动冒烟（跑一次 REPL 让模型调工具）
 * 依赖 API 余额、网络和模型心情，而挂接点的错误恰恰是<b>静默的</b> ——
 * hook 没被调用和"hook 跑了但放行了"，终端上长得一模一样。
 */
class ToolRegistryHookTest {

    @TempDir
    Path tempDir;

    /** 一个能报告"我被执行过没有"的工具 */
    private static final class FakeTool implements Tool {

        private final String name;
        private final AtomicBoolean executed;
        private final String resultContent;

        FakeTool(String name, AtomicBoolean executed, String resultContent) {
            this.name = name;
            this.executed = executed;
            this.resultContent = resultContent;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return "测试工具";
        }

        @Override
        public Map<String, Object> parameterSchema() {
            return JsonSchema.object().string("path", "路径").build();
        }

        @Override
        public ToolResult execute(Map<String, Object> arguments) {
            executed.set(true);
            return ToolResult.ok(resultContent);
        }
    }

    /** 结果固定的一个 hook（不用外部进程 —— 协议已由 CommandHookTest 覆盖） */
    private static final class FixedHook implements Hook {

        private final HookEvent event;
        private final HookDecision decision;

        FixedHook(HookEvent event, HookDecision decision) {
            this.event = event;
            this.decision = decision;
        }

        @Override
        public HookEvent event() {
            return event;
        }

        @Override
        public boolean matches(HookContext context) {
            return true;
        }

        @Override
        public HookDecision run(HookContext context) {
            return decision;
        }
    }

    /** 权限一律放行的管理器 —— 这组测试里它不是主角，别让它挡路 */
    private static PermissionManager allowAll() {
        return new PermissionManager() {
            @Override
            public PermissionDecision request(Tool tool, String summary,
                                              List<String> paths, Map<String, Object> arguments) {
                return PermissionDecision.allow();
            }
        };
    }

    private ToolRegistry registryWith(Hook hook, AtomicBoolean executed) {
        ToolRegistry registry = new ToolRegistry(allowAll(), new HookRunner(List.of(hook)));
        registry.register(new FakeTool("write", executed, "工具干完了"));
        return registry;
    }

    // ------------------------------------------------------------------
    // PreToolUse
    // ------------------------------------------------------------------

    @Test
    @DisplayName("【核心】PreToolUse 拦截时工具根本不执行 —— 不是『执行了再补一条失败』")
    void preBlockSkipsExecution() {
        AtomicBoolean executed = new AtomicBoolean(false);
        ToolRegistry registry = registryWith(
                new FixedHook(HookEvent.PRE_TOOL_USE,
                        HookDecision.block("禁止动这个文件")), executed);

        ToolResult result = registry.execute(new ToolCall("c1", "write", "{\"path\":\"a.txt\"}"));

        assertFalse(result.success(), "被 hook 拦下要返回失败");
        // ★ 这条才是重点：副作用压根没发生。和 PermissionTest 同一个手法 ——
        // 一个写成"先执行再看 hook"的实现，在功能断言上也能糊弄过去
        assertFalse(executed.get(), "被 PreToolUse 拦下的调用绝不能真的执行");
        assertTrue(result.content().contains("禁止动这个文件"), result.content());
        assertTrue(result.content().contains("PreToolUse"), result.content());
    }

    @Test
    @DisplayName("【失败方向】PreToolUse 的 hook 自身故障 = 拦截（fail-closed）")
    void preFaultBlocks() {
        AtomicBoolean executed = new AtomicBoolean(false);
        // 故障走 HookRunner 的裁定路径（CommandHook 返回 fault 同理）
        ToolRegistry registry = registryWith(new Hook() {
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
                return HookDecision.fault("脚本崩了");
            }
        }, executed);

        ToolResult result = registry.execute(new ToolCall("c1", "write", "{\"path\":\"a.txt\"}"));

        assertFalse(result.success(), "把关人病了不等于把关人撤了");
        assertFalse(executed.get(), "故障时绝不能放行");
    }

    @Test
    @DisplayName("PreToolUse 排在权限检查之前 —— hook 挡住就不用再弹审批")
    void preHookRunsBeforePermissionPrompt() {
        AtomicInteger promptCount = new AtomicInteger();
        DefaultPermissionManager asking = new DefaultPermissionManager(
                PermissionMode.ASK, new Workspace(tempDir), (tool, summary) -> {
                    promptCount.incrementAndGet();
                    return PermissionPrompter.Answer.DENY;
                });

        ToolRegistry registry = new ToolRegistry(asking, new HookRunner(List.of(
                new FixedHook(HookEvent.PRE_TOOL_USE, HookDecision.block("hook 先挡")))));
        registry.register(new FakeTool("write", new AtomicBoolean(false), "ok"));

        registry.execute(new ToolCall("c1", "write", "{\"path\":\"a.txt\"}"));

        // 顺序反了（先权限后 hook）的话这里会是 1 ——
        // 用户会先被弹窗打扰一次，然后才知道自己的 hook 能挡
        assertEquals(0, promptCount.get(), "hook 先挡住就不该再打扰用户审批");
    }

    @Test
    @DisplayName("PreToolUse 放行时工具照常执行")
    void preAllowRunsTool() {
        AtomicBoolean executed = new AtomicBoolean(false);
        ToolRegistry registry = registryWith(
                new FixedHook(HookEvent.PRE_TOOL_USE, HookDecision.allowWithNote("已检查")),
                executed);

        ToolResult result = registry.execute(new ToolCall("c1", "write", "{\"path\":\"a.txt\"}"));

        assertTrue(result.success(), result.content());
        assertTrue(executed.get(), "放行就要真的执行");
    }

    // ------------------------------------------------------------------
    // PostToolUse
    // ------------------------------------------------------------------

    @Test
    @DisplayName("PostToolUse 的附注走 note 通道（给用户看，不进模型上下文）")
    void postNoteAttachesToResult() {
        AtomicBoolean executed = new AtomicBoolean(false);
        ToolRegistry registry = registryWith(
                new FixedHook(HookEvent.POST_TOOL_USE,
                        HookDecision.allowWithNote("[smoke] 格式化完成")), executed);

        ToolResult result = registry.execute(new ToolCall("c1", "write", "{\"path\":\"a.txt\"}"));

        assertTrue(result.success());
        assertEquals("[smoke] 格式化完成", result.note());
        assertEquals("工具干完了", result.content(), "content 不该被 note 污染");
    }

    @Test
    @DisplayName("【语义】PostToolUse 拦截只把原因追加进结果，不把成功改写成失败")
    void postBlockAppendsButKeepsSuccess() {
        AtomicBoolean executed = new AtomicBoolean(false);
        ToolRegistry registry = registryWith(
                new FixedHook(HookEvent.POST_TOOL_USE, HookDecision.block("格式化失败了")), executed);

        ToolResult result = registry.execute(new ToolCall("c1", "write", "{\"path\":\"a.txt\"}"));

        assertTrue(executed.get(), "PostToolUse 在工具执行之后，工具必须已经跑完");
        assertTrue(result.success(),
                "副作用已经发生拦不回 —— 事实就是事实，hook 的意见是另一条信息");
        assertTrue(result.content().contains("工具干完了"), "原结果保留：" + result.content());
        assertTrue(result.content().contains("格式化失败了"), "拦截原因要让模型看见：" + result.content());
    }

    @Test
    @DisplayName("PostToolUse 成败都触发 —— 『跑完测试发现挂了』只在失败时才有意义")
    void postHookRunsOnFailureToo() {
        AtomicInteger hookRuns = new AtomicInteger();
        ToolRegistry registry = new ToolRegistry(allowAll(), new HookRunner(List.of(new Hook() {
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
                hookRuns.incrementAndGet();
                return HookDecision.allow();
            }
        })));
        registry.register(new Tool() {
            @Override
            public String name() {
                return "boom";
            }

            @Override
            public String description() {
                return "总是失败的工具";
            }

            @Override
            public Map<String, Object> parameterSchema() {
                return JsonSchema.object().build();
            }

            @Override
            public ToolResult execute(Map<String, Object> arguments) {
                return ToolResult.error("写入失败：磁盘满");
            }
        });

        ToolResult result = registry.execute(new ToolCall("c1", "boom", "{}"));

        assertFalse(result.success());
        assertEquals(1, hookRuns.get(), "失败也要触发 PostToolUse");
    }
}
