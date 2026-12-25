package com.clicoding.cli.command;

import com.clicoding.cli.Repl;
import com.clicoding.skill.Skill;

/**
 * 单个技能对应的斜杠命令（如 {@code /commit-style}）。
 *
 * <p>一个 skill 一个命令对象 —— <b>加技能 = 丢一个 Markdown 文件 + Main 里多注册一行</b>，
 * 和"加工具 = 注册一行"完全对称。命令的 description 就是 frontmatter 里的描述，
 * 所以 {@code /help} 自动多出一行，不用改任何帮助代码。
 *
 * <p>触发本身只做一件事：把技能正文交给 {@link Repl#queueSkill(Skill)}，
 * <b>注入下一条用户消息</b>而不是立刻发给模型。
 * 理由：技能是"给下一个任务的背景"，用户敲完 {@code /commit-style}
 * 通常紧接着就想说"帮我提交" —— 拼进同一条消息，比单独烧一轮模型调用更省。
 */
public final class SkillCommand implements Command {

    private final Skill skill;

    public SkillCommand(Skill skill) {
        this.skill = skill;
    }

    @Override
    public String name() {
        return skill.commandName();
    }

    @Override
    public String description() {
        return skill.description();
    }

    @Override
    public void execute(String args, Repl repl) {
        repl.queueSkill(skill);
    }
}
