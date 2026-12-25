package com.clicoding.artifact;

/** 在工具执行作用域内捕获原始结果，普通工具不必依赖具体存储实现。 */
public final class Artifacts {
    private static final InheritableThreadLocal<ArtifactStore> STORE=new InheritableThreadLocal<>();
    private static final ThreadLocal<Call> CALL=new ThreadLocal<>();
    private Artifacts() {}
    private record Call(String tool,String id,boolean streaming) {}
    /** 绑定一次应用生命周期，子 Agent 的虚拟线程继承同一仓库。 */
    public static final class Binding implements AutoCloseable {
        private final ArtifactStore before=STORE.get();
        private Binding(ArtifactStore store) { STORE.set(store); }
        @Override public void close() { if(before==null) STORE.remove(); else STORE.set(before); }
    }
    /** 单次工具现场，防止嵌套 task 覆盖父工具的来源信息。 */
    public static final class Scope implements AutoCloseable {
        private final Call before=CALL.get();
        private Scope(String tool,String id) { CALL.set(new Call(String.valueOf(tool),String.valueOf(id),false)); }
        @Override public void close() { if(before==null) CALL.remove(); else CALL.set(before); }
    }
    public static Binding bind(ArtifactStore store) { return new Binding(store); }
    public static Scope call(String tool,String id) { return new Scope(tool,id); }
    public static ArtifactStore store() { return STORE.get(); }
    public static String capture(String text) {
        Call call=CALL.get();
        if(text==null) return "";
        if(STORE.get()==null || call==null || call.streaming() || call.tool().equals("read_artifact") || call.tool().equals("search_artifact")) return text;
        return STORE.get().save(call.tool(),call.id(),text)+text;
    }
    public static ArtifactStore.Capture stream() {
        Call call=CALL.get();
        if(STORE.get()==null || call==null) return null;
        CALL.set(new Call(call.tool(),call.id(),true));
        try { return STORE.get().open(call.tool(),call.id()); }
        catch(java.io.IOException e) { return null; }
    }
}
