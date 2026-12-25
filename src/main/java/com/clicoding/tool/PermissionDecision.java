package com.clicoding.tool;

/**
 * 一次权限检查的结论。
 *
 * <p>只有两种结果：放行、或拒绝并说明原因。
 *
 * <p><b>为什么拒绝必须带原因？</b>
 * 因为这个结论会<b>作为工具结果回传给模型</b>（见 {@code ToolRegistry}）。
 * 模型需要知道"为什么被拒"，才能做出合理的应对：
 * <ul>
 *   <li>"用户拒绝执行 rm -rf" → 换个思路，别硬来</li>
 *   <li>"当前是只读模式" → 告诉用户改配置，而不是反复重试</li>
 * </ul>
 * 如果只说"操作失败"，模型多半会原地重试同样的调用 ——
 * 正好撞上 Day 5 的循环检测，任务直接中断。
 *
 * <p>这又是那条贯穿全项目的原则：<b>错误信息是写给模型的，不是写给人看的。</b>
 */
public record PermissionDecision(boolean allowed, String reason) {

    private static final PermissionDecision ALLOW = new PermissionDecision(true, null);

    public static PermissionDecision allow() {
        return ALLOW;
    }

    /**
     * 拒绝并说明原因。
     *
     * <p>原因应当是<b>可执行</b>的 —— 不只是"不行"，而是"不行，你可以这样"。
     */
    public static PermissionDecision deny(String reason) {
        return new PermissionDecision(false, reason);
    }

    /** 拒绝原因，允许时为 null */
    public String reasonOrEmpty() {
        return reason == null ? "" : reason;
    }
}
