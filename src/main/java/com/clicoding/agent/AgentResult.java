package com.clicoding.agent;

/**
 * Agent 循环的结束状态。
 *
 * <p><b>为什么要单独定义这么一个类型，而不是让 run() 返回 void 或 String？</b>
 *
 * <p>因为<b>循环有多种结束方式，而调用方需要区别对待</b>：
 * 正常完成要显示回答，达到轮数上限要提示"可以继续"，检测到死循环要报警。
 * 如果只返回文本，调用方就无从判断"这次结束是好事还是坏事"。
 *
 * <p>这体现一个通用原则：<b>函数要如实反映"为什么结束"，而不只是"结果是什么"</b>。
 * 一个只返回 String 的接口，把"正常回答"和"被强制中断"混成了同一种东西 ——
 * 调用方只能靠猜。
 */
public record AgentResult(Status status, String finalText, int rounds, String detail) {

    /**
     * 循环的结束原因。
     *
     * <p>用枚举而不是布尔值：布尔只能表达"成功/失败"，
     * 而这里需要区分<b>四种不同的失败</b>，它们的处置方式完全不同 ——
     * 有的可以重试，有的该报警，有的是设计使然。
     */
    public enum Status {
        /** 确定性步骤或执行工具失败，不得当成模型完成。 */
        EXECUTION_FAILED,

        /** 模型给出了最终回答，任务正常结束 —— 唯一的好结局 */
        COMPLETED,

        /** 响应被截断或未完整结束，不能据此执行工具。 */
        INCOMPLETE,

        /** 用户取消或调用线程被中断。 */
        CANCELLED,

        /** 达到轮数上限。不一定意味着失败，长任务可能真的需要更多轮 */
        MAX_ROUNDS,

        /**
         * 检测到重复调用。
         *
         * <p>模型陷入了原地打转：反复用完全相同的参数调用同一个工具。
         * 这是<b>真实会发生的失效模式</b>，通常意味着模型没读懂工具返回的错误，
         * 或者任务本身无法用现有工具完成。
         */
        LOOP_DETECTED,

        /** 上下文即将耗尽。继续下去请求会被服务端拒绝，主动停下比报错好 */
        CONTEXT_EXHAUSTED
    }

    public static AgentResult completed(String text, int rounds) {
        return new AgentResult(Status.COMPLETED, text, rounds, null);
    }

    public static AgentResult of(Status status, String text, int rounds, String detail) {
        return new AgentResult(status, text, rounds, detail);
    }

    /** 是否正常完成。调用方最常用的判断 */
    public boolean isCompleted() {
        return status == Status.COMPLETED;
    }

    /** 回答内容，null 时返回空串 */
    public String textOrEmpty() {
        return finalText == null ? "" : finalText;
    }
}
