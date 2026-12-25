package com.clicoding.tool;

/**
 * 权限管理器 —— Agent 执行任何有副作用操作前的<b>唯一关卡</b>。
 *
 * <p><b>【核心设计】为什么这一层必须挂在 {@link ToolRegistry} 上？</b>
 *
 * <p>因为那是<b>执行路径</b>，而不是界面。
 *
 * <p>如果审批做在 Repl 里（比如"模型请求工具时弹个确认框"），
 * 看起来很自然，但它有一个致命缺陷：<b>任何一个新调用方都能绕过它</b>。
 * 将来加个子 Agent（Day 13）、加个批处理模式、写个测试直接调 ToolRegistry ——
 * 那些路径上都没有确认框，于是它们全都能静默执行危险操作。
 *
 * <p><b>安全机制一旦可以被绕过，就等于不存在。</b>
 * 所以关卡必须设在"所有执行都必经"的地方：
 * <pre>
 *   模型请求 → AgentLoop → ToolRegistry.execute() → 权限检查 ← 【就在这里】
 *                                   │
 *                                   └→ Tool.execute() → 真实的副作用
 * </pre>
 * 只要经过 ToolRegistry，就必然过检查；想过检查就没有别的路可走。
 *
 * <p><b>面试点：这叫什么？</b>
 * 这是<b>收窄入口</b>（Choke Point）的思路 ——
 * 与其在十個地方各加一道检查（漏一个就完蛋），
 * 不如把危险能力收敛到唯一入口，在那里统一把关。
 * 数据库的"所有访问走 DAO 层"、操作系统内核的 syscall 边界，都是同一个思路。
 */
public interface PermissionManager {

    /**
     * 请求执行许可。
     *
     * <p>调用方<b>必须</b>在真正执行前调用它，并且严格遵守返回结论。
     *
     * <p><b>三个判断维度缺一不可</b>：
     * <ul>
     *   <li>{@code tool} 回答"<b>用什么</b>做"</li>
     *   <li>{@code arguments} 回答"<b>怎么做</b>" —— 有些工具的只读与否
     *       <b>取决于参数</b>（{@code task(mode=full)}），只看工具会漏掉它们</li>
     *   <li>{@code targetPaths} 回答"<b>对哪里</b>做" —— 只看工具会漏掉
     *       "只读工具读取工作目录外的敏感文件"这条绕过路径</li>
     * </ul>
     *
     * <p>{@code arguments} 是第六轮审查补上的：那次发现 {@code task(mode=full)}
     * 被当成只读调用放行、并发执行，静默覆盖了别的写操作。
     * <b>根因是用"工具级别"的属性回答了一个"每次调用都不同"的问题</b> ——
     * 修法是把这个维度补进来，而不是在权限层特判某个工具名。
     *
     * @param tool          即将执行的工具
     * @param actionSummary 这次操作的人类可读摘要，用于提示用户
     * @param targetPaths   这次操作会触及的路径（原始字符串，未解析）；
     *                      空列表表示不涉及文件或无法静态分析
     * @param arguments     本次调用的参数（已解析）；判定"这次是否只读"时需要它
     * @return 放行或拒绝
     */
    PermissionDecision request(Tool tool, String actionSummary,
                               java.util.List<String> targetPaths,
                               java.util.Map<String, Object> arguments);
}
