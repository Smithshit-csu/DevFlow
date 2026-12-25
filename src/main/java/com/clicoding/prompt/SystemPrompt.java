package com.clicoding.prompt;

import java.util.List;

/**
 * 组装好的系统提示词 —— 文本本身，加上它是怎么拼出来的。
 *
 * <p><b>为什么要把"分层信息"和文本一起带着？</b>
 *
 * <p>因为用户有权知道那段话里有什么。系统提示词是<b>每轮都要重发</b>的开销大头，
 * 而它往往是"看不见"的 —— 出了问题（模型不守规矩、上下文莫名很满）
 * 时用户完全不知道从哪查起。
 *
 * <p>把每一层单独记下来，{@code /context} 就能显示：
 *
 * <pre>
 *   系统提示词   ~1.2K token
 *     核心设定    320 字符
 *     工具指南    480 字符
 *     项目指令   1600 字符   ← 一眼看出是 CLAUDE.md 占了大头
 *     运行环境     90 字符
 * </pre>
 *
 * <p>否则用户只知道"提示词占了 1.2K"，而不知道该去精简哪一部分。
 * <b>可观测性是优化的前提</b> —— 看不到构成，就无从下手。
 *
 * @param text   最终的提示词全文
 * @param layers 各层的名字与字符数，按它们在文本里的顺序
 */
public record SystemPrompt(String text, List<Layer> layers) {

    public SystemPrompt {
        layers = (layers == null) ? List.of() : List.copyOf(layers);
    }

    /**
     * 一层提示词。
     *
     * @param name  层名（核心设定 / 工具指南 / 项目指令 / 运行环境）
     * @param chars 这一层的字符数
     */
    public record Layer(String name, int chars) {
    }

    public int chars() {
        return text == null ? 0 : text.length();
    }
}
