package com.clicoding.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * 配置加载器 —— 按优先级从多个来源合并配置。
 *
 * <p><b>优先级（后者覆盖前者）：</b>
 * <pre>
 *   内置默认值  &lt;  配置文件(~/.clicoding/config.json)  &lt;  环境变量  &lt;  命令行参数
 * </pre>
 *
 * <p>这是业界通用的配置分层惯例（Spring Boot、12-Factor App 都是这套）。
 * 设计意图：
 * <ul>
 *   <li>配置文件放长期稳定的个人偏好（模型名、baseUrl）</li>
 *   <li>环境变量放敏感信息（API Key），避免密钥写进文件被误提交到 Git</li>
 *   <li>命令行参数用于临时覆盖，优先级最高</li>
 * </ul>
 *
 * <p><b>为什么不在这个类里抛异常终止程序？</b>
 * 加载器只负责"读"，不负责"决定程序生死"。缺少 Key 时如何提示用户，
 * 是交互层的职责。这叫关注点分离（SoC）。
 */
public final class ConfigLoader {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 配置目录：~/.clicoding */
    private static final Path CONFIG_DIR =
            Path.of(System.getProperty("user.home"), ".clicoding");

    /** 配置文件：~/.clicoding/config.json */
    private static final Path CONFIG_FILE = CONFIG_DIR.resolve("config.json");

    private ConfigLoader() {
        // 工具类，禁止实例化
    }

    public static Path configFilePath() {
        return CONFIG_FILE;
    }

    /**
     * 加载配置（生产入口）：读真实配置文件 + 真实环境变量。
     *
     * @param args 命令行参数，支持 --api-key=xx / --model=xx 形式
     * @return 合并后的配置（可能缺少 apiKey，由调用方判断）
     */
    public static AppConfig load(String[] args) {
        return merge(readConfigFile(CONFIG_FILE), System.getenv(), args);
    }

    /**
     * 四层合并的核心逻辑，<b>三个输入源全部可注入</b>。
     *
     * <p><b>为什么要把这个逻辑单独抽出来？</b>
     * 因为 {@link #load(String[])} 没法测：{@code System.getenv()} 是只读的，
     * 改不了；{@code CONFIG_FILE} 是 static final，也换不掉。
     * 而配置优先级恰恰是<b>最该测</b>的东西 —— 它有三层覆盖关系，
     * 组合起来有 8 种情况，靠手工点几下根本覆盖不全。
     *
     * <p>把"读哪个文件、读哪份环境变量"提出来当参数，
     * 这个方法就变成了一个<b>纯函数</b>：给定输入必然得到确定的输出，测试可以随便构造场景。
     *
     * <p>（业界常见的替代做法是用 {@code -Duser.home=<临时目录>} 去骗过静态初始化，
     * 但那有个隐患：{@code CONFIG_FILE} 是 static final，在<b>类加载时</b>就定死了 ——
     * 只要有任何一处代码先碰到 ConfigLoader，后续再改 user.home 就失效了。
     * 依赖加载顺序的测试是脆的，注入参数更可靠。）
     *
     * @param fileValues 配置文件解析出的键值对（可为空 Map）
     * @param env        环境变量（可为空 Map）
     * @param args       命令行参数
     */
    static AppConfig merge(Map<String, String> fileValues, Map<String, String> env, String[] args) {
        AppConfig.Builder builder = AppConfig.builder();

        // 1. 配置文件（最低优先级，先铺底）
        applyConfigFile(builder, fileValues);

        // 2. 环境变量（覆盖配置文件）
        applyEnv(builder, env);

        // 3. 命令行参数（最高优先级，最后覆盖）
        applyArgs(builder, args);

        return builder.build();
    }

    // ------------------------------------------------------------------
    // 各来源的处理
    // ------------------------------------------------------------------

    /**
     * 读取 JSON 配置文件。文件不存在或格式错误时返回空 Map，
     * 而不是抛异常 —— 首次运行的用户本来就没有这个文件。
     */
    /** 包级可见以便测试：文件读取的容错行为（不存在 / 损坏）也需要被钉住 */
    static Map<String, String> readConfigFile(Path configFile) {
        Map<String, String> values = new HashMap<>();
        if (!Files.isRegularFile(configFile)) {
            return values;
        }
        try {
            JsonNode root;
            try (var input = Files.newInputStream(configFile)) {
                byte[] bytes = input.readNBytes(1_048_577);
                if (bytes.length > 1_048_576) throw new IOException("配置文件超过 1 MiB");
                root = MAPPER.readTree(bytes);
            }
            if (root == null || !root.isObject()) throw new IOException("配置根必须是 JSON 对象");
            root.fields().forEachRemaining(e -> {
                if (!e.getValue().isNull()) {
                    values.put(e.getKey(), e.getValue().asText());
                }
            });
        } catch (IOException e) {
            // 配置文件坏了不该让程序起不来，提示后继续用默认值
            System.err.println("[warn] 配置文件解析失败，已忽略: " + configFile + " (" + e.getMessage() + ")");
        }
        return values;
    }

    /**
     * 应用配置文件层。
     *
     * <p>这里是<b>最低</b>的一层，它覆盖的是 Builder 的内置默认值。
     * 所以传 {@code null} 是无害的 —— {@link AppConfig} 的紧凑构造器
     * 会把 null 兜底成默认值。这也是为什么这里可以无条件 {@code set}，
     * 而 {@link #applyEnv} 不行。
     */
    private static void applyConfigFile(AppConfig.Builder b, Map<String, String> v) {
        if (v.containsKey("subAgentMaxRounds")) b.subAgentMaxRounds(parseInt(v.get("subAgentMaxRounds"), 0));
        if (v.containsKey("maxRounds")) b.maxRounds(parseInt(v.get("maxRounds"), 0));
        if (v.containsKey("planMaxRounds")) b.planMaxRounds(parseInt(v.get("planMaxRounds"), 0));
        b.apiKey(v.get("apiKey"));
        b.baseUrl(v.get("baseUrl"));
        b.model(v.get("model"));
        b.maxTokens(parseInt(v.get("maxTokens"), 0));
        b.temperature(parseDouble(v.get("temperature"), -1));
        b.permission(v.get("permission"));
        // 只有配置文件里显式写了才覆盖，否则保留 Builder 的默认值 true。
        // 这就是为什么不能像上面几行那样无条件 set —— boolean 的"未设置"和"false"无法区分
        if (v.containsKey("stream")) {
            b.stream(Boolean.parseBoolean(v.get("stream")));
        }
        // 同理：session 默认 true，没写就不动
        if (v.containsKey("session")) {
            b.sessionEnabled(Boolean.parseBoolean(v.get("session")));
        }
        if (v.containsKey("compaction")) {
            b.compaction(v.get("compaction"));
        }
    }

    /**
     * 应用环境变量层。
     *
     * <p><b>【P0 缺陷修复】这三行必须判断非 null 再写回。</b>
     *
     * <p>原因：{@code firstNonBlank} 在两个环境变量<b>都不存在</b>时返回 {@code null}，
     * 而无条件写回会把上一步刚从配置文件里读到的值<b>抹成 null</b>。
     * 后果是：按文档配置 {@code ~/.clicoding/config.json} 的用户会被判定为
     * "未找到 API Key" 而拒绝启动，而程序给出的提示恰恰是去配那个文件 ——
     * 用户照做之后依然起不来。
     *
     * <p>更隐蔽的是 {@code baseUrl} / {@code model}：它们有默认值兜底，
     * 所以不会报错，只会<b>静默退回默认值</b>。用户在配置文件里写
     * {@code "model": "deepseek-reasoner"}，实际跑的却是 {@code deepseek-chat}，
     * 没有任何提示。
     *
     * <p><b>通用教训</b>：分层配置里，每一层都应该是"<b>覆盖</b>"而不是"<b>赋值</b>" ——
     * 只有这层真的提供了值，才有资格覆盖下层。用 {@code null} 代表"这层没提供"
     * 是可以的，但必须显式判断，不能直接往下传。
     */
    private static void applyEnv(AppConfig.Builder b, Map<String, String> env) {
        if (env.containsKey("CLICODING_SUB_AGENT_MAX_ROUNDS")) b.subAgentMaxRounds(parseInt(env.get("CLICODING_SUB_AGENT_MAX_ROUNDS"), 0));
        if (env.containsKey("CLICODING_MAX_ROUNDS")) b.maxRounds(parseInt(env.get("CLICODING_MAX_ROUNDS"), 0));
        if (env.containsKey("CLICODING_PLAN_MAX_ROUNDS")) b.planMaxRounds(parseInt(env.get("CLICODING_PLAN_MAX_ROUNDS"), 0));
        // 兼容 OPENAI_* 命名，方便用户直接复用已有的环境变量
        String apiKey = firstNonBlank(env.get("CLICODING_API_KEY"), env.get("OPENAI_API_KEY"));
        if (apiKey != null) {
            b.apiKey(apiKey);
        }
        String baseUrl = firstNonBlank(env.get("CLICODING_BASE_URL"), env.get("OPENAI_BASE_URL"));
        if (baseUrl != null) {
            b.baseUrl(baseUrl);
        }
        String model = firstNonBlank(env.get("CLICODING_MODEL"), env.get("OPENAI_MODEL"));
        if (model != null) {
            b.model(model);
        }
        if (env.containsKey("CLICODING_MAX_TOKENS")) b.maxTokens(parseInt(env.get("CLICODING_MAX_TOKENS"), 0));
        if (env.containsKey("CLICODING_TEMPERATURE")) b.temperature(parseDouble(env.get("CLICODING_TEMPERATURE"), -1));

        String stream = env.get("CLICODING_STREAM");
        if (stream != null && !stream.isBlank()) {
            b.stream(Boolean.parseBoolean(stream.trim()));
        }
        String permission = env.get("CLICODING_PERMISSION");
        if (permission != null && !permission.isBlank()) {
            b.permission(permission.trim());
        }
        String session = env.get("CLICODING_SESSION");
        if (session != null && !session.isBlank()) {
            b.sessionEnabled(Boolean.parseBoolean(session.trim()));
        }
        String compaction = env.get("CLICODING_COMPACTION");
        if (compaction != null && !compaction.isBlank()) {
            b.compaction(compaction.trim());
        }
    }

    /**
     * 解析形如 --key=value 或 --key value 的命令行参数。
     */
    private static void applyArgs(AppConfig.Builder b, String[] args) {
        if (args == null) {
            return;
        }
        Map<String, String> opts = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (!arg.startsWith("--")) {
                continue;
            }
            String body = arg.substring(2);
            int eq = body.indexOf('=');
            if (eq >= 0) {
                opts.put(body.substring(0, eq), body.substring(eq + 1));
            } else if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                // --model deepseek-chat 这种空格分隔写法
                opts.put(body, args[++i]);
            } else {
                opts.put(body, "true");
            }
        }

        if (opts.containsKey("api-key")) {
            b.apiKey(opts.get("api-key"));
        }
        if (opts.containsKey("max-rounds")) b.maxRounds(parseInt(opts.get("max-rounds"), 0));
        if (opts.containsKey("sub-agent-max-rounds")) b.subAgentMaxRounds(parseInt(opts.get("sub-agent-max-rounds"), 0));
        if (opts.containsKey("plan-max-rounds")) b.planMaxRounds(parseInt(opts.get("plan-max-rounds"), 0));
        if (opts.containsKey("base-url")) {
            b.baseUrl(opts.get("base-url"));
        }
        if (opts.containsKey("model")) {
            b.model(opts.get("model"));
        }
        if (opts.containsKey("max-tokens")) {
            b.maxTokens(parseInt(opts.get("max-tokens"), 0));
        }
        if (opts.containsKey("temperature")) {
            b.temperature(parseDouble(opts.get("temperature"), -1));
        }
        // --no-stream 是 --stream=false 的便捷写法，输入更省事
        if (opts.containsKey("no-stream")) {
            b.stream(false);
        } else if (opts.containsKey("stream")) {
            b.stream(Boolean.parseBoolean(opts.get("stream")));
        }
        if (opts.containsKey("permission")) {
            b.permission(opts.get("permission"));
        }
        if (opts.containsKey("no-session")) {
            b.sessionEnabled(false);
        } else if (opts.containsKey("session")) {
            b.sessionEnabled(Boolean.parseBoolean(opts.get("session")));
        }

        // --resume 是"可选值"参数：带 id（--resume=20260922-1430-a1b2）时直接恢复，
        // 不带值时列出会话让用户挑。
        //
        // 上面那个解析循环对不带值的 --xxx 一律记成 "true"，这里把它还原成空串 ——
        // 让"我要挑一个"这个意图有一个明确的、不同于"恢复某个具体会话"的表示，
        // 而不是靠字符串 "true" 恰好不是一个合法会话 id 来碰巧区分。
        // （碰巧成立的约定是隐患：哪天会话 id 真能叫 "true"，这里就会静默出错。）
        if (opts.containsKey("resume")) {
            String value = opts.get("resume");
            b.resume("true".equals(value) ? "" : value);
        }
        if (opts.containsKey("compact")) {
            b.compaction(opts.get("compact"));
        }
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c;
            }
        }
        return null;
    }

    private static int parseInt(String s, int fallback) {
        try {
            return s == null ? fallback : Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static double parseDouble(String s, double fallback) {
        try {
            return s == null ? fallback : Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
