package com.clicoding.tool;

/**
 * 向用户征求许可。
 *
 * <p><b>为什么做成函数式接口，而不是让权限管理器直接读 {@code System.in}？</b>
 *
 * <p>因为分层。权限<b>决策逻辑</b>（什么时候该问、什么模式放行什么）
 * 是纯逻辑，可以脱离终端测试；而<b>怎么问</b>是交互细节，
 * 属于 {@code cli} 层 —— 那里才有 JLine、有彩色输出、有行编辑。
 *
 * <p>抽成接口后：
 * <pre>
 *   DefaultPermissionManager（tool 包，纯逻辑）
 *            │ 调用
 *            ▼
 *   PermissionPrompter（接口）
 *            ▲ 实现
 *            │
 *   Repl（cli 包，负责交互）
 * </pre>
 * 依赖方向仍然是自上而下的，没有出现 {@code tool → cli} 的反向依赖 ——
 * 和 {@code AgentListener}、{@code LlmProvider} 是同一个手法。
 *
 * <p>顺带的好处：测试时可以塞一个"总是回答允许"或"总是拒绝"的假实现，
 * 覆盖三种选择分支，不需要真的敲键盘。
 */
@FunctionalInterface
public interface PermissionPrompter {

    /**
     * 询问用户是否允许这次操作。
     *
     * @param tool          即将执行的工具
     * @param actionSummary 这次操作的人类可读摘要（由 {@link Tool#describeAction} 生成）
     * @return 用户的选择
     */
    Answer prompt(Tool tool, String actionSummary);

    /**
     * 用户的三种回答。
     *
     * <p>{@link #ALLOW_SESSION} 是<b>便利性和安全性的折中</b>：
     * 逐次确认最安全，但一个改 20 个文件的任务要按 20 次；
     * 全部放行最方便，但等于关掉了防护。
     *
     * <p>会话级授权让用户可以在"我看明白这个工具在干什么了"之后松手 ——
     * 同时把风险<b>限制在本次会话内</b>，程序一退出就恢复默认。
     */
    enum Answer {

        /** 只允许这一次 */
        ALLOW_ONCE,

        /**
         * 本次会话内，这个工具的后续调用都不再询问。
         *
         * <p>注意它的粒度是<b>工具</b>而不是具体命令 ——
         * 也就是说对 {@code bash} 选了"总是允许"之后，
         * 后续任何命令都不会再问，包括危险的。所以提示界面必须把这一点说清楚，
         * 让用户是在<b>知情</b>的前提下做这个选择。
         */
        ALLOW_SESSION,

        /** 拒绝这次操作 */
        DENY
    }
}
