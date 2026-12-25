package com.clicoding.trace;

import java.time.Instant;
import java.util.*;

/** 主任务、虚拟线程和子 Agent 共用的轨迹作用域，以不可变父上下文关联并发步骤。 */
public final class Trace {
    private static final InheritableThreadLocal<Context> CURRENT = new InheritableThreadLocal<>();
    private Trace() {}
    private record Context(TraceLog log, String runId, String spanId) {}

    /** 显式绑定记录器，关闭后恢复调用方现场，便于测试及多个任务隔离。 */
    public static final class Binding implements AutoCloseable {
        private final Context before;
        private Binding(TraceLog log) { before = CURRENT.get(); CURRENT.set(new Context(log, null, null)); }
        @Override public void close() { if (before == null) CURRENT.remove(); else CURRENT.set(before); }
    }
    public static Binding bind(TraceLog log) { return new Binding(log); }
    public static TraceLog currentLog() { return CURRENT.get() == null ? null : CURRENT.get().log(); }
    public static Span span(String kind, Map<String,Object> attributes) { return new Span(kind, attributes); }

    /** 单步生命周期，异常路径默认 error，调用方只有确认完成后才标为成功。 */
    public static final class Span implements AutoCloseable {
        private final Context before = CURRENT.get();
        private final Context context;
        private final String kind;
        private final long started = System.nanoTime();
        private final Map<String,Object> attrs = new LinkedHashMap<>();
        private String status = "error";
        private boolean closed;
        private Span(String kind, Map<String,Object> attributes) {
            this.kind = kind;
            attrs.putAll(attributes);
            context = before == null ? null : new Context(before.log(), before.runId() == null
                    ? UUID.randomUUID().toString() : before.runId(), UUID.randomUUID().toString());
            if (context != null) { CURRENT.set(context); emit("start"); }
        }
        public void finish(String status, Map<String,Object> values) { this.status = status; attrs.putAll(values); }
        public String runId() { return context == null ? "" : context.runId(); }
        private void emit(String phase) {
            Map<String,Object> event = new LinkedHashMap<>();
            event.put("time", Instant.now().toString()); event.put("runId", context.runId());
            event.put("spanId", context.spanId()); event.put("parentSpanId", before.spanId());
            event.put("kind", kind); event.put("phase", phase);
            event.put("attributes", Map.copyOf(attrs));
            if (phase.equals("end")) { event.put("status", status); event.put("durationMillis", (System.nanoTime()-started)/1_000_000); }
            context.log().append(event);
        }
        @Override public void close() {
            if (closed) return;
            closed = true;
            if (context != null) emit("end");
            if (before == null) CURRENT.remove(); else CURRENT.set(before);
        }
    }
}
