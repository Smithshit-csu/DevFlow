package com.clicoding.agent;

import com.clicoding.llm.ToolCall;
import com.clicoding.tool.ToolRegistry;
import com.clicoding.tool.ToolResult;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

/**
 * 一轮内的工具执行调度器 —— <b>只读的并发跑，有副作用的排队跑</b>（Day 13）。
 *
 * <p><b>它取代的是 Day 5 那个"无脑 for 循环"。</b>
 * 那个版本每一行都是对的，唯一的问题是慢：模型一次请求三个文件，
 * 就得老老实实等三次。而在一个典型任务里，模型发起并行调用的频率很高 ——
 * "读一下 A、B、C 三个文件"是它最自然的表达方式。
 *
 * <h3>核心策略：切成连续的批次，而不是"全部只读一起跑"</h3>
 *
 * <p>最容易想到的做法是把调用分成两堆（只读一堆、写一堆），先把只读的全并发跑掉。
 * <b>那是错的</b>，因为它会打乱写操作和读操作之间的相对顺序：
 *
 * <pre>
 *   模型请求： 读 A → 写 A → 读 A
 *   错误的做法：读 A、读 A（并发）→ 写 A     ← 第二次读看到的还是旧内容
 *   本类的做法：(读 A) → (写 A) → (读 A)     ← 顺序完全保留
 * </pre>
 *
 * <p>所以切分规则是<b>连续的只读段</b>：从左到右扫描，遇到只读的就先攒着，
 * 遇到写操作就把攒的那批发出去、让写操作单独成批。这样
 * <b>任何一次写操作的"前后关系"都不会被破坏</b> ——
 * 它前面的读一定在它之前完成，它后面的读一定在它之后开始。
 *
 * <h3>三条不变量</h3>
 *
 * <ol>
 *   <li><b>结果顺序 = 请求顺序。</b> 并发跑完要按原顺序收回来。
 *       协议本身对 tool 消息的顺序要求不严，但保持顺序让
 *       prompt 缓存（Day 12）和排查都更省事 —— 而且"并发"是内部实现，
 *       不该泄漏成可观察的差异</li>
 *   <li><b>回调只在调用线程上发生。</b> 并发只发生在 {@code tools.execute} 那一段，
 *       {@link AgentListener} 的所有回调仍然由本线程按顺序发出。
 *       这条很关键：否则 {@code Output} 那个有状态的写者
 *       （见它的 {@code atLineStart} 字段）会被多线程同时写，输出交错成一团</li>
 *   <li><b>写操作的串行性不依赖调度器。</b> 它们各自成批，而批与批之间是顺序执行的</li>
 * </ol>
 *
 * <h3>为什么用虚拟线程</h3>
 *
 * <p>工具执行是典型的阻塞型 IO：读文件、遍历目录、等待进程。
 * 平台线程做这件事的成本是"一个线程换一个并发"，
 * 而虚拟线程让"每次调用开一个线程"变成一个可以随手做的决定 ——
 * 这正是 Java 21 引入它们要解决的场景。
 *
 * <p><b>但仍然加了并发上限。</b> 虚拟线程便宜，<b>磁盘不便宜</b> ——
 * 4 个并发的大目录 grep 已经能让机械硬盘的寻道排成长队，
 * 再多的并发只是把队列排得更长，吞吐一点不涨。
 * 上限防的不是线程开销，是<b>下游资源的争抢</b>。
 */
public final class ToolRunner {

    /**
     * <b>每一个批次</b>里最多同时跑几个。
     *
     * <p>取 4 的理由是<b>收益递减</b>而非线程成本：只读工具几乎全是磁盘 IO，
     * 而磁盘的并行能力有限。实测中 4 个并发已经能吃掉绝大部分等待，
     * 再往上加只是让请求在队列里排得更久。
     *
     * <p>它同时也是一道安全阀：模型偶尔会一口气返回十几个调用，
     * 没有上限的话那就是十几个线程同时压向文件系统。
     *
     * <h3>【语义边界】这个上限是"每批"的，不是全局的</h3>
     *
     * <p>第六轮审查（R6-P3-1）指出：每个 {@code ToolRunner} 实例有<b>自己的</b>
     * 信号量，而每个子 Agent 又会造一个新的 {@code ToolRunner}。
     * 于是"4 个并发 task，每个内部再并发 4 个"理论上能同时压出
     * <b>16 个工具调用线程 + 4 个 LLM 请求</b>。
     *
     * <p><b>为什么不改成全局信号量</b> —— 那会死锁，而且必然发生：
     *
     * <pre>
     *   全局 Semaphore(4)
     *   ┌─ 外层批 [task甲 task乙 task丙 task丁]，4 个都只读 → 并发
     *   │    4 个虚拟线程各 acquire 一个许可 → 许可耗尽
     *   │    每个都在跑子 Agent，而子 Agent 内部要调工具
     *   │      └─ 内层 ToolRunner 也抢这同一个信号量 → 拿不到 → 阻塞
     *   └─ 外层要等子 Agent 结束才 release，子 Agent 在等许可
     *        ↑ 循环等待，永久阻塞
     * </pre>
     *
     * <p>关键在于<b>外层任务本身并不压磁盘</b>（{@code task} 只是"启动一次对话"），
     * 但它却占着一个"磁盘并发额度"并把内层卡死。
     *
     * <p>所以要真正收紧总量，正确的做法是"让不压磁盘的调用不占额度"，
     * 而不是"所有调用共用一个池子"。那需要区分两类工具，
     * 而当前没有任何一个接口能表达这个区别 —— <b>为一个 P3 的性能问题
     * 去扩大 {@code Tool} 接口，不划算。</b>
     *
     * <p>权衡后的处置：<b>写明语义，不引入全局信号量</b>。
     * 放大到 16 的后果是"磁盘排队、可能触发 429"，<b>是性能问题不是正确性问题</b>；
     * 而死锁是正确性问题。**用确定的功能损坏去换一个不确定的性能收益，
     * 是明显的坏交易。**
     */
    public static final int MAX_CONCURRENT = 4;

    private final ToolRegistry tools;

    public ToolRunner(ToolRegistry tools) {
        this.tools = tools;
    }

    /**
     * 执行本轮的所有工具调用。
     *
     * <p>方法会按需并发，但<b>返回时一切都已尘埃落定</b> ——
     * 调用方拿到的是一个顺序与入参完全一致的结果列表，不需要关心内部怎么调度。
     *
     * @param calls    模型本轮请求的调用，按模型给出的顺序
     * @param listener 事件回调；所有回调都在调用本方法的线程上发生
     * @return 与 {@code calls} 等长、同序的结果
     */
    public List<Outcome> run(List<ToolCall> calls, AgentListener listener) {
        List<Outcome> outcomes = new ArrayList<>(calls.size());
        for (List<ToolCall> batch : plan(calls)) {
            outcomes.addAll(runBatch(batch, listener));
        }
        return outcomes;
    }

    /**
     * 把一串调用切成可以独立执行的批次。
     *
     * <p>切法见类注释 —— 关键是<b>连续</b>而不是"按类型分组"。
     *
     * <p>单独成批的写操作会各自占一批（而不是几个写操作凑一批），
     * 这样"批内并发"就永远只发生在只读调用之间，
     * 不需要在调度器里再判断一次"这批能不能并发"。
     */
    private List<List<ToolCall>> plan(List<ToolCall> calls) {
        List<List<ToolCall>> batches = new ArrayList<>();
        List<ToolCall> pending = new ArrayList<>();

        for (ToolCall call : calls) {
            if (tools.isReadOnly(call)) {
                pending.add(call);
                continue;
            }
            // 遇到写操作：先把攒下的只读段发出去，再让它自己单独成批
            if (!pending.isEmpty()) {
                batches.add(List.copyOf(pending));
                pending.clear();
            }
            batches.add(List.of(call));
        }
        if (!pending.isEmpty()) {
            batches.add(List.copyOf(pending));
        }
        return batches;
    }

    /**
     * 执行一批，并把结果按批内顺序报出去。
     *
     * <p><b>为什么 "即将执行" 一次性全部报出、而不是每个执行前报？</b>
     * 因为并发执行时"执行前"这个时刻是同时到达的 ——
     * 逐个报的话，报第一个的时候其他几个其实已经在跑了，
     * 那个顺序是假的。一次全报，说的才是真话："这几个都会被执行"。
     */
    private List<Outcome> runBatch(List<ToolCall> batch, AgentListener listener) {
        for (ToolCall call : batch) {
            listener.onToolCall(call);
        }

        List<ToolResult> results = (batch.size() == 1)
                ? List.of(tools.execute(batch.get(0)))
                : executeConcurrently(batch);

        List<Outcome> outcomes = new ArrayList<>(batch.size());
        for (int i = 0; i < batch.size(); i++) {
            ToolResult result = results.get(i);
            listener.onToolResult(result);
            outcomes.add(new Outcome(batch.get(i), result));
        }
        return outcomes;
    }

    /**
     * 并发执行一批只读调用，结果按原顺序返回。
     *
     * <p>用虚拟线程 + 信号量而不是固定线程池：前者让"每个调用一个线程"
     * 这件事变得不需要犹豫，后者则要求我们预先猜一个线程数 ——
     * 而那个数字在工具快慢差异很大时怎么猜都是错的。
     */
    private List<ToolResult> executeConcurrently(List<ToolCall> batch) {
        Semaphore permits = new Semaphore(MAX_CONCURRENT);

        // 【results 声明在 try 之外】这样异常路径也能看到"已经收到了多少条"
        // （见下面 catch 里的说明）
        List<ToolResult> results = new ArrayList<>(batch.size());

        // 每个批次一个执行器，用完即关。批次的创建频率很低（一轮最多几次），
        // 而 try-with-resources 保证它一定被关闭 —— 复用一个长期存活的执行器
        // 反而要处理"谁负责关"这个额外问题
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<ToolResult>> futures = new ArrayList<>(batch.size());
            for (ToolCall call : batch) {
                futures.add(pool.submit(() -> {
                    // 【注意 try 的位置】必须在 acquire 之后 ——
                    // 没拿到许可就 release 的话，许可数会被凭空放大，
                    // 上限直接失效（这是信号量最常见的用错方式）
                    permits.acquire();
                    try {
                        return tools.execute(call);
                    } finally {
                        permits.release();
                    }
                }));
            }

            // 按提交顺序收结果 —— 这就是"结果顺序 = 请求顺序"的实现。
            // 换个写法（比如 CompletionService 谁先完成谁先出）会把顺序丢掉，
            // 那样工具消息就会和 tool_calls 的顺序错位
            for (Future<ToolResult> future : futures) {
                results.add(await(future));
            }
        } catch (RuntimeException e) {
            // 执行器本身出问题（极罕见）。
            //
            // 【只补缺的那些，不要覆盖已有的】走到这里时 results 里可能已经
            // 躺着若干条<b>真实的成功结果</b> —— 用"整批失败"覆盖它们，
            // 等于把真结果换成假的：模型会以为那些操作没做成，
            // 而它们可能已经写进磁盘了。<b>谎报失败和谎报成功一样有害。</b>
            //
            // 补到 batch.size() 为止是必须的：条数与请求数对不上，
            // 服务端会直接拒绝下一次请求
            String reason = "工具调度失败：" + e.getClass().getSimpleName() + ": " + e.getMessage();
            while (results.size() < batch.size()) {
                results.add(ToolResult.error(reason));
            }
        }
        return results;
    }

    /**
     * 等一个任务完成，<b>把任何失败都转换成失败结果</b>。
     *
     * <p>{@code ToolRegistry.execute} 内部已经兜住了所有异常，
     * 所以这里几乎不会真的拿到异常 —— 但"几乎"不是"不会"：
     * 虚拟线程被中断、执行器被关闭、JVM 层面的错误，都会从这里冒出来。
     * 而它们一旦冒出去，整个 Agent 循环就停了，
     * <b>一个只读工具的问题不该让主任务失败</b>。
     */
    private static ToolResult await(Future<ToolResult> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            // 恢复中断标记 —— 吞掉 InterruptedException 而不恢复它，
            // 会让调用栈上层的取消逻辑永远等不到信号
            Thread.currentThread().interrupt();
            return ToolResult.error("工具执行被中断（可能按了 Ctrl+C）");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return ToolResult.error("工具执行异常：" + cause.getClass().getSimpleName()
                    + ": " + cause.getMessage());
        }
    }

    /**
     * 一次调用的执行结果。
     *
     * <p>把 {@link ToolCall} 和 {@link ToolResult} 配成一对返回，
     * 是因为调用方（{@code AgentLoop}）需要用它写历史：
     * tool 消息必须带上 {@code tool_call_id} 才能和请求配对，
     * 而那个 id 只在 {@code call} 里。
     */
    public record Outcome(ToolCall call, ToolResult result) {
    }
}
