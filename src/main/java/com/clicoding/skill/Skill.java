package com.clicoding.skill;

import java.nio.file.Path;

/**
 * 一个技能 —— 一份"按需加载的操作指南"。
 *
 * <p><b>技能是提示词工程的"懒加载"形态。</b>
 * 项目说明（{@code CLAUDE.md}，Day 12）是<b>每轮都发</b>的固定背景，
 * 而技能正文只在被用到的那一刻才进上下文 ——
 * 平时占的固定开销只有"名字 + 一行描述"。
 *
 * <p>一个技能长这样（{@code .clicoding/skills/&lt;name&gt;.md}）：
 * <pre>
 *   ---
 *   name: commit-style
 *   description: 需要写提交信息时用
 *   ---
 *   这个项目的提交信息格式是……
 * </pre>
 *
 * <p><b>frontmatter 与正文的分工</b>：元数据（name / description）给<b>程序</b> ——
 * 注册成命令、列进工具描述；正文给<b>模型</b> —— 是完整操作指南。
 * 两者读者不同、生命周期不同，所以必须分开存。
 * 混在一起的话，程序得从正文里猜"哪句是简介"，模型又会读到"描述：xxx"这种噪音。
 *
 * @param name        技能名（小写 + 连字符，如 {@code commit-style}）——
 *                    既是命令名（{@code /commit-style}）也是 skill 工具的参数
 * @param description 一句话说明"什么时候该用它" —— 这行是给"要不要加载"做决策的依据
 * @param body        正文，加载后原样进上下文
 * @param source      来源文件（报错定位用；{@code name()} 冲突时也要指认是谁）
 */
public record Skill(String name, String description, String body, Path source) {

    public Skill {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("技能名不能为空（" + source + "）");
        }
        if (description == null || description.isBlank()) {
            throw new IllegalArgumentException("技能 " + name + " 缺少 description（" + source + "）");
        }
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException("技能 " + name + " 正文为空（" + source + "）");
        }
    }

    /** 命令形式：{@code /commit-style} */
    public String commandName() {
        return "/" + name;
    }

    /** 一行摘要，用于 /skills 列表和 skill 工具的描述 */
    public String summary() {
        return name + " —— " + description;
    }
}
