package com.clicoding.config;

/**
 * 应用配置 —— 不可变数据载体。
 *
 * <p>为什么用 record 而不是普通类？
 * <ul>
 *   <li>配置天然是"值对象"：一旦加载完成就不该被修改，避免运行期被意外篡改</li>
 *   <li>record 自动生成构造器、getter、equals/hashCode/toString，且字段隐式 final</li>
 *   <li>不可变对象天然线程安全，后续多线程执行工具时无需加锁</li>
 * </ul>
 *
 * <p>注意"紧凑构造器"（compact constructor）：不写参数列表，可直接对参数重新赋值，
 * 用于做归一化和校验，是 Java 16+ 的语法。
 */
public record AppConfig(
        String apiKey,
        String baseUrl,
        String model,
        int maxTokens,
        double temperature,
        boolean stream,
        String permission,

        /** 是否把会话写入磁盘（Day 10）。默认开启 */
        boolean sessionEnabled,

        /**
         * 要恢复的会话 id；{@code null} 表示开新会话。
         *
         * <p><b>空串是一个有意义的取值</b>：表示"要恢复，但让用户挑一个"。
         * 对应命令行里不带值的 {@code --resume} ——
         * 用户表达了"我想接着上次干"这个意图，但没记住 id。
         *
         * <p>用 {@code String} 而不是先解析成会话对象，理由和 {@link #permission} 一样：
         * <b>配置层不该认识会话这个业务概念</b>，它只负责把用户写的东西原样搬到上层。
         */
        String resume,

        /**
         * 上下文压缩方式（Day 11）：{@code llm}（默认，质量高）或 {@code rule}（零成本）。
         *
         * <p>和 {@link #permission} 一样存原始字符串、由用它的那一层解释 ——
         * 配置层不该认识"压缩器"这个业务概念。
         */
        String compaction,
        int maxRounds,
        int planMaxRounds,
        int subAgentMaxRounds
) {
    public static final int DEFAULT_MAX_ROUNDS = 30;
    public static final int DEFAULT_PLAN_MAX_ROUNDS = 20;
    public static final int DEFAULT_SUB_AGENT_MAX_ROUNDS = 20;

    /** 兼容引入子任务预算之前的构造入口。 */
    public AppConfig(String apiKey, String baseUrl, String model, int maxTokens, double temperature,
                     boolean stream, String permission, boolean sessionEnabled, String resume, String compaction,
                     int maxRounds, int planMaxRounds) {
        this(apiKey, baseUrl, model, maxTokens, temperature, stream, permission, sessionEnabled, resume,
                compaction, maxRounds, planMaxRounds, DEFAULT_SUB_AGENT_MAX_ROUNDS);
    }

    /** 保留旧构造入口，已有调用使用新的默认预算。 */
    public AppConfig(String apiKey, String baseUrl, String model, int maxTokens, double temperature,
                     boolean stream, String permission, boolean sessionEnabled, String resume, String compaction) {
        this(apiKey, baseUrl, model, maxTokens, temperature, stream, permission, sessionEnabled, resume,
                compaction, DEFAULT_MAX_ROUNDS, DEFAULT_PLAN_MAX_ROUNDS);
    }

    /** 默认指向 DeepSeek，国内可直连；换成任意 OpenAI 兼容服务只需改 baseUrl */
    public static final String DEFAULT_BASE_URL = "https://api.deepseek.com/v1";
    public static final String DEFAULT_MODEL = "deepseek-chat";

    /** 默认权限模式：有副作用的操作逐次确认 */
    public static final String DEFAULT_PERMISSION = "ask";

    /**
     * 默认压缩方式：用模型生成摘要。
     *
     * <p>为什么默认选更贵的那个？因为<b>摘要质量直接决定压缩之后还能不能接着干活</b> ——
     * 规则摘要给出的流水账，模型读完可能仍然不知道"接下来该做什么"，
     * 于是用户不得不把需求重讲一遍，那压缩就白做了。
     *
     * <p>想省钱的用户可以用 {@code --compact=rule} 显式切换。
     */
    public static final String DEFAULT_COMPACTION = "llm";

    public AppConfig {
        maxRounds = roundBudget(maxRounds, 1, DEFAULT_MAX_ROUNDS, "maxRounds");
        planMaxRounds = roundBudget(planMaxRounds, 2, DEFAULT_PLAN_MAX_ROUNDS, "planMaxRounds");
        subAgentMaxRounds = roundBudget(subAgentMaxRounds, 1, DEFAULT_SUB_AGENT_MAX_ROUNDS, "subAgentMaxRounds");
        // 紧凑构造器：这里对传入参数做的修改，会作用到最终字段上
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = DEFAULT_BASE_URL;
        }
        // 去掉末尾斜杠，避免拼接 URL 时出现 "//chat/completions"
        baseUrl = baseUrl.replaceAll("/+$", "");

        if (model == null || model.isBlank()) {
            model = DEFAULT_MODEL;
        }
        if (maxTokens <= 0) {
            maxTokens = 4096;
        }
        // 温度：0 最确定，2 最随机。编程任务通常取低值保证稳定
        if (!Double.isFinite(temperature) || temperature < 0 || temperature > 2) {
            temperature = 0.0;
        }
        if (permission == null || permission.isBlank()) {
            permission = DEFAULT_PERMISSION;
        }
        if (compaction == null || compaction.isBlank()) {
            compaction = DEFAULT_COMPACTION;
        }
    }

    private static int roundBudget(int value, int min, int fallback, String name) {
        if (value >= min && value <= 200) return value;
        System.err.println("[warn] " + name + " 必须为 " + min + "~200，已使用默认值 " + fallback);
        return fallback;
    }

    /** 用模型生成摘要（默认） */
    public boolean usesLlmCompaction() {
        return !"rule".equalsIgnoreCase(compaction);
    }

    /** 用户是否要求恢复会话（无论有没有指定具体 id） */
    public boolean resumeRequested() {
        return resume != null;
    }

    /** 要求恢复，但没指定 id —— 需要列出会话让用户挑 */
    public boolean resumeNeedsPick() {
        return resume != null && resume.isBlank();
    }

    /**
     * 权限模式的原始字符串。
     *
     * <p><b>【设计说明】为什么这里是 String 而不是 {@code PermissionMode} 枚举？</b>
     *
     * <p>因为那会导致 {@code config} 包依赖 {@code tool} 包。
     * 配置层是基础设施，工具层是业务逻辑 —— 让基础设施去引用业务枚举，
     * 依赖方向是反的。反过来把枚举定义在 config 包、让 tool 去依赖它，
     * 又会把"工具的权限概念"绑死在配置层上。
     *
     * <p>所以这里只存原始字符串，<b>由需要它的那一层自己解释</b>：
     * {@code Main} 构造 {@code PermissionMode} 时做一次解析。
     * 代价是类型安全性略低（配置里可能写错值），但
     * {@code PermissionMode.fromString} 做了宽容处理，
     * 认不出时回落到最安全的 {@code ask}，不会因为拼写问题出事故。
     *
     * <p>这类"两个模块都不想互相依赖"的情况，标准解法就是
     * <b>把共享的数据降级成原语</b>（字符串、数字），在边界处转换。
     */
    public String permission() {
        return permission;
    }

    /** API Key 是否已配置 */
    public boolean hasApiKey() {
        return apiKey != null && !apiKey.isBlank();
    }

    /**
     * 脱敏后的 Key，用于打印给用户看。
     * 安全实践：日志里永远不要出现完整密钥。
     */
    public String maskedApiKey() {
        if (!hasApiKey()) {
            return "(未配置)";
        }
        if (apiKey.length() <= 8) {
            return "****";
        }
        return apiKey.substring(0, 4) + "****" + apiKey.substring(apiKey.length() - 4);
    }

    /** 拼接出完整的对话补全接口地址 */
    public String chatCompletionsUrl() {
        return baseUrl + "/chat/completions";
    }

    // ---------- Builder：字段多的时候比层层构造可读性好得多 ----------

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String apiKey;
        private String baseUrl;
        private String model;
        private int maxTokens;
        private double temperature;

        /** 默认开启流式 —— 它是这个项目里体验提升最明显的一个改动 */
        private boolean stream = true;

        /** 默认逐次确认 —— 默认值会被绝大多数人接受，所以必须选安全的那个 */
        private String permission = DEFAULT_PERMISSION;

        /** 默认保存会话：会话记录是纯收益（崩溃后能接着干），没有理由默认关闭 */
        private boolean sessionEnabled = true;

        private String resume;

        private String compaction = DEFAULT_COMPACTION;
        private int maxRounds = DEFAULT_MAX_ROUNDS;
        private int planMaxRounds = DEFAULT_PLAN_MAX_ROUNDS;
        private int subAgentMaxRounds = DEFAULT_SUB_AGENT_MAX_ROUNDS;
        public Builder subAgentMaxRounds(int v) { subAgentMaxRounds = v; return this; }

        public Builder maxRounds(int v) { maxRounds = v; return this; }
        public Builder planMaxRounds(int v) { planMaxRounds = v; return this; }

        public Builder apiKey(String v) {
            this.apiKey = v;
            return this;
        }

        public Builder baseUrl(String v) {
            this.baseUrl = v;
            return this;
        }

        public Builder model(String v) {
            this.model = v;
            return this;
        }

        public Builder maxTokens(int v) {
            this.maxTokens = v;
            return this;
        }

        public Builder temperature(double v) {
            this.temperature = v;
            return this;
        }

        public Builder stream(boolean v) {
            this.stream = v;
            return this;
        }

        public Builder permission(String v) {
            this.permission = v;
            return this;
        }

        public Builder sessionEnabled(boolean v) {
            this.sessionEnabled = v;
            return this;
        }

        public Builder resume(String v) {
            this.resume = v;
            return this;
        }

        public Builder compaction(String v) {
            this.compaction = v;
            return this;
        }

        public AppConfig build() {
            return new AppConfig(apiKey, baseUrl, model, maxTokens, temperature, stream, permission,
                    sessionEnabled, resume, compaction, maxRounds, planMaxRounds, subAgentMaxRounds);
        }
    }
}
