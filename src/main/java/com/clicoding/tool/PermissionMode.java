package com.clicoding.tool;

/**
 * 权限模式 —— 决定 Agent 能在多大程度上自作主张。
 *
 * <p><b>三种模式的取舍</b>：
 * <table border="1">
 *   <tr><th>模式</th><th>只读工具</th><th>有副作用的工具</th><th>适用场景</th></tr>
 *   <tr><td>{@link #ASK}</td><td>放行</td><td><b>逐次确认</b></td><td>默认。在便利和安全之间取平衡</td></tr>
 *   <tr><td>{@link #AUTO}</td><td>放行</td><td>放行</td><td>信任的环境：CI、一次性容器、纯沙箱</td></tr>
 *   <tr><td>{@link #READ_ONLY}</td><td>放行</td><td><b>直接拒绝</b></td><td>只想让它"看看"：代码审查、答疑、探索陌生项目</td></tr>
 * </table>
 *
 * <p><b>为什么默认是 ASK 而不是 AUTO？</b>
 * 因为默认值会被绝大多数人接受并使用。选 AUTO 意味着
 * "一个新用户第一次运行程序，Agent 就能在没有任何提示的情况下删掉他的文件"——
 * 这个失败代价是不可逆的。
 *
 * <p>反过来，ASK 的代价只是"多点几次确认"。
 * <b>在不可逆的代价和一点点麻烦之间，永远选后者。</b>
 * （和 Day 3 的上下文窗口保守取值、Day 4 的 isReadOnly 默认 false 是同一条原则。）
 *
 * <p><b>为什么默认也不是 READ_ONLY？</b>
 * 那样 Agent 的核心价值（改代码）就没了。
 * <b>安全设计的目的是"让危险可控"，不是"消灭危险"</b>——
 * 后者会把工具变得没用。
 */
public enum PermissionMode {

    /** 有副作用的操作逐次询问用户。默认 */
    ASK("ask"),

    /** 全部放行。危险，仅用于可信任或可抛弃的环境 */
    AUTO("auto"),

    /** 只允许只读操作，写/执行一律拒绝 */
    READ_ONLY("read-only");

    private final String wireName;

    PermissionMode(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    /**
     * 合法取值与别名的对照表。
     *
     * <p>抽成表而不是写在 {@code switch} 里，是为了让"解析"和"校验"
     * （{@link #isKnown}）共用同一份定义 —— 否则两处会逐渐长歪。
     */
    private static final java.util.Map<String, PermissionMode> ALIASES = java.util.Map.ofEntries(
            java.util.Map.entry("ask", ASK),
            java.util.Map.entry("auto", AUTO),
            java.util.Map.entry("yolo", AUTO),
            java.util.Map.entry("bypass", AUTO),
            java.util.Map.entry("all", AUTO),
            java.util.Map.entry("read-only", READ_ONLY),
            java.util.Map.entry("readonly", READ_ONLY),
            java.util.Map.entry("plan", READ_ONLY),
            java.util.Map.entry("ro", READ_ONLY)
    );

    /**
     * 从字符串解析。
     *
     * <p>刻意做得<b>宽容</b>：接受几种常见别名，认不出时回落到 {@link #ASK} 而不抛异常。
     *
     * <p>理由和 Day 7 的"环境描述"一样 —— 这个值可能来自命令行、环境变量或配置文件，
     * 用户写 {@code readonly}、{@code read_only}、{@code plan} 都可能。
     * 因为拼写差异就让程序起不来，是糟糕的体验。
     *
     * <p><b>但"宽容"不等于"静默"。</b> 认不出时回落是合理的，
     * <b>不告诉用户就不合理了</b>：用户想写 {@code read-only} 却拼成 {@code readonly!}，
     * 落到 ASK 之后他会以为自己已被只读保护，实际 Agent 开始弹确认 ——
     * 而手快的回车就直接执行了写操作。
     *
     * <p>所以调用方应该配合 {@link #isKnown} 在启动时给出警告。
     * <b>安全配置上的静默降级不该存在。</b>
     */
    public static PermissionMode fromString(String value) {
        if (value == null || value.isBlank()) {
            return ASK;
        }
        return ALIASES.getOrDefault(normalize(value), ASK);
    }

    /**
     * 这个字符串是否是<b>本枚举认识的取值</b>。
     *
     * <p>为空视为"已知"（表示用户没配置，走默认值，不算写错）。
     * 返回 {@code false} 才说明用户写了什么但拼错了。
     */
    public static boolean isKnown(String value) {
        if (value == null || value.isBlank()) {
            return true;
        }
        return ALIASES.containsKey(normalize(value));
    }

    /** 所有合法取值的展示串，用于错误提示 */
    public static String knownValues() {
        return "ask / auto / read-only";
    }

    private static String normalize(String value) {
        return value.trim().toLowerCase().replace('_', '-');
    }
}
