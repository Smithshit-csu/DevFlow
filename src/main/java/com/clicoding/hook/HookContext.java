package com.clicoding.hook;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一次 hook 触发的现场信息 —— hook 能"看见"的全部内容。
 *
 * <p><b>刻意只装数据，不装行为</b>：它要被序列化成 JSON 喂给外部进程
 * （{@link CommandHook}），也要被 Java 内的 hook 实现直接读取。
 * 两条消费路径的共同需求就是"把事实说清楚"，至于 hook 拿它干什么，与本类无关。
 *
 * <p>三个工厂方法对应三个事件，构造时就把无关字段留空 ——
 * <b>不给 hook 看到"本事件不该有的信息"</b>，比事后约定"你别用那个字段"可靠。
 *
 * @param event     触发事件
 * @param toolName  工具名（工具类事件才有）
 * @param toolArgs  工具参数（已解析；{@code PostToolUse} 时是那次调用的参数）
 * @param toolResult 工具结果文本（只有 {@code POST_TOOL_USE} 有）
 * @param prompt    用户输入原文（只有 {@code USER_PROMPT_SUBMIT} 有）
 */
public record HookContext(HookEvent event, String toolName, Map<String, Object> toolArgs,
                          String toolResult, String prompt, String workflowId, String stepId,
                          String status, int attempt) {
    /** 兼容工具与普通输入事件。 */
    public HookContext(HookEvent event, String toolName, Map<String, Object> toolArgs, String toolResult, String prompt) {
        this(event, toolName, toolArgs, toolResult, prompt, null, null, null, 0);
    }
    public static HookContext workflow(HookEvent event, String workflowId, String stepId, String status, int attempt) {
        return new HookContext(event, null, Map.of(), null, null, workflowId, stepId, status, attempt);
    }
    public String matchSubject() { return toolName != null ? toolName : stepId != null ? stepId : workflowId; }

    /** 工具执行前的现场 */
    public static HookContext beforeTool(String toolName, Map<String, Object> toolArgs) {
        return withScope(new HookContext(HookEvent.PRE_TOOL_USE, toolName, snapshot(toolArgs), null, null));
    }

    /** 工具执行后的现场（不论成败，result 里是完整的结果文本） */
    public static HookContext afterTool(String toolName, Map<String, Object> toolArgs,
                                        String toolResult) {
        return withScope(new HookContext(HookEvent.POST_TOOL_USE, toolName, snapshot(toolArgs),
                toolResult, null));
    }

    /** 用户输入提交前的现场 */
    public static HookContext beforePrompt(String prompt) {
        return new HookContext(HookEvent.USER_PROMPT_SUBMIT, null, Map.of(), null, prompt);
    }
    private static HookContext withScope(HookContext context) {
        var scope = HookScope.current();
        return scope == null ? context : new HookContext(context.event(), context.toolName(), context.toolArgs(),
                context.toolResult(), context.prompt(), scope.workflowId(), scope.stepId(), scope.status(), scope.attempt());
    }

    private static Map<String, Object> snapshot(Map<String, Object> args) {
        // JSON null 合法；保持只读快照，同时让工具按各字段契约报告缺失参数。
        return args == null ? Map.of()
                : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(args));
    }

    /**
     * 序列化成给外部进程的 JSON（走 stdin）。
     *
     * <p><b>为什么走 stdin 而不是命令行参数？</b> 三个原因，每个都真实咬过人：
     * <ol>
     *   <li><b>转义地狱</b> —— 工具参数里有引号、换行、百分号时，
     *       经过 cmd.exe 再转一层几乎必然出错</li>
     *   <li><b>长度限制</b> —— Windows 命令行上限约 32K，
     *       一次 read_file 的参数加上结果文本很容易超</li>
     *   <li><b>泄露面</b> —— 命令行参数对同机其他进程可见（{@code ps}、任务管理器），
     *       stdin 是私有管道。工具结果里可能含有刚读到的密钥内容</li>
     * </ol>
     *
     * <p>字段名用 snake_case（{@code tool_name}）：外部脚本的世界里这是惯例，
     * 和 hooks.json 的配置风格保持一致。
     *
     * <p>用 LinkedHashMap 而不是 Map.of：字段顺序稳定，
     * 用户调试自己的 hook 时看到的 JSON 每次长得一样。
     */
    public String toJson() {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("event", event.wireName());
            if (workflowId != null) {
                payload.put("workflow_id", workflowId); payload.put("status", status);
                payload.put("attempt", attempt);
                if (stepId != null) payload.put("step_id", stepId);
            }
            if (toolName != null) {
                payload.put("tool_name", toolName);
            }
            if (toolArgs != null && !toolArgs.isEmpty()) {
                payload.put("tool_args", toolArgs);
            }
            if (toolResult != null) {
                payload.put("tool_result", toolResult);
            }
            if (prompt != null) {
                payload.put("prompt", prompt);
            }
            return MAPPER.writeValueAsString(payload);
        } catch (Exception e) {
            // 序列化失败不该让工具调用整个黄掉 —— 退化成只带事件名的最小 JSON，
            // hook 拿到的信息变少，但主流程照常
            return "{\"event\":\"" + event.wireName() + "\"}";
        }
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
}
