package com.clicoding.hook;

/**
 * Hook 的触发时机。
 *
 * <p>三个事件覆盖了用户最想插手的三个断面：
 *
 * <table border="1">
 *   <tr><th>事件</th><th>时机</th><th>典型用途</th></tr>
 *   <tr><td>{@link #PRE_TOOL_USE}</td><td>工具执行前（权限检查之前）</td>
 *       <td>把关：禁止动某些文件、先做静态检查</td></tr>
 *   <tr><td>{@link #POST_TOOL_USE}</td><td>工具执行后（不论成败）</td>
 *       <td>增强：自动格式化、跑测试、发通知</td></tr>
 *   <tr><td>{@link #USER_PROMPT_SUBMIT}</td><td>用户输入进入对话之前</td>
 *       <td>输入侧把关：敏感词、拼写检查</td></tr>
 * </table>
 *
 * <p><b>为什么只有这三个？</b> 事件是承诺 —— 每加一个事件，
 * 所有 hook 实现都要考虑"我在不在乎它"，用户配置里也会多一种写错的可能。
 * 先把最常用的三个做扎实，比铺开十个半成品更有价值。
 * （业界还有 SessionStart / Stop / PreCompact 等更多事件，需要时按同样方式加枚举常量即可。）
 *
 * <p><b>wireName 对齐业界写法</b>（{@code PreToolUse} 而不是 {@code PRE_TOOL_USE}）：
 * 用户的 hooks.json 是照着生态里的文档写的，配置文件里的字符串
 * <b>能直接复制粘贴</b>比"风格纯粹"更值钱 —— 这和 Day 12 的 {@code CLAUDE.md}
 * 沿用原名是同一个理由。
 */
public enum HookEvent {

    PRE_TOOL_USE("PreToolUse"),
    POST_TOOL_USE("PostToolUse"),
    USER_PROMPT_SUBMIT("UserPromptSubmit"),
    WORKFLOW_START("WorkflowStart"),
    WORKFLOW_END("WorkflowEnd"),
    STEP_START("StepStart"),
    STEP_PASSED("StepPassed"),
    STEP_BLOCKED("StepBlocked");

    private final String wireName;

    HookEvent(String wireName) {
        this.wireName = wireName;
    }

    /** 配置文件里写的那个名字 */
    public String wireName() {
        return wireName;
    }

    /**
     * 从配置文件里的名字解析。认不出返回 null，由调用方决定怎么报错 ——
     * 解析层不决定失败方向，那属于装载策略。
     */
    public static HookEvent fromWireName(String name) {
        if (name == null) {
            return null;
        }
        for (HookEvent event : values()) {
            if (event.wireName.equalsIgnoreCase(name.trim())) {
                return event;
            }
        }
        return null;
    }

    /**
     * 这个事件"拦下来"意味着什么 —— 决定了 hook 自身故障时的失败方向。
     *
     * <p>{@code PRE_TOOL_USE} 是<b>把关</b>：hook 在场就是用户设的关卡，
     * "关卡坏了"绝不等于"关卡撤了"，所以故障时必须拦（fail-closed）。
     *
     * <p>另外两个是<b>通知 / 增强</b>：工具已经执行完、或输入只是还没发出去，
     * 故障时放行只损失一个附带动作，拦下来却会挡住用户的正常工作（fail-open）。
     */
    public boolean failClosedOnFault() {
        return this == PRE_TOOL_USE || this == WORKFLOW_START || this == STEP_START;
    }
}
