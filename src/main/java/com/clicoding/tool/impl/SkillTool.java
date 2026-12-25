package com.clicoding.tool.impl;

import com.clicoding.skill.Skill;
import com.clicoding.skill.SkillStore;
import com.clicoding.tool.JsonSchema;
import com.clicoding.tool.Tool;
import com.clicoding.tool.ToolResult;

import java.util.Map;
import java.util.Optional;

/**
 * {@code skill} 工具 —— 让<b>模型</b>按需加载技能正文。
 *
 * <p>技能有两条触发路（Day 14 的设计决定）：
 * <ul>
 *   <li><b>人触发</b>：{@code /commit-style} 斜杠命令 —— 用户明确点名</li>
 *   <li><b>模型触发</b>：本工具 —— 模型看到任务和某条技能的描述对上了，
 *       自己决定加载</li>
 * </ul>
 * 只做第一条的话，模型在自动任务里根本不知道技能的存在；
 * 只做第二条的话，用户没法强制指定用哪份指南。两条路都要。
 *
 * <h3>按需加载：卖点在"平时不占地方"</h3>
 *
 * <p>技能正文<b>不进 system prompt</b> —— 固定开销只有每个技能的
 * "名字 + 一行描述"（就是 {@link #description()} 里那几行）。
 * 用到哪条才读哪条正文，用完就走（它只进当轮工具结果，
 * 压缩时会被 {@code ConversationCompressor} 当普通历史处理）。
 * 这就是提示词工程的"懒加载"：和 Day 12 的 CLAUDE.md（每轮都发）互补 ——
 * <b>高频全局背景放说明，低频专题知识放技能</b>。
 *
 * <h3>教学点：工具描述可以是动态的</h3>
 *
 * <p>{@link #description()} 每次调用都从 {@link SkillStore} 现场生成清单，
 * 这带来一个和 Day 12（prompt 缓存）直接相关的权衡：
 * <ul>
 *   <li>好处：模型看到的清单永远和实际可用的技能一致，删技能即从描述里消失</li>
 *   <li>代价：<b>技能表一变，工具定义就变，prompt 缓存随之失效</b> ——
 *       所以 {@code SkillStore} 的技能按名字排序（输出稳定），
 *       且只在启动时扫描一次（会话中途不再变动，缓存不会被无谓打断）</li>
 * </ul>
 *
 * <p><b>无状态</b>：{@link SkillStore} 在构造时注入、装载后只读，
 * 本类没有任何可变字段 —— 满足 {@link Tool#isReadOnly()} 对线程安全的承诺
 * （它会被 {@code ToolRunner} 放进并发批）。
 */
public final class SkillTool implements Tool {

    private final SkillStore skills;

    public SkillTool(SkillStore skills) {
        this.skills = skills;
    }

    @Override
    public String name() {
        return "skill";
    }

    @Override
    public String description() {
        StringBuilder sb = new StringBuilder(
                "按需加载一份操作指南（技能）。当任务与某个技能的说明吻合时，先加载它再动手，");
        sb.append("指南内容只在这一次加载后可见。\n可用技能：\n");
        for (Skill skill : skills.all()) {
            sb.append("- ").append(skill.summary()).append('\n');
        }
        if (skills.all().isEmpty()) {
            sb.append("（当前没有可用技能）\n");
        }
        sb.append("用 name 指定技能名（如 commit-style）。");
        return sb.toString();
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return JsonSchema.object()
                .string("name", "技能名，不带斜杠，如 commit-style", true)
                .build();
    }

    @Override
    public ToolResult execute(Map<String, Object> arguments) {
        String name = String.valueOf(arguments.getOrDefault("name", "")).trim();
        if (name.isEmpty()) {
            return ToolResult.error("缺少 name 参数。可用技能：" + available());
        }
        Optional<Skill> found = skills.find(name);
        if (found.isEmpty()) {
            // 未知技能要把清单给出来 —— 模型猜不到目录里有什么，
            // 让它看着清单改参数，比让它自己瞎试省一轮
            return ToolResult.error("没有名为 " + name + " 的技能。可用技能：" + available());
        }
        Skill skill = found.get();
        // 正文原样返回 —— 技能是给模型读的操作指南，不做任何加工
        return ToolResult.ok(skill.body());
    }

    @Override
    public boolean isReadOnly() {
        // 读内存里的一份不可变清单，没有任何副作用，可以并发
        return true;
    }

    /** 渲染"可用技能"清单，用于报错信息 */
    private String available() {
        if (skills.all().isEmpty()) {
            return "（无）";
        }
        StringBuilder sb = new StringBuilder();
        for (Skill skill : skills.all()) {
            if (sb.length() > 0) {
                sb.append("、");
            }
            sb.append(skill.name());
        }
        return sb.toString();
    }
}
