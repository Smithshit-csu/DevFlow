package com.clicoding.cli.command;

import com.clicoding.cli.Repl;
import com.clicoding.skill.SkillStore;

/**
 * {@code /skills} —— 列出全部已加载的技能。
 *
 * <p>技能是"丢进目录就生效"的数据，用户很容易忘记自己挂了什么、
 * 或者不知道某个技能到底是项目级还是用户级的 —— 这条命令把
 * <b>名字、描述、来源文件</b>一次亮出来。
 *
 * <p>技能清单来自构造注入的 {@link SkillStore}（组合根在 Main 里扫好交进来），
 * 不在 execute 时现扫 —— 列表展示应当和 {@code /skill-name} 实际加载的
 * 那一份是同一份，避免"看到的和用到的不是一回事"。
 */
public final class SkillsCommand implements Command {

    private final SkillStore skills;

    public SkillsCommand(SkillStore skills) {
        this.skills = skills;
    }

    @Override
    public String name() {
        return "/skills";
    }

    @Override
    public String description() {
        return "列出已加载的技能";
    }

    @Override
    public void execute(String args, Repl repl) {
        repl.out().skills(skills);
    }
}
