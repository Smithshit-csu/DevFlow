package com.clicoding.hook;

/** 将工作流来源传给工具虚拟线程及子 Agent，底层只保存原始元数据，不依赖编排层。 */
public final class HookScope {
    private static final InheritableThreadLocal<Context> CURRENT = new InheritableThreadLocal<>();
    private HookScope() {}
    /** 不可变上下文可被工具执行线程安全继承。 */
    public record Context(String workflowId, String stepId, String status, int attempt) {}
    public static Context current() { return CURRENT.get(); }
    public static Binding bind(String workflow, String step, String status, int attempt) {
        return new Binding(new Context(workflow, step, status, attempt));
    }
    /** 关闭后恢复调用方，避免连续步骤及普通聊天共享错误来源。 */
    public static final class Binding implements AutoCloseable {
        private final Context previous = CURRENT.get();
        private boolean closed;
        private Binding(Context context) { CURRENT.set(context); }
        @Override public void close() {
            if (closed) return;
            closed = true;
            if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
        }
    }
}
