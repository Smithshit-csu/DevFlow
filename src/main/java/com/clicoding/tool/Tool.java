package com.clicoding.tool;

import java.util.Map;

/**
 * 工具契约 —— Agent 与外部世界交互的唯一入口。
 *
 * <p><b>Agent 的能力边界，就是这个接口的实现类集合。</b>
 * 模型再聪明，也只能通过调用这些工具来读文件、跑命令、查网络。
 * 所以"设计一个 Agent"在很大程度上就是"设计它的工具集"——
 * 工具给得太少，Agent 束手束脚；给得太多，模型会在选择上犯错，
 * 而且每个工具的描述都要占 token（工具定义是每轮都发的固定开销）。
 *
 * <p><b>面试点：为什么工具不叫 Function 而叫 Tool？</b>
 * 两者在协议层是一回事（都对应 {@code type: "function"}），
 * 但概念上"工具"包含了执行语义：它有自己的生命周期、可能产生副作用、
 * 可能需要用户授权、可能失败并需要重试。
 * 叫 Tool 提醒我们它<b>会真的动手</b>，而不是一次纯计算。
 *
 * <p><b>实现一个工具需要回答四个问题</b>：
 * <ol>
 *   <li>{@link #name()} —— 叫什么（模型靠它指代）</li>
 *   <li>{@link #description()} —— 干什么、什么时候用（模型靠它决策）</li>
 *   <li>{@link #parameterSchema()} —— 参数长什么样（模型靠它构造调用）</li>
 *   <li>{@link #execute} —— 真正怎么做（我们自己实现）</li>
 * </ol>
 */
public interface Tool {

    /**
     * 工具名。模型在 {@code tool_calls} 里用这个名字指代它。
     *
     * <p>命名约定：小写 + 下划线（{@code read_file} 而非 {@code readFile}）。
     * 这不是强制要求，但主流模型见过的函数名大多是这个风格，
     * 遵循它能略微提升调用准确率 —— <b>顺着模型的训练分布走，而不是逆着它</b>。
     */
    String name();

    /**
     * 工具描述。这是<b>整个接口里最值钱的一个方法</b>。
     *
     * <p>模型完全靠这段自然语言判断"该不该用、什么时候用"。
     * 描述写得不好，会出现两类典型故障：
     * <ul>
     *   <li>太笼统（"读取文件"）→ 模型不知道它和 {@code glob} 的区别，选错工具</li>
     *   <li>没写限制（不说"只能读文本文件"）→ 模型拿它去读二进制文件，拿到一堆乱码</li>
     * </ul>
     *
     * <p><b>写描述的经验</b>（这几条在实践中反复被验证）：
     * <ol>
     *   <li>说清楚<b>做什么</b>和<b>什么时候用</b>，两者缺一不可</li>
     *   <li>如果工具之间有重叠，明确写出分工（"找文件用 glob，找内容用 grep"）</li>
     *   <li>写明副作用（"会覆盖已有内容"），让模型知道这个操作危险</li>
     *   <li>适度精简 —— 每个工具的描述都会永远占据上下文的固定开销</li>
     * </ol>
     */
    String description();

    /**
     * 参数说明，JSON Schema 格式。
     *
     * <p>用 {@link JsonSchema} 构造，例如：
     * <pre>
     *   return JsonSchema.object()
     *           .string("path", "文件路径", true)
     *           .integer("limit", "最多读取行数")
     *           .build();
     * </pre>
     */
    Map<String, Object> parameterSchema();

    /**
     * 执行工具。
     *
     * <p>参数已由 {@link ToolRegistry} 从 JSON 解析成 Map，实现类拿到的是
     * 结构化的数据，不需要自己碰 JSON 解析。
     *
     * <p><b>关于异常</b>：可预期的失败（文件不存在、参数不合法）请返回
     * {@link ToolResult#error} 而不是抛异常 —— 让模型看到失败并自己纠正，
     * 是 Agent 能从错误中恢复的关键。抛出的异常会被 ToolRegistry 捕获并转换，
     * 但那样得到的错误信息不如自己写的友好。
     *
     * @param arguments 参数键值对，可能为空 Map（无参数工具）
     * @throws Exception 允许实现类自由声明受检异常，由注册中心统一兜底 ——
     *                   否则每个工具都要写一堆无意义的 try-catch，
     *                   把"文件读不了"包装成"工具执行失败"这种转换
     *                   是横切关注点，应该在边界处统一处理
     */
    ToolResult execute(Map<String, Object> arguments) throws Exception;

    /**
     * 这个工具是否"只读"（不修改系统状态）。
     *
     * <p>Day 9 的权限系统会用它来决定是否需要用户审批：只读工具可以直接跑，
     * 有副作用的必须问过用户。
     *
     * <p><b>注意默认值是 {@code false}（不是只读）</b>，这个默认选得很讲究：
     * 新写的工具如果忘了声明，会被当成"有副作用"从而触发审批 ——
     * 麻烦一点，但安全。反过来默认 {@code true} 的话，一个会删文件的工具
     * 可能因为作者疏忽而被静默放行。
     *
     * <p>这就是 Day 3 学过的原则：<b>不确定时，选失败代价更小的那一侧</b>。
     * 多问用户一句的代价，远小于误删文件的代价。
     *
     * <h3>【Day 13 起：这个返回值多了一层含义】</h3>
     *
     * <p>它现在有<b>三个</b>消费方，除了权限之外还有两个：
     *
     * <table border="1">
     *   <tr><th>消费方</th><th>问的问题</th></tr>
     *   <tr><td>{@code DefaultPermissionManager}</td><td>要不要问用户？</td></tr>
     *   <tr><td>{@code ToolRunner}</td><td>能不能和别的调用<b>同时</b>跑？</td></tr>
     *   <tr><td>{@code TaskTool}</td><td>能不能交给子 Agent？</td></tr>
     * </table>
     *
     * <p><b>由此产生一条对实现者的硬性要求，返回 {@code true} 之前必须确认：</b>
     *
     * <blockquote>
     * <b>这个工具的 {@link #execute} 必须是线程安全的 ——
     * 它可能被多个线程同时调用。</b>
     * </blockquote>
     *
     * <p>因为 {@code ToolRunner} 会把<b>连续的只读调用并发执行</b>
     * （见它的类注释）。也就是说，声明只读不只是"我不会修改东西"，
     * 还等于承诺"我可以被并行调用"。
     *
     * <p><b>实践上这条几乎不构成负担</b>：只要遵循下面这条最简单的规则就自动满足 ——
     *
     * <blockquote>
     * <b>工具应当是无状态的：所有数据都从 {@code arguments} 来，
     * 所有结果都通过返回值出去，不在实例字段里留任何东西。</b>
     * </blockquote>
     *
     * <p>本项目现有的 9 个工具全部满足它（唯一非 final 的字段是
     * {@code TaskTool.toolSource}，而它只在装配期写一次）。
     * 这个"无状态"的纪律不是为并发而生的 —— 它本来是"工具不该在调用之间记事儿"
     * 这条设计直觉的副产品，<b>而它恰好让并发变得免费</b>。
     */
    default boolean isReadOnly() {
        return false;
    }

    /**
     * <b>这一次调用</b>是否只读 —— 需要看参数才能回答的工具覆盖它。
     *
     * <h3>为什么需要第二个版本</h3>
     *
     * <p>无参的 {@link #isReadOnly()} 回答的是"<b>这个工具</b>会不会改东西"，
     * 那是个<b>类级别</b>的属性。但有一类工具，答案取决于<b>参数</b> ——
     * {@code task} 就是：{@code task(mode=read-only)} 没有任何副作用，
     * 而 {@code task(mode=full)} 会指使子 Agent 去改文件。
     *
     * <p><b>【第六轮审查的 P1 就是从这里来的】</b>
     * 当时的 {@code TaskTool.isReadOnly()} 无条件返回 {@code true}，
     * 而 {@code ToolRunner} 据此把它放进并发批 ——
     * 于是两个 {@code mode=full} 的子 Agent 同时"读→改→写"同一个文件，
     * 后写者的原子替换基于旧内容，<b>先写者那笔用户已经批准过的修改静默消失</b>，
     * 而两条工具结果都报成功。
     *
     * <p>根因不是"忘了判断 mode"，而是<b>用类级别的属性回答了一个每次调用都不同的问题</b>。
     * 一个 boolean 字段式的答案，表达不了"取决于参数"这件事。
     *
     * <h3>默认实现保证这是纯增量改动</h3>
     *
     * <p>默认委托给无参版本，所以<b>不覆盖它的工具行为一字不变</b> ——
     * 现有 9 个工具里只有 {@code TaskTool} 需要覆盖。
     * 这比"直接改无参版本的签名"稳妥得多：后者会让所有实现类都必须改一遍，
     * 而它们本来就没有"取决于参数"这回事。
     *
     * @param arguments 本次调用的参数（已解析）
     */
    default boolean isReadOnly(Map<String, Object> arguments) {
        return isReadOnly();
    }

    /**
     * 这次操作会触及哪些路径（<b>原始字符串形式</b>，未解析）。
     *
     * <p><b>【为什么需要这个方法】</b>
     * 权限系统最初只按"<b>工具</b>"粒度把关，结果留下了一个真实的绕过通道：
     * <pre>
     *   read_file("../secret.txt")      → 只读工具，直接放行，零询问  ❌
     *   bash("type ../secret.txt")      → 弹审批                  ✅
     * </pre>
     * 同一件事，换个工具名就绕过了审批 —— 而且能读到的包括
     * {@code ~/.clicoding/config.json}（里面就是 API Key）、
     * {@code ~/.ssh/id_rsa} 这类文件。防护完全不对称。
     *
     * <p>所以权限判断需要第二个维度：<b>不只是"什么工具"，还有"动哪里"</b>。
     * 这个方法让每个工具如实报告自己要碰的路径，由权限层统一裁定。
     *
     * <p><b>返回的是原始字符串而不是 {@link java.nio.file.Path}</b>：
     * 解析规则（相对路径基于哪里、要不要归一化）属于 {@link Workspace} 的职责，
     * 由权限层统一调用，避免每个工具各写一套。
     *
     * <p>返回空列表表示"不涉及文件路径"或"无法静态分析"
     * （比如 {@code bash} 的命令里含什么路径只有运行时才知道）——
     * 这种情况由 {@link #isReadOnly()} 那一道关卡兜底。
     */
    default java.util.List<String> targetPaths(Map<String, Object> arguments) {
        return java.util.List.of();
    }

    /**
     * 生成这次操作的<b>人类可读摘要</b>，用于权限确认界面。
     *
     * <p>权限提示里光写"是否允许执行 bash？"是不够的 ——
     * 用户需要知道<b>具体要执行什么命令</b>才能做判断。
     * 这个方法就是让每个工具自己说清楚"我准备干什么"。
     *
     * <p>默认实现返回工具名，够用但不理想。建议实现类覆盖它，
     * 给出让用户能一眼看懂的信息：
     * <pre>
     *   bash       →  "执行命令：\n  rm -rf build"
     *   write_file →  "写入文件 build/output.txt（共 120 行）"
     *   edit_file  →  "修改 src/Main.java：替换 1 处"
     * </pre>
     *
     * <p><b>注意这个方法的用途仅限于展示</b>，不参与任何放行决策 ——
     * 判断依据始终是 {@link #isReadOnly()}。把展示和决策分开，
     * 是为了避免有人试图"用摘要文本判断危险程度"，那条路走不通（见 BashTool 的说明）。
     *
     * @param arguments 已解析好的参数
     */
    default String describeAction(Map<String, Object> arguments) {
        return "执行 " + name();
    }
}
