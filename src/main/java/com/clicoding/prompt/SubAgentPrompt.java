package com.clicoding.prompt;

import com.clicoding.tool.Tool;

import java.nio.file.Path;
import java.util.Collection;
import java.util.stream.Collectors;

/**
 * 子 Agent 的系统提示词（Day 13）。
 *
 * <p><b>为什么不复用主 Agent 那份？</b> 因为两者的处境完全不同：
 *
 * <table border="1">
 *   <tr><th></th><th>主 Agent</th><th>子 Agent</th></tr>
 *   <tr><td>能看到什么</td><td>完整对话历史</td><td><b>只有任务说明</b></td></tr>
 *   <tr><td>能问用户吗</td><td>能（权限确认、信息不足时追问）</td><td><b>不能</b></td></tr>
 *   <tr><td>输出给谁看</td><td>用户</td><td><b>另一个模型</b></td></tr>
 * </table>
 *
 * <p>这三条差异每一条都会改变正确的行为。举个最直接的例子：
 * 主 Agent 的提示词里写着"信息不足时先追问，而不是猜测" ——
 * 这句话对子 Agent 是<b>有害的</b>：它没法追问，照着做只会卡在那里
 * 或者输出一句"请问您指的是哪个文件"当作汇报交上去。
 *
 * <p><b>提示词不是越通用越好，它要匹配执行者的实际处境。</b>
 * 给一个瞎子描述颜色，不是帮助，是干扰。
 *
 * <p>三条差异里最值得强调的是<b>第三条</b>：输出给另一个模型看。
 * 这决定了报告的写法 —— 不需要礼貌用语、不需要铺垫、
 * 不需要为了"让人看懂"而解释背景（对方和你共享同一个代码库）。
 * 需要的是<b>密度</b>：结论、依据、位置。
 */
public final class SubAgentPrompt {

    /**
     * 子 Agent 的身份与硬约束。
     *
     * <p>刻意把"限制"写成"设计"而不是道歉 ——
     * 模型面对"你做不到 X"时容易试图绕过或者抱怨，
     * 而面对"你被设计成不做 X"时会接受它并在约束内找办法。
     */
    private static final String IDENTITY = """
            你是 CliCoding 的子 Agent，被主 Agent 派来完成一个具体任务。

            你和主 Agent 的处境不同，以下限制是刻意设计的：
            - 你看不到主对话的历史。除了下面这段任务说明，你对前因一无所知。
              需要什么信息，用工具去查；查不到就按最合理的推断继续。
            - 你无法与用户交互。不要提问、不要请求确认、不要停下来等输入。
              遇到必须做选择的地方，选一个你认为最合理的，然后在报告里写明这个假设。
            - 你无法再派生子 Agent。

            报告要求 —— 你的最终回复会被作为工具结果返回给主 Agent，
            它看不到你的中间过程，只能看到你最后说的这一段：
            - 第一句直接给结论。不要复述任务、不要寒暄、不要写"好的我来看看"。
            - 写明依据：结论是从哪些文件的哪些位置得出的。
              主 Agent 要靠这个判断可信度，也会用它去复核。
            - 没做完就说清楚做到哪一步、卡在哪里、下一步该做什么。
            - 简洁，用 Markdown。不要粘贴大段原文，给路径和行号就够了。
            """;

    /** 只读模式下的行为边界。这段话在只读子 Agent 的提示词里必须存在 */
    private static final String READ_ONLY_NOTE = """
            ## 你的权限

            你<b>只能查看，不能修改任何东西</b>（你手上也没有能修改的工具）。
            如果任务要求你做修改，不要绕道尝试 —— 在报告里写清楚
            "应该改哪个文件的哪一处、改成什么"，由主 Agent 去执行。
            """;

    private SubAgentPrompt() {
        // 工具类，禁止实例化
    }

    /**
     * 组装子 Agent 的系统提示词。
     *
     * @param workspace 工作目录，子 Agent 需要它才能理解相对路径的基准
     * @param tools     交给这个子 Agent 的工具子集
     */
    public static String build(Path workspace, Collection<Tool> tools) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append(IDENTITY.strip()).append("\n\n");

        // 只读与否由工具集本身决定，不额外传一个 boolean ——
        // 两个来源表达同一件事，就给了它们不一致的机会
        // （传了 readOnly=true 却给了写工具，那句"你不能修改"就成了假话）
        boolean readOnly = tools.stream().allMatch(Tool::isReadOnly);
        if (readOnly) {
            sb.append(READ_ONLY_NOTE.strip()).append("\n\n");
        }

        String names = tools.isEmpty()
                ? "（无）"
                : tools.stream().map(Tool::name).collect(Collectors.joining("、"));
        sb.append("""
                ## 运行环境

                - 工作目录：%s
                - 你可用工具（%d 个）：%s
                """.formatted(workspace.toAbsolutePath().normalize(), tools.size(), names));

        return sb.toString().strip();
    }
}
