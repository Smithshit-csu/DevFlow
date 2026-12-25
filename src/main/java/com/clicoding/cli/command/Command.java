package com.clicoding.cli.command;

import com.clicoding.cli.Repl;

import java.util.List;

/**
 * 斜杠命令契约 —— 一条命令就是一个对象（命令模式）。
 *
 * <p><b>它替换掉的是 {@code Repl.handleCommand} 里那个硬编码 switch。</b>
 * 那个 switch 的问题不在"能跑"，而在"加一条命令要改三个地方"
 * （switch 分支、{@code Output.help} 的说明、可能还有新的私有方法）——
 * 每一处都可能忘，而忘了不报错，只是命令默默不存在。
 *
 * <p>对象化之后，加命令 = <b>写一个小类 + 在 Main 注册一行</b>，
 * 和"加工具 = 注册一行"（Day 4）完全对称。{@code /help} 的说明
 * 由 {@link CommandRegistry} 从 {@link #description()} 自动汇总 ——
 * <b>帮助和实现来自同一个对象，结构上不可能再不同步。</b>
 *
 * <p><b>命令无状态，{@link Repl} 在执行时才传入。</b>
 * 这带来一个实际收益：Main 可以在 Repl 创建<b>之前</b>就注册好所有命令
 * （组合根里"加工具、加 hook、加技能、加命令"排在一起）——
 * 命令对象只在 {@code execute} 那一刻才碰现场状态。
 *
 * <p><b>为什么 execute 接受的是 {@code Repl} 而不是一个抽象上下文？</b>
 * 命令是纯界面层的东西（它只会被 {@code Repl} 的主循环调用），
 * 不存在"脱离终端测试命令逻辑"的需求 —— 需要测试的是 {@link CommandRegistry}
 * 的注册/分发/帮助生成，那些用假命令就能测。
 * 为分层而分层，只会多出一个谁也不实现第二遍的接口。
 */
public interface Command {

    /**
     * 命令名（含斜杠），如 {@code "/help"}。
     *
     * <p>注册表按<b>小写</b>匹配（用户输入 {@code /HELP} 也能命中），
     * 所以名字里不要用大写字母。
     */
    String name();

    /** 一句话说明"这条命令干什么" —— /help 直接展示它 */
    String description();

    /**
     * 参数用法提示，如 {@code "/resume [序号或id]"}。无参数命令返回 {@code name()} 即可。
     * 单独一个方法而不是拼进 description：帮助里要分两列排版，混在一起排不齐。
     */
    default String usage() {
        return name();
    }

    /**
     * 别名（如 {@code /quit} 之于 {@code /exit}）。
     *
     * <p>别名和正名<b>指向同一个对象</b>，注册表一并登记 ——
     * 于是帮助里只出现一行，行为却有多个入口。
     */
    default List<String> aliases() {
        return List.of();
    }

    /**
     * 执行命令。
     *
     * <p>实现约定：命令的失败（会话文件读不出来、序号越界……）
     * <b>直接向用户说明，不抛异常</b> —— 命令是用户敲进去的一句话，
     * 一个异常堆栈砸出来只会把终端搞得更乱。
     *
     * @param args 命令名之后的全部剩余文本（未拆分；各命令按自己的语法再分）
     * @param repl 现场：输出、会话、工具表都在它身上
     */
    void execute(String args, Repl repl);
}
