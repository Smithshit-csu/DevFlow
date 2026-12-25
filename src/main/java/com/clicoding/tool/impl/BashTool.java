package com.clicoding.tool.impl;

import com.clicoding.tool.JsonArgs;
import com.clicoding.tool.JsonSchema;
import com.clicoding.os.ShellSupport;
import com.clicoding.tool.Tool;
import com.clicoding.tool.ToolResult;
import com.clicoding.tool.Workspace;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * bash —— 在系统 shell 中执行命令。
 *
 * <p><b>这是整个工具集里能力最强、也最危险的一个。</b>
 * 前面几个工具至少还在"文件"这个范围内，而这个工具没有边界 ——
 * 它能装软件、能删目录、能发网络请求、能读到用户的所有文件。
 *
 * <p>所以它的设计重点不是"怎么执行"，而是<b>怎么让执行可控</b>：
 * <ul>
 *   <li>命令<b>完整显示</b>给用户（用户有权知道 Agent 在跑什么）</li>
 *   <li>{@code isReadOnly()} 返回 false，Day 9 的审批会拦住它</li>
 *   <li>清理敏感环境变量，防止模型用 {@code env} 读到自己的 API Key</li>
 *   <li>超时强杀，防止交互式命令挂死（{@code vim} 没有参数会一直等输入）</li>
 *   <li>输出限流，防止 {@code yes} 这类命令撑爆内存和上下文</li>
 * </ul>
 *
 * <h3>【本类最重要的技术点】双流死锁</h3>
 *
 * <p>下面这段代码看起来完全正常，实际上<b>会永久挂死</b>：
 * <pre>
 *   Process p = pb.start();
 *   p.waitFor();                                    // ← 可能永远不返回
 *   String out = new String(p.getInputStream().readAllBytes());
 * </pre>
 *
 * <p><b>为什么会死锁？</b>因为操作系统给管道分配的缓冲区是有限的
 * （Linux 通常 64KB）。当子进程输出的内容超过这个容量时，
 * 它会<b>阻塞在 write 上</b>，等待有人把缓冲区读走。
 * 而我们此刻正卡在 {@code waitFor()} 上等它结束 ——
 * <b>双方都在等对方，谁也不会动。</b>
 *
 * <p>本类用两个措施解决：
 * <ol>
 *   <li>{@code redirectErrorStream(true)} —— 把 stderr 合并进 stdout，
 *       <b>把"要读两个流"变成"只读一个流"</b>，从源头消除一类死锁</li>
 *   <li>用一个<b>虚拟线程</b>专门负责读流，主线程只管等待和超时 ——
 *       读取和等待并行进行，管道永远不会被写满</li>
 * </ol>
 *
 * <p><b>为什么这里正好适合虚拟线程？</b>
 * 读流是纯 IO 阻塞操作，线程绝大部分时间在等待数据。
 * 平台线程在这个场景下很浪费（1MB 栈内存 + 内核调度开销），
 * 而虚拟线程的开销极低，创建几万个都不成问题。
 * 这是 Java 21 虚拟线程最典型的用例：<b>为阻塞式 IO 而生</b>。
 */
public final class BashTool implements Tool {

    /** 默认超时。够跑完大多数构建和测试，又不至于让用户干等太久 */
    private static final int DEFAULT_TIMEOUT_SECONDS = 60;

    /** 超时上限。允许长时间任务，但必须有个头 */
    private static final int MAX_TIMEOUT_SECONDS = 600;

    /**
     * 输出字符数上限 —— <b>直接引用 {@link ToolResult} 的常量</b>。
     *
     * <p><b>【P1 缺陷修复】这里曾经自定义成 100_000，是个真实的口径矛盾：</b>
     * BashTool 按 10 万截断并追加"请用更精确的命令缩小范围"的提示，
     * 但 {@code ToolResult.ok()} 会在出口处<b>再截到 3 万</b> ——
     * 而那段提示恰好追加在<b>尾部</b>，所以一旦触发就必然被切掉。
     *
     * <p>后果有两个：
     * <ol>
     *   <li>工具描述里写给模型的"输出超过 10 万字符会被截断"与实际（3 万）不符 ——
     *       描述是模型的决策依据，不该失真</li>
     *   <li>针对 bash 最有用的指引（"配合 grep / head 缩小范围"）
     *       永远到不了模型手里</li>
     * </ol>
     *
     * <p>现在两层共用一个常量，且截断提示改放在结果的<b>元信息区（开头）</b>，
     * 任何下游截断都不会丢失它。
     */
    private static final int MAX_OUTPUT_CHARS = ToolResult.MAX_OUTPUT_CHARS;

    /** 强杀之后给进程收尾的时间 */
    private static final int KILL_GRACE_SECONDS = ShellSupport.KILL_GRACE_SECONDS;

    private final Workspace workspace;

    public BashTool(Workspace workspace) {
        this.workspace = workspace;
    }

    @Override
    public String name() {
        return "bash";
    }

    @Override
    public String description() {
        // 【实测优化】把当前操作系统写进描述，是成本最低、收益最直接的一处改动。
        // 实测中模型因为不知道跑在 Windows 上，第一次用了 Unix 命令白白失败一轮。
        // 模型无法自己察觉运行环境，只能靠我们告诉它
        return """
                在系统 shell 中执行一条命令，返回标准输出和标准错误。

                当前环境：%s

                用于：运行构建、执行测试、使用 git、查看系统状态等。

                注意：
                - 命令通过 shell 执行，支持管道（|）、重定向（>）、&& 等特性。
                - 每条命令在独立进程中运行，【工作目录的改动不会保留】。
                  要换目录请写成 `cd 目标目录 && 具体命令` 的形式。
                - 不要执行需要交互输入的命令（如不带参数的 vim、交互式的 git rebase），
                  它们会一直等待输入，直到超时被强制终止。
                - 默认超时 60 秒，可用 timeout_seconds 调整（最大 600）。
                - 输出超过 %d 字符会被截断；需要看完整输出时请先用命令自身过滤。
                - 命令的初始工作目录就是项目根目录。"""
                .formatted(ENVIRONMENT_HINT, ToolResult.MAX_OUTPUT_CHARS);
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return JsonSchema.object()
                .string("command", "要执行的 shell 命令", true)
                .integer("timeout_seconds", "超时秒数，默认 60，最大 600")
                .build();
    }

    /**
     * 一律视为"有副作用"。
     *
     * <p>能不能识别出只读命令（比如 {@code ls}、{@code cat}）然后放行？
     * <b>不能可靠地识别。</b> 命令行是可以任意组合的：
     * <pre>
     *   ls                   看起来只读
     *   ls && rm -rf build   同样以 "ls" 开头
     *   cat x > y            看起来是读，实际上是写
     * </pre>
     * 靠前缀匹配来判断安全性是不可靠的 —— 而误判的代价是"未经审批就执行了破坏性命令"。
     *
     * <p>所以这里选保守的一侧：<b>全部要求审批</b>。
     * 用户多确认一次的成本，远小于误删数据的成本。
     * （Day 3 就总结过这条原则：不确定时，选失败代价更小的那一侧。）
     */
    @Override
    public boolean isReadOnly() {
        return false;
    }

    /**
     * 生成权限确认界面上要显示的内容。
     *
     * <p>对 bash 来说，这段摘要是<b>用户做判断的唯一依据</b> ——
     * 权限提示里必须出现完整命令，否则用户根本不知道自己在批准什么。
     */
    @Override
    public String describeAction(Map<String, Object> arguments) {
        String command = JsonArgs.str(arguments, "command");
        if (command == null || command.isBlank()) {
            return "执行命令（命令内容为空）";
        }

        StringBuilder sb = new StringBuilder("执行命令：\n  ").append(command);

        String risk = assessRisk(command);
        if (risk != null) {
            sb.append("\n\n").append(risk);
        }
        return sb.toString();
    }

    /**
     * 关键词风险提示。
     *
     * <p><b>【重要设计决策】这段判断只用于展示，绝不参与放行决策。</b>
     *
     * <p>为什么不做成"检测到危险就自动拒绝"？因为<b>这种检测根本不可靠</b>：
     * <pre>
     *   rm -rf build          → 命中 "rm "，但可能是用户自己要求的清理
     *   echo "rm -rf" &gt; note  → 命中 "rm "，其实只是往文件里写句话
     *   ls -la                → 不命中，但配合前面的 &amp;&amp; 就能变成危险命令
     *   find . -delete        → 完全不命中关键词，却会删掉一堆文件
     *   :(){ :|:&amp;};:            → fork 炸弹，一个危险关键词都不含
     * </pre>
     * 黑名单永远列不全，而<b>漏掉一个的代价是"未经提示就执行了危险操作"</b>。
     *
     * <p>所以这里采取的态度是：<b>承认判断能力的边界，只用它来"提醒"，
     * 不用它来"决定"</b>。用户看到提示后自己判断，系统不替用户做主，
     * 也不假装自己比用户更懂这条命令要干什么。
     *
     * <p>（这也是安全工程里的常见结论：基于内容特征的检测能做"降低风险"，
     * 做不了"保证安全"。真正的保证只能来自<b>权限边界</b>本身 ——
     * 也就是"这条命令不管是什么，都必须经过用户同意"。）
     */
    private static String assessRisk(String command) {
        String lower = command.toLowerCase();
        List<String> notes = new ArrayList<>();

        if (containsAny(lower, DESTRUCTIVE_HINTS)) {
            notes.add("命令中出现了可能删除或覆盖文件的操作");
        }
        if (containsAny(lower, NETWORK_HINTS)) {
            notes.add("命令涉及网络访问或对外发布");
        }
        if (lower.contains("sudo") || lower.contains("runas")) {
            notes.add("命令试图提升权限");
        }

        return notes.isEmpty() ? null
                : "⚠ " + String.join("；", notes) + "。请确认你了解它的后果。";
    }

    private static boolean containsAny(String text, List<String> hints) {
        for (String hint : hints) {
            if (text.contains(hint)) {
                return true;
            }
        }
        return false;
    }

    /** 可能造成破坏的关键词片段。刻意做得宽泛 —— 宁可多提示，不可漏提示 */
    private static final List<String> DESTRUCTIVE_HINTS = List.of(
            "rm ", "rmdir", "del ", "erase ", "format ", "mkfs", "shred",
            ">", "truncate", "dd ");
    // 注意 ">" 会连 "grep x > out" 一起命中。这是有意的：
    // 重定向本身就是写文件，值得提醒；而误报的代价只是用户多看一眼

    private static final List<String> NETWORK_HINTS = List.of(
            "curl ", "wget ", "git push", "git remote", "npm publish", "yarn publish",
            "pip install", "npm install", "ssh ", "scp ", "ftp ", "nc ");

    @Override
    public ToolResult execute(Map<String, Object> arguments) throws IOException, InterruptedException {
        String command = JsonArgs.str(arguments, "command");
        if (command == null || command.isBlank()) {
            return ToolResult.error("缺少必需参数 command");
        }
        int timeoutSeconds = JsonArgs.intClamped(
                arguments, "timeout_seconds", DEFAULT_TIMEOUT_SECONDS, 1, MAX_TIMEOUT_SECONDS);

        ProcessBuilder builder = new ProcessBuilder(ShellSupport.shellCommand(command));
        // 工作目录固定为项目根目录，让相对路径有确定的含义
        builder.directory(workspace.root().toFile());
        // 【关键】合并 stderr 到 stdout —— 把"读两个流"变成"读一个流"，
        // 从源头消除"只读了一个流导致另一个写满阻塞"这类死锁
        builder.redirectErrorStream(true);
        // 【P1 修复】把子进程的 stdin 接到空设备。
        //
        // 不接的话，子进程拿到的是父进程给的管道，而父进程既不写也不关 ——
        // 于是任何读 stdin 的命令会一直阻塞到超时。实测：
        //   findstr zzzz（无文件参数 → 读 stdin），timeout=3s → 实际耗时 5018ms
        // 即 3 秒超时 + 2 秒强杀收尾，而不是立刻因 EOF 结束。
        //
        // 受影响的是 sort / more / findstr / 不带文件参数的过滤类命令 ——
        // 它们并不是"交互式命令"，只是缺了个 EOF，本可以立即返回。
        //
        // 不用 INHERIT：JLine 处于 raw 模式时，把终端 stdin 交给子进程会互相打架
        builder.redirectInput(ProcessBuilder.Redirect.from(ShellSupport.nullDevice()));
        ShellSupport.sanitizeEnvironment(builder.environment());

        com.clicoding.artifact.ArtifactStore.Capture capture = com.clicoding.artifact.Artifacts.stream();
        try {
            var result = com.clicoding.os.ProcessIO.run(builder, null,
                    java.time.Duration.ofSeconds(timeoutSeconds), MAX_OUTPUT_CHARS - 2048, capture);
            String reference = capture == null ? (com.clicoding.artifact.Artifacts.store() == null ? ""
                    : "[历史输出未存储：额度已满或存储不可用]\n") : capture.finish(!result.timedOut());
            String formatted = (reference == null ? "[历史输出保存失败]\n" : reference)
                    + formatResult(command, result.exitCode(), result.stdout(), result.truncated(), workspace);
            if (result.timedOut()) return ToolResult.error("命令执行超时（超过 " + timeoutSeconds
                    + " 秒，或输出管道未结束），已被终止。\n提示：请检查交互式输入或后台进程，改用非交互命令。"
                    + "\n超时前已产生的输出（可能不完整）：\n" + formatted);
            // 沿用工具契约：成功启动并收集结果；命令是否成功由正文中的退出码表达。
            return ToolResult.ok(formatted);
        } catch (IOException e) {
            return ToolResult.error("无法启动命令：" + e.getMessage());
        } finally {
            if (capture != null) capture.close();
        }
    }

    // ------------------------------------------------------------------
    // 结果格式化
    // ------------------------------------------------------------------

    /**
     * 组装回传给模型的结果。
     *
     * <p><b>设计要点：退出码非零不返回 error，而是照常返回 ok。</b>
     *
     * <p>因为这符合 shell 的语义：{@code grep foo file} 没匹配到时退出码是 1，
     * 但那是<b>命令想要表达的信息</b>，不是"工具坏了"。同理
     * {@code diff} 发现差异返回 1、{@code test} 判断为假返回 1。
     *
     * <p>把它们一律标成"工具失败"，模型就无法区分
     * "命令跑完了但结果是否定的" 和 "命令根本没跑起来" ——
     * 而这两种情况的应对方式完全不同。
     */
    private static String formatResult(String command, int exitCode, String output,
                                       boolean truncated, Workspace workspace) {
        StringBuilder sb = new StringBuilder();

        sb.append("$ ").append(command).append('\n');
        sb.append("（工作目录：").append(workspace.display(workspace.root())).append("）\n");

        if (exitCode != 0) {
            sb.append("退出码：").append(exitCode).append("（非零，通常表示命令未成功）\n");
        }

        // 【P1 修复】截断提示放在元信息区（开头），不放在内容尾部 ——
        // 尾部的内容随时可能被下游（ToolResult 的最后防线）切掉，
        // 而这条提示是模型调整策略的依据，必须保证送达
        if (truncated) {
            sb.append("⚠ 输出超过 ").append(MAX_OUTPUT_CHARS)
                    .append(" 字符已截断，下面保留开头与结尾。")
                    .append("请用更精确的命令缩小范围（配合 findstr / grep / head 过滤，"
                            + "或加上 --quiet 之类的参数）\n");
        }

        sb.append('\n');
        if (output.isBlank()) {
            sb.append("(无输出)");
        } else {
            sb.append(output.stripTrailing());
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 平台适配与环境
    //
    // 命令怎么交给 shell、输出按什么编码解码、超时后怎么杀掉整棵进程树、
    // 哪些环境变量不能传给子进程 —— 这些"脏活"已经沉淀到 ShellSupport
    // （Day 14，Hook 系统也要用同一套）。这里只留 bash 工具自己的策略。
    // ------------------------------------------------------------------

    /**
     * 当前环境的说明，会拼进工具描述里。
     *
     * <p><b>为什么要写这个？</b> 实测中模型第一次尝试用了
     * {@code find src -name "*.java" | wc -l} —— 这是 Unix 命令，
     * 在 Windows 上直接失败，白白浪费一整轮。
     *
     * <p>模型并不知道自己在什么系统上跑，除非我们告诉它。
     * <b>把这行信息写进描述，是成本最低、收益最直接的一处优化。</b>
     */
    private static final String ENVIRONMENT_HINT = buildEnvironmentHint();

    private static String buildEnvironmentHint() {
        String os = System.getProperty("os.name", "未知系统");
        if (ShellSupport.isWindows()) {
            // 【实测教训】最初的版本只写"不要用 ls/cat/grep/find，它们不可用"。
            // 实测结果：模型先试 cmd 命令、失败后又自己找到了 Git for Windows 的
            // Unix 工具（全路径调用），跑了 8 轮才完成一个统计任务。
            //
            // 问题出在"否定式描述"上 —— 我禁止了它用某类工具，但没有告诉它
            // "这类工具其实存在，只是需要换个调用方式"。模型只能自己摸索。
            //
            // 改成"给出可用命令 + 说明替代路径"之后，信息更完整：
            // 描述长了几十个 token，但可能省下好几轮探索（每轮几千 token）
            return os + "，shell 是 cmd.exe。\n"
                    + "  常用命令：dir /s /b（递归列出文件）、type（查看文件内容）、"
                    + "findstr /s（递归搜索内容）、where（查找程序位置）、tasklist。\n"
                    + "  注意：ls / cat / grep / find / wc 这些 Unix 命令不在 PATH 中。"
                    + "若确实需要它们，本机很可能装有 Git for Windows —— "
                    + "用 `where git` 定位安装目录，其 usr\\bin 下有这些工具，可用全路径调用。";
        }
        return os + "，shell 是 /bin/sh，支持 ls / cat / grep / find 等标准命令。";
    }

    // ------------------------------------------------------------------

}
