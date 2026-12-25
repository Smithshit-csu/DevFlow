package com.clicoding.tool;

import com.clicoding.agent.AgentListener;
import com.clicoding.agent.ToolRunner;
import com.clicoding.llm.ToolCall;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 权限系统的测试。
 *
 * <p><b>这组测试的核心不是"功能对不对"，而是"关不关得掉"。</b>
 *
 * <p>安全机制有个特点：<b>它的失败模式是"静默失效"</b>。
 * 一个判断写反了、一个分支漏了，程序照样跑，只是危险操作不再被拦 ——
 * 而且不会有人发现，直到出事。
 *
 * <p>所以断言大量集中在"<b>不该发生的绝不能发生</b>"：
 * 被拒绝的工具绝不能被真的执行、没有询问器时绝不能放行、
 * 越界访问绝不能被当作"只读操作"放行。
 *
 * <p><b>最有效的一类测试手法</b>是代码审查推荐的那条：
 * <b>把询问器换成"一律拒绝"，然后断言它被调用过</b> ——
 * 这样任何"没问就放行"的路径都会立刻暴露。
 */
class PermissionTest {

    @TempDir
    Path tempDir;

    private Workspace workspace;

    private Workspace workspace() {
        if (workspace == null) {
            workspace = new Workspace(tempDir);
        }
        return workspace;
    }

    // ------------------------------------------------------------------
    // 只读工具：工作目录内一律放行
    // ------------------------------------------------------------------

    @Test
    @DisplayName("只读工具在工作目录内，三种模式下都直接放行，不询问")
    void readOnlyToolsInsideWorkspaceAlwaysAllowed() {
        for (PermissionMode mode : PermissionMode.values()) {
            AtomicInteger promptCount = new AtomicInteger();
            DefaultPermissionManager manager = new DefaultPermissionManager(mode, workspace(),
                    (tool, summary) -> {
                        promptCount.incrementAndGet();
                        return PermissionPrompter.Answer.DENY;
                    });

            PermissionDecision decision = manager.request(
                    new FakeTool("read_file", true), "读文件", List.of("src/Main.java"), Map.of());

            assertTrue(decision.allowed(), mode + " 模式下只读工具应放行");
            assertEquals(0, promptCount.get(), mode + " 模式下不该询问");
        }
    }

    // ------------------------------------------------------------------
    // 【R2-P0-1 回归】路径维度
    // ------------------------------------------------------------------

    @Test
    @DisplayName("【R2-P0-1 回归】只读工具读取工作目录外的文件，必须触发询问")
    void readOnlyToolOutsideWorkspaceRequiresApproval() {
        AtomicInteger promptCount = new AtomicInteger();
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace(), (tool, summary) -> {
                    promptCount.incrementAndGet();
                    return PermissionPrompter.Answer.DENY;
                });

        // 这是修复前真实存在的绕过路径：
        //   read_file("../secret.txt")  → 只读工具，直接放行，零询问
        //   bash("type ../secret.txt")  → 弹审批
        // 同一件事换个工具名就绕过了审批，而能读到的是
        // ~/.clicoding/config.json（API Key）、~/.ssh/id_rsa 这类文件
        PermissionDecision decision = manager.request(
                new FakeTool("read_file", true), "读取文件", List.of("../secret.txt"), Map.of());

        assertFalse(decision.allowed(), "越界读取必须被拦下");
        assertEquals(1, promptCount.get(),
                "越界读取必须询问用户，不能因为是只读工具就放行");
    }

    @Test
    @DisplayName("【R2-P0-1 回归】越界的询问摘要里必须带醒目的越界提示")
    void outOfBoundsPromptCarriesWarning() {
        StringBuilder seen = new StringBuilder();
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace(), (tool, summary) -> {
                    seen.append(summary);
                    return PermissionPrompter.Answer.DENY;
                });

        manager.request(new FakeTool("read_file", true), "读取文件", List.of("../secret.txt"), Map.of());

        // 用户做判断的关键信息："这次要动到项目外面"
        assertTrue(seen.toString().contains("工作目录之外"),
                "越界提示必须出现在审批界面：" + seen);
    }

    @Test
    @DisplayName("【R2-P0-1 回归】越界访问不受会话授权豁免")
    void sessionGrantDoesNotCoverOutOfBounds() {
        AtomicInteger promptCount = new AtomicInteger();
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace(), (tool, summary) -> {
                    promptCount.incrementAndGet();
                    return PermissionPrompter.Answer.ALLOW_SESSION;
                });
        FakeTool tool = new FakeTool("read_file", true);

        // 先在工作目录内操作一次，拿到会话授权
        manager.request(tool, "读取", List.of("src/A.java"), Map.of());
        int afterFirst = promptCount.get();

        // 越界时仍然要重新问 —— 会话授权的语义是"我信任它在我的项目里干活"，
        // 不包括"我信任它去读我的 SSH 私钥"
        manager.request(tool, "读取", List.of("../secret.txt"), Map.of());

        assertEquals(afterFirst + 1, promptCount.get(),
                "越界访问必须重新询问，不能被会话授权豁免");
    }

    @Test
    @DisplayName("【R2-P0-1 回归】只读模式下越界读取直接拒绝")
    void readOnlyModeDeniesOutOfBoundsRead() {
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.READ_ONLY, workspace());

        PermissionDecision decision = manager.request(
                new FakeTool("read_file", true), "读取文件", List.of("../secret.txt"), Map.of());

        assertFalse(decision.allowed());
        assertTrue(decision.reasonOrEmpty().contains("工作目录之外"),
                "拒绝原因应指明是越界：" + decision.reasonOrEmpty());
    }

    @Test
    @DisplayName("多个目标路径里只要有一个越界，就要按越界处理")
    void anyOutOfBoundsPathTriggersApproval() {
        AtomicInteger promptCount = new AtomicInteger();
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace(), (tool, summary) -> {
                    promptCount.incrementAndGet();
                    return PermissionPrompter.Answer.DENY;
                });

        // move_file 的典型形态：源在项目内，目标在项目外
        manager.request(new FakeTool("move_file", false), "移动",
                List.of("src/a.txt", "../outside/a.txt"), Map.of());

        assertEquals(1, promptCount.get(), "任一路径越界都应触发询问");
    }

    // ------------------------------------------------------------------
    // ASK 模式：三种回答
    // ------------------------------------------------------------------

    @Test
    @DisplayName("ASK 模式下写工具触发询问，选「这次允许」则放行")
    void askThenAllowOnce() {
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace(),
                (tool, summary) -> PermissionPrompter.Answer.ALLOW_ONCE);
        FakeTool tool = new FakeTool("write", false);

        assertTrue(manager.request(tool, "写文件", List.of("a.txt"), Map.of()).allowed());
        assertTrue(manager.request(tool, "写文件", List.of("a.txt"), Map.of()).allowed());
        assertTrue(manager.sessionAllowedTools().isEmpty(),
                "ALLOW_ONCE 不该产生会话级授权");
    }

    @Test
    @DisplayName("选「本次会话总是允许」后，同名工具不再询问")
    void allowSessionSkipsLaterPrompts() {
        AtomicInteger promptCount = new AtomicInteger();
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace(), (tool, summary) -> {
                    promptCount.incrementAndGet();
                    return PermissionPrompter.Answer.ALLOW_SESSION;
                });
        FakeTool tool = new FakeTool("write", false);

        assertTrue(manager.request(tool, "写文件", List.of("a.txt"), Map.of()).allowed());
        assertEquals(1, promptCount.get());

        assertTrue(manager.request(tool, "写文件", List.of("b.txt"), Map.of()).allowed());
        assertTrue(manager.request(tool, "写文件", List.of("c.txt"), Map.of()).allowed());
        assertEquals(1, promptCount.get(), "会话授权后不该再询问");

        assertTrue(manager.sessionAllowedTools().contains("write"));
    }

    @Test
    @DisplayName("会话授权只对同名工具生效，不会顺带放行别的工具")
    void sessionGrantIsPerTool() {
        AtomicInteger promptCount = new AtomicInteger();
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace(), (tool, summary) -> {
                    promptCount.incrementAndGet();
                    return PermissionPrompter.Answer.ALLOW_SESSION;
                });

        manager.request(new FakeTool("write_file", false), "写", List.of("a.txt"), Map.of());
        manager.request(new FakeTool("bash", false), "执行", List.of(), Map.of());

        // 授权 write_file 不该顺带放过 bash —— 后者能干的事危险得多
        assertEquals(2, promptCount.get(), "不同工具应各自询问");
        assertEquals(2, manager.sessionAllowedTools().size());
    }

    @Test
    @DisplayName("用户拒绝时操作被拦下，且拒绝原因会告诉模型换个思路")
    void denyStopsOperation() {
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace(),
                (tool, summary) -> PermissionPrompter.Answer.DENY);

        PermissionDecision decision = manager.request(
                new FakeTool("bash", false), "rm -rf /", List.of(), Map.of());

        assertFalse(decision.allowed());
        // 拒绝原因会作为工具结果回传给模型。必须告诉它"别再重试"，
        // 否则它会原地重复同样的调用，撞上循环检测
        assertTrue(decision.reasonOrEmpty().contains("bash"), decision.reasonOrEmpty());
        assertTrue(decision.reasonOrEmpty().contains("不要重复"),
                "应劝阻模型重试：" + decision.reasonOrEmpty());
    }

    // ------------------------------------------------------------------
    // AUTO / READ_ONLY 模式
    // ------------------------------------------------------------------

    @Test
    @DisplayName("AUTO 模式全部放行，不询问")
    void autoAllowsEverything() {
        AtomicInteger promptCount = new AtomicInteger();
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.AUTO, workspace(), (tool, summary) -> {
                    promptCount.incrementAndGet();
                    return PermissionPrompter.Answer.DENY;
                });

        assertTrue(manager.request(new FakeTool("bash", false), "命令", List.of(), Map.of()).allowed());
        assertTrue(manager.request(new FakeTool("read", true), "读", List.of("../x"), Map.of()).allowed());
        assertEquals(0, promptCount.get());
    }

    @Test
    @DisplayName("READ_ONLY 模式直接拒绝写操作，且给出切换方式")
    void readOnlyDeniesWrites() {
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.READ_ONLY, workspace());

        PermissionDecision decision = manager.request(
                new FakeTool("write_file", false), "写文件", List.of("a.txt"), Map.of());

        assertFalse(decision.allowed());
        // 拒绝原因要可执行 —— 不只是"不行"，而是"你可以这样"
        assertTrue(decision.reasonOrEmpty().contains("只读"), decision.reasonOrEmpty());
        assertTrue(decision.reasonOrEmpty().contains("--permission"),
                "应告诉用户怎么切换模式：" + decision.reasonOrEmpty());
    }

    // ------------------------------------------------------------------
    // 失败方向
    // ------------------------------------------------------------------

    @Test
    @DisplayName("【关键】ASK 模式但没有询问器时，拒绝而不是放行")
    void missingPrompterFailsClosed() {
        // 这是配置错误（比如非交互环境跑 ASK 模式）。
        // 【安全设计的铁律】出错时的失败方向必须是"拒绝"：
        // 宁可让功能不可用，也不能因为一个疏忽而静默放行危险操作
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace());

        PermissionDecision decision = manager.request(
                new FakeTool("bash", false), "rm -rf /", List.of(), Map.of());

        assertFalse(decision.allowed(), "没有询问器时必须拒绝，绝不能默认放行");
        assertTrue(decision.reasonOrEmpty().contains("permission"),
                "应提示用户改用明确的模式：" + decision.reasonOrEmpty());
    }

    // ------------------------------------------------------------------
    // ToolRegistry 是唯一关卡
    // ------------------------------------------------------------------

    @Test
    @DisplayName("【核心】被拒绝的操作，工具根本不会被执行")
    void registryBlocksExecutionEntirely() {
        AtomicBoolean executed = new AtomicBoolean(false);
        FakeTool tool = new FakeTool("write", false, executed);

        ToolRegistry registry = new ToolRegistry(new DefaultPermissionManager(
                PermissionMode.ASK, workspace(),
                (t, s) -> PermissionPrompter.Answer.DENY));
        registry.register(tool);

        ToolResult result = registry.execute(
                new ToolCall("call_1", "write", "{\"path\":\"a.txt\"}"));

        assertFalse(result.success(), "被拒绝的操作应返回失败");
        // ★ 这条断言才是重点：不能只是"返回了失败"，而是【副作用压根没发生】。
        // 如果实现写成"先执行再检查"，功能测试照样过，但文件已经被改了
        assertFalse(executed.get(), "被拒绝的操作绝不能真的执行");
    }

    @Test
    @DisplayName("【R2-P1-1 回归】权限检查抛异常时被兜住，不会击穿 ToolRegistry")
    void permissionCheckExceptionIsContained() {
        AtomicBoolean executed = new AtomicBoolean(false);
        FakeTool tool = new FakeTool("write", false, executed);

        // 模拟一个会抛异常的询问器（比如 JLine 在 reader 已关闭时抛 IllegalStateException）
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace(), (t, s) -> {
                    throw new IllegalStateException("prompter blew up");
                });
        ToolRegistry registry = new ToolRegistry(manager);
        registry.register(tool);

        // 修复前：异常会一路冒到 Repl（只 catch LlmException），
        // 结果是整个 REPL 崩溃退出、当前会话连同历史一起丢失
        ToolResult result = registry.execute(
                new ToolCall("c1", "write", "{\"path\":\"a.txt\"}"));

        assertFalse(result.success(), "权限检查出错时应返回失败而不是抛出");
        assertFalse(executed.get(), "检查出错时绝不能放行");
        assertTrue(result.content().contains("权限检查"), result.content());
    }

    @Test
    @DisplayName("【R2-P1-1 回归】describeAction 抛异常同样被兜住")
    void describeActionExceptionIsContained() {
        Tool exploding = new ExplodingTool();
        ToolRegistry registry = new ToolRegistry(new DefaultPermissionManager(
                PermissionMode.AUTO, workspace()));
        registry.register(exploding);

        // 这条路径不经过询问器（AUTO 模式），所以专门测 describeAction 本身出错的情形
        ToolResult result = registry.execute(new ToolCall("c1", "exploding", "{}"));

        assertFalse(result.success());
        assertTrue(result.content().contains("权限检查"), result.content());
    }

    @Test
    @DisplayName("READ_ONLY 模式下，Registry 层就挡住了写操作")
    void registryEnforcesReadOnlyMode() {
        AtomicBoolean executed = new AtomicBoolean(false);
        FakeTool writer = new FakeTool("write", false, executed);
        FakeTool reader = new FakeTool("read", true, executed);

        ToolRegistry registry = new ToolRegistry(
                new DefaultPermissionManager(PermissionMode.READ_ONLY, workspace()));
        registry.register(writer);
        registry.register(reader);

        assertFalse(registry.execute(
                new ToolCall("c1", "write", "{}")).success());
        assertFalse(executed.get(), "只读模式下写操作不该执行");

        assertTrue(registry.execute(new ToolCall("c2", "read", "{}")).success());
    }

    @Test
    @DisplayName("拒绝原因会作为工具结果回传给模型 —— 这是模型能改主意的前提")
    void denialReasonReachesModel() {
        ToolRegistry registry = new ToolRegistry(new DefaultPermissionManager(
                PermissionMode.READ_ONLY, workspace()));
        registry.register(new FakeTool("bash", false));

        ToolResult result = registry.execute(
                new ToolCall("c1", "bash", "{\"command\":\"rm -rf build\"}"));

        assertFalse(result.success());
        // 模型看到的必须是"为什么被拒"，否则它只会盲目重试
        assertTrue(result.content().contains("只读"), result.content());
    }

    // ------------------------------------------------------------------
    // 操作摘要
    // ------------------------------------------------------------------

    @Test
    @DisplayName("bash 的摘要必须包含完整命令 —— 那是用户判断的唯一依据")
    void describeActionCarriesEnoughContext() {
        Workspace ws = workspace();

        String bashSummary = new com.clicoding.tool.impl.BashTool(ws)
                .describeAction(Map.of("command", "rm -rf build"));
        assertTrue(bashSummary.contains("rm -rf build"), bashSummary);
        assertTrue(bashSummary.contains("删除") || bashSummary.contains("覆盖"),
                "应给出风险提示：" + bashSummary);
    }

    // ------------------------------------------------------------------
    // 模式解析
    // ------------------------------------------------------------------

    @Test
    @DisplayName("权限模式字符串解析宽容，认不出时回落到 ask")
    void modeParsingIsLenient() {
        assertEquals(PermissionMode.AUTO, PermissionMode.fromString("auto"));
        assertEquals(PermissionMode.AUTO, PermissionMode.fromString("AUTO"));
        assertEquals(PermissionMode.AUTO, PermissionMode.fromString(" yolo "));
        assertEquals(PermissionMode.READ_ONLY, PermissionMode.fromString("read-only"));
        assertEquals(PermissionMode.READ_ONLY, PermissionMode.fromString("readonly"));
        assertEquals(PermissionMode.READ_ONLY, PermissionMode.fromString("READ_ONLY"));

        assertEquals(PermissionMode.ASK, PermissionMode.fromString("whatever"));
        assertEquals(PermissionMode.ASK, PermissionMode.fromString(null));
        assertEquals(PermissionMode.ASK, PermissionMode.fromString(""));
    }

    @Test
    @DisplayName("【R2-P1-2】拼错的模式能被识别出来，而不是静默降级")
    void unknownModeIsDetectable() {
        // 这是修复 R2-P1-2 的关键：解析仍然宽容（回落 ask），
        // 但调用方能通过 isKnown 知道"用户写了什么但不认识"，
        // 从而在启动时给出警告 —— 安全配置上的静默降级不该存在
        assertFalse(PermissionMode.isKnown("readonly!"), "拼错的应当能被识别为未知");
        assertFalse(PermissionMode.isKnown("deny-all"));
        assertFalse(PermissionMode.isKnown("none"));

        assertTrue(PermissionMode.isKnown("read-only"), "合法别名应被认可");
        assertTrue(PermissionMode.isKnown("readonly"));
        assertTrue(PermissionMode.isKnown("ask"));
        assertTrue(PermissionMode.isKnown(null), "没配置不算写错");
        assertTrue(PermissionMode.isKnown(""));
    }

    // ------------------------------------------------------------------
    // 并发审批（第六轮审查 R6-P1-1）
    // ------------------------------------------------------------------

    /**
     * <b>本类最重要的一条并发测试。</b>
     *
     * <p>它守的是一个真实的失效场景：Day 13 之后，一批只读调用会<b>并发</b>执行，
     * 而权限检查就在那些执行线程上。若一批里有多个调用需要审批，
     * 它们会在多个线程上<b>同时</b>调用 {@code lineReader.readLine()} ——
     * 而 JLine 的 {@code LineReader} 不是线程安全的。
     *
     * <p><b>检测手法：数"同时进入询问器的线程数"</b>，而不是比对时间戳。
     * 时间戳需要挑一个"重叠多久算重叠"的阈值，而阈值总会挑错；
     * 而"同时有两个线程在询问器内部"是<b>精确定义的</b> —— 它非 0 即 1。
     */
    @Test
    @DisplayName("【R6-P1-1】并发的审批必须串行 —— 同一时刻只能有一个确认框")
    void serializesConcurrentPermissionPrompts() throws Exception {
        AtomicInteger inside = new AtomicInteger();
        AtomicBoolean overlapped = new AtomicBoolean(false);
        AtomicInteger promptCount = new AtomicInteger();

        PermissionPrompter prompter = (tool, summary) -> {
            promptCount.incrementAndGet();
            if (inside.incrementAndGet() > 1) {
                overlapped.set(true);
            }
            sleepQuietly(80);
            inside.decrementAndGet();
            return PermissionPrompter.Answer.DENY;
        };

        DefaultPermissionManager manager =
                new DefaultPermissionManager(PermissionMode.ASK, workspace(), prompter);
        ToolRegistry registry = new ToolRegistry(manager);
        registry.register(new com.clicoding.tool.impl.ReadFileTool(workspace()));

        // 越界读 → 只读工具也需要审批（R2-P0-1 加的那条规则）
        new ToolRunner(registry).run(List.of(
                new ToolCall("o0", "read_file", "{\"path\":\"../outside0.txt\"}"),
                new ToolCall("o1", "read_file", "{\"path\":\"../outside1.txt\"}"),
                new ToolCall("o2", "read_file", "{\"path\":\"../outside2.txt\"}"),
                new ToolCall("o3", "read_file", "{\"path\":\"../outside3.txt\"}")),
                new AgentListener() {
                });

        assertEquals(4, promptCount.get(), "四个越界读都该被问一次（不是被漏掉）");
        assertFalse(overlapped.get(),
                "两个线程同时进入了询问器 —— 用户会看到确认框糊在一起，"
                        + "而 LineReader 不是线程安全的");
    }

    /**
     * <b>双重检查的意义</b>：等锁的那段时间里，世界可能变了。
     *
     * <p>两个并发请求同一个工具时，第一个问出来的"本次会话总是允许"
     * 应该立刻惠及第二个 —— 否则用户会在刚授权完之后<b>被同一个问题再问一次</b>，
     * 而"总是允许"看起来就像没生效。
     */
    @Test
    @DisplayName("【R6-P1-1】等锁期间获得的会话授权，不该被重复询问")
    void doesNotReaskWhenGrantedWhileWaiting() throws Exception {
        AtomicInteger prompts = new AtomicInteger();
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace(), (tool, summary) -> {
                    prompts.incrementAndGet();
                    // 睡一下，让另一个线程有充分时间抵达锁 ——
                    // 它一定会在【快路径④】判定为"未授权"（那时还没人授权），
                    // 于是必须靠锁内的双重检查拦住
                    sleepQuietly(200);
                    return PermissionPrompter.Answer.ALLOW_SESSION;
                });

        Tool writeTool = new FakeTool("write_it", false);
        CountDownLatch start = new CountDownLatch(1);

        Runnable request = () -> {
            try {
                start.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            manager.request(writeTool, "写点什么", List.of(), Map.of());
        };

        Thread first = new Thread(request);
        Thread second = new Thread(request);
        first.start();
        second.start();
        start.countDown();
        first.join();
        second.join();

        assertEquals(1, prompts.get(),
                "第二个请求应当命中'等锁期间拿到的授权'并直接放行，实际问了 "
                        + prompts.get() + " 次");
    }

    /**
     * 越界的审批摘要必须说清楚<b>要动哪个文件</b>。
     *
     * <p>R2-P0-1 特意为越界访问加了一道审批，但如果摘要只写"涉及工作目录之外的路径"，
     * 用户根本没法判断 —— 而"读同级的另一个项目"和"读 ~/.ssh/id_rsa"
     * 是完全不同的两件事。<b>加了一道审批却没说清批的是什么，这道审批就退化成了走过场。</b>
     */
    @Test
    @DisplayName("【R6-P2-1】越界审批的摘要必须包含具体路径")
    void outOfBoundsSummaryNamesThePaths() {
        AtomicReference<String> seen = new AtomicReference<>();
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace(), (tool, summary) -> {
                    seen.set(summary);
                    return PermissionPrompter.Answer.DENY;
                });

        com.clicoding.tool.impl.ReadFileTool read = new com.clicoding.tool.impl.ReadFileTool(workspace());
        manager.request(read,
                read.describeAction(Map.of("path", "../secret.txt")),
                List.of("../secret.txt"), Map.of());

        String summary = seen.get();
        assertTrue(summary != null && summary.contains("../secret.txt"),
                "摘要里必须出现具体路径，实际：" + summary);
    }

    @Test
    @DisplayName("【R6-P2-1】未越界时的摘要不追加任何路径说明 —— 不给用户看无用的东西")
    void inBoundsSummaryStaysClean() {
        AtomicReference<String> seen = new AtomicReference<>();
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace(), (tool, summary) -> {
                    seen.set(summary);
                    return PermissionPrompter.Answer.DENY;
                });

        manager.request(new FakeTool("write_it", false), "写入文件 a.txt", List.of("a.txt"), Map.of());

        assertEquals("写入文件 a.txt", seen.get());
    }

    // ------------------------------------------------------------------
    // 运行期切换模式（/permissions <mode>）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("setMode 切换后决策链跟着变：ASK→AUTO→READ_ONLY")
    void setModeSwitchesDecisionChain() {
        AtomicInteger promptCount = new AtomicInteger();
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace(), (tool, summary) -> {
                    promptCount.incrementAndGet();
                    return PermissionPrompter.Answer.DENY;
                });

        // ASK：写操作触发询问
        manager.request(new FakeTool("write_it", false), "写文件", List.of("a.txt"), Map.of());
        assertEquals(1, promptCount.get(), "ASK 下应询问一次");

        // 切到 AUTO：放行，不再询问
        manager.setMode(PermissionMode.AUTO);
        PermissionDecision autoDecision = manager.request(
                new FakeTool("write_it", false), "写文件", List.of("a.txt"), Map.of());
        assertTrue(autoDecision.allowed(), "AUTO 下应放行");
        assertEquals(1, promptCount.get(), "AUTO 下不该再询问");

        // 切到 READ_ONLY：拒绝，也不询问
        manager.setMode(PermissionMode.READ_ONLY);
        PermissionDecision roDecision = manager.request(
                new FakeTool("write_it", false), "写文件", List.of("a.txt"), Map.of());
        assertFalse(roDecision.allowed(), "READ_ONLY 下应拒绝");
        assertEquals(1, promptCount.get(), "READ_ONLY 下不该询问");
    }

    @Test
    @DisplayName("切换模式后旧会话授权不复活 —— 被遗忘的授权比没有授权更危险")
    void modeChangeClearsSessionGrants() {
        AtomicInteger promptCount = new AtomicInteger();
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace(), (tool, summary) -> {
                    promptCount.incrementAndGet();
                    return PermissionPrompter.Answer.ALLOW_SESSION;
                });

        // ASK：授权 write_file
        manager.request(new FakeTool("write_file", false), "写文件", List.of("a.txt"), Map.of());
        assertEquals(1, promptCount.get());
        assertFalse(manager.sessionAllowedTools().isEmpty(), "应有会话授权");

        // 切到 READ_ONLY 再切回 ASK —— 旧授权应被清掉
        manager.setMode(PermissionMode.READ_ONLY);
        manager.setMode(PermissionMode.ASK);
        assertTrue(manager.sessionAllowedTools().isEmpty(), "切换模式后会话授权应清空");

        // 再次请求同一工具 → 应重新询问（授权没复活）
        manager.request(new FakeTool("write_file", false), "写文件", List.of("a.txt"), Map.of());
        assertEquals(2, promptCount.get(), "切换后应重新询问");
    }

    @Test
    @DisplayName("setMode 同值不误清会话授权")
    void setModeSameValueKeepsSessionGrants() {
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace(),
                (tool, summary) -> PermissionPrompter.Answer.ALLOW_SESSION);

        manager.request(new FakeTool("write_file", false), "写文件", List.of("a.txt"), Map.of());
        assertFalse(manager.sessionAllowedTools().isEmpty());

        manager.setMode(PermissionMode.ASK); // 同值
        assertFalse(manager.sessionAllowedTools().isEmpty(), "同值 setMode 不该清空授权");
    }

    @Test
    @DisplayName("setMode 拒绝 null —— setter 不做静默兜底")
    void setModeRejectsNull() {
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace());
        try {
            manager.setMode(null);
            org.junit.jupiter.api.Assertions.fail("应抛 IllegalArgumentException");
        } catch (IllegalArgumentException e) {
            // 预期
        }
    }

    @Test
    @DisplayName("setMode 对工具执行线程立即可见（volatile）")
    void modeChangeVisibleToExecutionThreads() throws Exception {
        DefaultPermissionManager manager = new DefaultPermissionManager(
                PermissionMode.ASK, workspace(),
                (tool, summary) -> PermissionPrompter.Answer.DENY);

        CountDownLatch done = new CountDownLatch(1);
        Thread t = new Thread(() -> {
            manager.setMode(PermissionMode.AUTO);
            done.countDown();
        });
        t.start();
        done.await(); // 等子线程完成 setMode

        PermissionDecision decision = manager.request(
                new FakeTool("write_it", false), "写文件", List.of("a.txt"), Map.of());
        assertTrue(decision.allowed(), "volatile 保证主线程看到 AUTO");
    }

    /** 睡一小会儿。测试里的等待只为拉开时间窗，被中断时恢复标记就够了 */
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

    /** 可控的假工具：记录自己有没有被真的执行 */
    private static final class FakeTool implements Tool {

        private final String name;
        private final boolean readOnly;
        private final AtomicBoolean executedFlag;

        FakeTool(String name, boolean readOnly) {
            this(name, readOnly, new AtomicBoolean(false));
        }

        FakeTool(String name, boolean readOnly, AtomicBoolean executedFlag) {
            this.name = name;
            this.readOnly = readOnly;
            this.executedFlag = executedFlag;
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
        public boolean isReadOnly() {
            return readOnly;
        }

        @Override
        public ToolResult execute(Map<String, Object> arguments) {
            executedFlag.set(true);
            return ToolResult.ok("done");
        }
    }

    /** describeAction 会抛异常的工具，用于验证权限段落的异常兜底 */
    private static final class ExplodingTool implements Tool {

        @Override
        public String name() {
            return "exploding";
        }

        @Override
        public String description() {
            return "描述生成时会炸的测试工具";
        }

        @Override
        public Map<String, Object> parameterSchema() {
            return JsonSchema.object().build();
        }

        @Override
        public boolean isReadOnly() {
            return false;
        }

        @Override
        public String describeAction(Map<String, Object> arguments) {
            throw new IllegalStateException("describe blew up");
        }

        @Override
        public ToolResult execute(Map<String, Object> arguments) {
            return ToolResult.ok("不该走到这里");
        }
    }
}
