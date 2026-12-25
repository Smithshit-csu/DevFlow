package com.clicoding.prompt;

import com.clicoding.tool.Tool;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 系统提示词的组装器 —— 把几个来源拼成一份提示词。
 *
 * <h2>一、为什么需要"组装"而不是一段常量</h2>
 *
 * <p>Day 1 时提示词是 {@code Repl} 里的一段硬编码文本，够用。但到 Day 12，
 * 它已经积累了太多不同来源的内容：
 *
 * <table border="1">
 *   <tr><th>内容</th><th>什么时候变</th><th>谁能改</th></tr>
 *   <tr><td>核心身份与工作方式</td><td>几乎不变</td><td>我们（改代码）</td></tr>
 *   <tr><td>工具使用指南</td><td>工具集变时</td><td>我们（加工具时同步）</td></tr>
 *   <tr><td>项目指令</td><td>用户改 CLAUDE.md 时</td><td><b>用户</b></td></tr>
 *   <tr><td>运行环境</td><td>换目录 / 换工具集</td><td>运行时决定</td></tr>
 * </table>
 *
 * <p>硬编码的话，用户想加一条"这个项目用 Maven"都得改代码。
 * 而这些内容的<b>变化频率、变化原因、能改它的人</b>全都不同 ——
 * 那就该分层，而不是揉成一坨。
 *
 * <h2>二、顺序不是随便排的：缓存友好性</h2>
 *
 * <p>主流服务端都支持 <b>prompt caching（前缀缓存）</b>：
 * 如果这次请求的前 N 个 token 和上一次<b>逐字节相同</b>，
 * 那部分就不重复计费、也不重复计算。而 system prompt 恰好是每轮请求里
 * <b>最靠前</b>的那一段 —— 它是缓存能命中的关键区域。
 *
 * <p>缓存只认<b>前缀</b>。也就是说：<b>越靠后的内容变了，前面的缓存越不受影响。</b>
 *
 * <p>所以这里的排列原则是 <b>稳定性递减</b>：
 *
 * <pre>
 *   ① 核心设定    ── 几乎永不变 ──────────┐
 *   ② 工具指南    ── 工具集不变就不变 ─────┤ 这三层稳定，缓存长期有效
 *   ③ 项目指令    ── 用户改文件时才变 ─────┘
 *   ④ 运行环境    ── 换目录才变
 *   ⑤ 会话摘要    ── 每次压缩都变  ←── 由 Conversation 拼在最末尾
 * </pre>
 *
 * <p><b>如果顺序反过来（把摘要放最前面），每次压缩都会让整段提示词的缓存失效</b> ——
 * 而压缩本来就发生在上下文吃紧的时候，那是最不该再增加开销的时刻。
 *
 * <p>注：第 ⑤ 层不在这里拼，而是由 {@code Conversation.composeSystem()}
 * 追加在最末尾 —— 因为它的生命周期属于会话，不属于"程序设定"。
 * <b>但两边必须遵守同一个顺序约定</b>，所以这里把它写进注释里作为契约。
 *
 * <h2>三、和工具清单的关系</h2>
 *
 * <p>运行环境那层会列出当前注册的工具名，<b>从 {@code ToolRegistry} 动态取</b> ——
 * 加一个工具就自动出现在提示词里，不需要手工同步。
 *
 * <p>（注意：工具的<b>详细定义</b>（参数 schema、描述）是通过请求里的
 * {@code tools} 字段单独发的，不在提示词里重复 —— 那样每轮都要多付一份 token。）
 */
public final class SystemPromptBuilder {

    /**
     * 第 ① 层：核心设定。
     *
     * <p>这一段是"程序设定"的基底，也是整个提示词里最稳定的部分 ——
     * 它排在最前面，就是为了让缓存尽可能久地命中。
     */
    private static final String IDENTITY = """
            你是 CliCoding，一个运行在用户终端里的编程助手。
            你可以调用工具来查看和修改用户的真实项目。

            工作方式：
            - 涉及真实文件内容或项目结构时，主动调用工具去查看，不要凭猜测回答。
            - 每次调用工具前，先用一句话说明你打算做什么。
            - 工具返回错误时，根据错误信息调整参数重试，而不是放弃。
              若结果标明执行状态未知或操作可能已经完成，先核验实际状态，不要自动重试命令或写操作。
            - 结果带有 artifact_id 时，优先用提供的历史输出检索工具找回细节，避免为恢复历史而重新执行。
            - 避免用完全相同的参数重复调用同一个工具；结果不理想就换个思路。

            回答要求：
            - 简洁、准确。涉及代码时用 Markdown 代码块并标注语言。
            - 已经掌握足够信息时，直接给出最终回答并结束，不要反复确认。
            - 信息不足时先追问，而不是猜测。
            """;

    /**
     * 第 ② 层：工具使用指南。
     *
     * <p>这一层回答的是<b>策略问题</b>：手上有一堆工具，什么时候该用哪个。
     *
     * <p>工具自己的 {@code description} 只说了"我能做什么"，
     * 但"该不该用我"是调用方的判断 —— 而模型每轮都要做几十次这种判断。
     * 不告诉它策略，它会挑一个能用的（不一定合适）；
     * 告诉它策略，它才会挑那个<b>代价最小的</b>。
     *
     * <p>比如"读文件前先用 grep 定位"这条：直接 {@code read_file} 一个几千行的文件
     * 能拿到答案，但会占掉上万 token —— 而 grep 只要几十个。
     * <b>这个差别模型自己看不出来，必须告诉它。</b>
     */
    private static final String TOOL_GUIDE = """
            ## 工具使用指南

            选工具：
            - 找文件用 glob（按文件名），找内容用 grep（按内容），了解结构用 list_dir。
            - 读文件前先用 grep 或 glob 定位，再读需要的那部分 ——
              直接读一个大文件会占满上下文，而其中大部分内容用不上。
            - 小改用 edit_file（它要求原文唯一匹配，多处匹配会报错，这是为了不误改）；
              整体重写用 write_file。
            - bash 用于构建、测试、git 这类长尾需求；读写文件优先用专用工具，
              它们更安全（不会静默覆盖），输出也更干净。

            路径规范：
            - 一律使用相对于工作目录的相对路径。

            关于输出体积：
            - 工具的输出会占用上下文，而上下文是有限且昂贵的。
              搜索时把模式写精确，读文件时控制范围 —— 这比事后压缩更划算。
            """;

    private SystemPromptBuilder() {
        // 工具类，禁止实例化
    }

    /**
     * 组装系统提示词。
     *
     * @param workspace    工作目录，用于"运行环境"那一层
     * @param tools        当前注册的工具（只取名字，详细定义走请求的 tools 字段）
     * @param instructions 项目指令；没有就跳过那一层
     */
    public static SystemPrompt build(Path workspace, Collection<Tool> tools,
                                     ProjectInstructions.Result instructions) {
        List<SystemPrompt.Layer> layers = new ArrayList<>();
        StringBuilder text = new StringBuilder(2048);

        appendLayer(text, layers, "核心设定", IDENTITY);
        appendLayer(text, layers, "工具指南", TOOL_GUIDE);
        if (instructions != null && !instructions.isEmpty()) {
            appendLayer(text, layers, "项目指令", instructions.text());
        }
        appendLayer(text, layers, "运行环境", environment(workspace, tools));

        return new SystemPrompt(text.toString().strip(), List.copyOf(layers));
    }

    /**
     * 第 ④ 层：运行环境。
     *
     * <p>工具清单是<b>动态取</b>的 —— 加一个工具就自动出现在这里，
     * 不需要手工维护一份列表（那种列表迟早会和现实对不上）。
     *
     * <p>为什么要写"工作目录"？因为模型<b>看不到文件系统</b>，
     * 它只知道我们给它的路径字符串。明确告诉它基准点在哪，
     * 它才能理解"相对路径"是相对于什么 —— 否则会凭空臆造绝对路径。
     */
    private static String environment(Path workspace, Collection<Tool> tools) {
        String names = (tools == null || tools.isEmpty())
                ? "（无）"
                : tools.stream().map(Tool::name).collect(Collectors.joining("、"));
        int count = (tools == null) ? 0 : tools.size();

        return """
                ## 运行环境

                - 工作目录：%s
                - 可用工具（%d 个）：%s
                """.formatted(workspace.toAbsolutePath().normalize(), count, names);
    }

    private static void appendLayer(StringBuilder text, List<SystemPrompt.Layer> layers,
                                    String name, String content) {
        if (content == null || content.isBlank()) {
            return;
        }
        String stripped = content.strip();
        text.append(stripped).append("\n\n");
        layers.add(new SystemPrompt.Layer(name, stripped.length()));
    }
}
