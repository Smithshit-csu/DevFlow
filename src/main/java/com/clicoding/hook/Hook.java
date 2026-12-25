package com.clicoding.hook;

/**
 * 钩子契约 —— 在 Agent 生命周期的断面上插入用户自己的动作。
 *
 * <p><b>这是观察者模式的第三次应用</b>（前两次：{@code AgentListener} 通知界面、
 * {@code MessageSink} 通知落盘）。区别在于那两个是"事后得知"，
 * 而 hook <b>能改变流程</b>（拦截）—— 所以它的返回值是 {@link HookDecision} 而不是 void。
 *
 * <p><b>分两层的原因</b>（Day 14 的设计决策）：
 * <ul>
 *   <li><b>本接口</b> —— Java 侧的扩展点。测试里可以用假 hook 验证调度逻辑，
 *       将来想内置"自动格式化"这类功能也从这里接</li>
 *   <li><b>{@link CommandHook}</b> —— 跑外部命令的通用实现。
 *       用户改 hooks.json 就能挂动作（格式化、跑测试、发通知），
 *       <b>不用改 Java 代码、不用重新编译</b></li>
 * </ul>
 *
 * <p>两层的意义：接口保证"hook 的调度逻辑"和"hook 干什么"彻底解耦 ——
 * {@link HookRunner} 对 {@code CommandHook} 一无所知，它只知道有人实现了本接口。
 */
public interface Hook {

    /** 这个 hook 在哪个事件上触发 */
    HookEvent event();

    /**
     * 这次事件它关心吗 —— 就是配置里的 {@code matcher}。
     *
     * <p>对工具类事件，匹配的是工具名；对 {@code USER_PROMPT_SUBMIT}，
     * 没有工具名，约定"匹配一切"（matcher 只能是 {@code *} 或省略）。
     */
    boolean matches(HookContext context);

    /**
     * 执行钩子动作。
     *
     * <p><b>约定：可预期的判断结果走返回值，hook 自身故障走 {@link HookDecision#fault}。</b>
     * 抛出的异常由 {@link HookRunner} 兜底并按"故障"处理 ——
     * 和 {@code Tool.execute} 同一个理由：横切的异常兜底该在边界处统一做。
     */
    HookDecision run(HookContext context);
}
