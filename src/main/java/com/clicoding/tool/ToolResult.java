package com.clicoding.tool;

/**
 * 工具执行结果。
 *
 * <p><b>核心设计决策：执行失败不抛异常，而是返回一个"失败的 ToolResult"。</b>
 *
 * <p>初看很反直觉 —— Java 里出错不该抛异常吗？但对 Agent 来说，
 * 失败的<b>处置权应该交给模型</b>：
 *
 * <pre>
 *   模型：调用 read_file("pom.xml")
 *   我们：执行 → 文件不存在
 *
 *   方案 A（抛异常）：Agent 循环中断，用户看到"文件不存在"，任务终止
 *   方案 B（返回 error）：把"文件不存在"作为工具结果喂回模型，
 *                        模型自己改成 read_file("pom.xml.bak") 或先调 glob 找文件
 * </pre>
 *
 * <p><b>方案 B 才是 Agent 该有的样子。</b>一个不会从错误中恢复的 Agent，
 * 只能在理想路径上工作，而真实任务里"第一次就猜对路径"的概率并不高。
 *
 * <p>所以这里的边界是：
 * <ul>
 *   <li><b>可预期的失败</b>（文件不存在、命令非零退出、参数不合法）→ {@code ToolResult.error}</li>
 *   <li><b>程序缺陷</b>（空指针、类型转换错误）→ 抛异常，交由 {@link ToolRegistry} 兜底转换</li>
 * </ul>
 * 前者是"任务的一部分"，后者是"我们的 bug"，不该混为一谈。
 *
 * @param success 是否成功
 * @param content 结果正文；失败时是可读的错误说明（会原样发给模型）
 * @param elapsedMillis 执行耗时，用于界面展示与性能分析
 * @param note 只给<b>用户</b>看的一行附注，可为 null
 */
public record ToolResult(boolean success, String content, long elapsedMillis, String note) {

    /*
     * 【note 字段的来历，Day 13 加的】
     *
     * 有些工具需要说一句话给"人"听，但这句话不该出现在模型的上下文里。
     * 典型例子是子 Agent：它跑完之后，用户想知道"刚才那 12 秒它在干什么、
     * 跑了多少轮、过程记在哪"，而模型完全不需要这些元信息 ——
     * 它要的是子 Agent 的结论。塞进同一个字段的话，要么模型被无关信息干扰，
     * 要么用户什么都看不到。
     *
     * 为什么不直接让工具自己打印？因为工具在 tool 包，打印是 cli 包的职责。
     * 工具一旦开始自己输出，就同时绑死了终端格式和并发安全性 ——
     * Day 13 的只读工具是并发执行的，多个线程同时写终端会交错成一团。
     * 把它变成数据随结果返回，展示的时机和顺序就完全由 AgentLoop
     * 那一条串行路径决定（见 ToolRunner）。
     *
     * 展示层负责在正文之前渲染它（见 Output.toolResult）。
     */

    /** 单个工具输出的字符数上限，防止一次读取撑爆上下文 */
    public static final int MAX_OUTPUT_CHARS = 30_000;

    public static ToolResult ok(String content) {
        return new ToolResult(true, truncate(com.clicoding.artifact.Artifacts.capture(content)), 0, null);
    }

    public static ToolResult error(String message) {
        return new ToolResult(false, truncate(com.clicoding.artifact.Artifacts.capture(message)), 0, null);
    }

    /** 补上耗时的副本。耗时在执行的最后才知道，所以用"再构造一次"的方式附加 */
    public ToolResult withElapsed(long millis) {
        return new ToolResult(success, content, millis, note);
    }

    /**
     * 补上附注的副本。
     *
     * <p>和 {@link #withElapsed} 一样是"再构造一次"——
     * record 不可变，链式补字段时要<b>把已有字段带上</b>。
     * 漏掉一个就会静默丢失（比如 {@code withNote} 之后耗时变回 0），
     * 这类 bug 不报错，只是界面上少了个数字。
     */
    public ToolResult withNote(String note) {
        return new ToolResult(success, content, elapsedMillis, note);
    }

    /** 最后一道体积限制：首尾各保留一部分，中间明确标注省略，最终总长不超上限。 */
    private static String truncate(String content) {
        if (content == null) {
            return "";
        }
        if (content.length() <= MAX_OUTPUT_CHARS) {
            return content;
        }
        String marker = "\n[输出过长：共 " + content.length() + " 字符，中间已省略，保留首尾]\n";
        int available = MAX_OUTPUT_CHARS - marker.length();
        int head = available / 2;
        return content.substring(0, head) + marker
                + content.substring(content.length() - (available - head));
    }
}
