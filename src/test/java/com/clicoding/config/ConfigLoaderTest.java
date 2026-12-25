package com.clicoding.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 配置加载的测试。
 *
 * <p><b>为什么这个包之前一条测试都没有，而现在补上了？</b>
 * 因为一次代码审查在这里发现了一个 <b>P0 缺陷</b>：
 * 环境变量层用 {@code null} 无条件覆盖，把配置文件里读到的值抹掉了。
 * 后果是"按文档配好 config.json 的用户依然起不来"，而且提示还让他去配那个文件。
 *
 * <p>这个缺陷之所以能藏住，正是因为配置优先级<b>没有任何测试覆盖</b> ——
 * 而它恰恰是三层覆盖关系，组合起来有 8 种情况，靠手工点几下覆盖不全。
 *
 * <p><b>设计说明</b>：测试走 {@link ConfigLoader#merge} 这个可注入的入口，
 * 而不是去改 {@code -Duser.home} 骗过静态初始化 —— 后者依赖类加载顺序，很脆。
 */
class ConfigLoaderTest {
    @Test void subAgentBudgetUsesIndependentFourLayerConfiguration() {
        assertEquals(20, ConfigLoader.merge(Map.of(), Map.of(), new String[0]).subAgentMaxRounds());
        var file = Map.of("subAgentMaxRounds", "15");
        var env = Map.of("CLICODING_SUB_AGENT_MAX_ROUNDS", "25");
        assertEquals(15, ConfigLoader.merge(file, Map.of(), new String[0]).subAgentMaxRounds());
        assertEquals(25, ConfigLoader.merge(file, env, new String[0]).subAgentMaxRounds());
        assertEquals(35, ConfigLoader.merge(file, env, new String[]{"--sub-agent-max-rounds=35"}).subAgentMaxRounds());
        assertEquals(20, ConfigLoader.merge(file, env, new String[]{"--sub-agent-max-rounds=0"}).subAgentMaxRounds());
        assertEquals(20, ConfigLoader.merge(file, env, new String[]{"--sub-agent-max-rounds=201"}).subAgentMaxRounds());
    }
    @Test void roundBudgetsHaveDefaultsAndRespectAllConfigurationLayers() {
        AppConfig defaults = ConfigLoader.merge(Map.of(), Map.of(), new String[0]);
        assertEquals(30, defaults.maxRounds()); assertEquals(20, defaults.planMaxRounds());
        var file = Map.of("maxRounds", "40", "planMaxRounds", "25");
        assertEquals(40, ConfigLoader.merge(file, Map.of(), new String[0]).maxRounds());
        assertEquals(25, ConfigLoader.merge(file, Map.of(), new String[0]).planMaxRounds());
        var env = Map.of("CLICODING_MAX_ROUNDS", "50", "CLICODING_PLAN_MAX_ROUNDS", "35");
        assertEquals(50, ConfigLoader.merge(file, env, new String[0]).maxRounds());
        assertEquals(35, ConfigLoader.merge(file, env, new String[0]).planMaxRounds());
        AppConfig args = ConfigLoader.merge(file, env, new String[]{"--max-rounds=60", "--plan-max-rounds", "45"});
        assertEquals(60, args.maxRounds()); assertEquals(45, args.planMaxRounds());
    }
    @Test void invalidRoundBudgetsFallbackToBoundedDefaults() {
        for (String value : java.util.List.of("0", "-1", "201", "oops", "9999999999999")) {
            AppConfig config = ConfigLoader.merge(Map.of(), Map.of(), new String[]{"--max-rounds=" + value, "--plan-max-rounds=" + value});
            assertEquals(30, config.maxRounds()); assertEquals(20, config.planMaxRounds());
        }
        assertEquals(20, AppConfig.builder().planMaxRounds(1).build().planMaxRounds());
    }
    @Test
    void absentEnvironmentKeepsNumericFileValues() {
        AppConfig config = ConfigLoader.merge(Map.of("maxTokens", "512", "temperature", "0.7"), Map.of(), new String[0]);
        assertEquals(512, config.maxTokens());
        assertEquals(0.7, config.temperature());
    }

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 四层优先级：默认值 < 配置文件 < 环境变量 < 命令行
    // ------------------------------------------------------------------

    @Test
    @DisplayName("仅配置文件时，值全部来自文件")
    void onlyConfigFile() {
        AppConfig config = ConfigLoader.merge(Map.of(
                "apiKey", "sk-from-file",
                "baseUrl", "https://file.example/v1",
                "model", "model-from-file"), Map.of(), new String[0]);

        assertEquals("sk-from-file", config.apiKey());
        assertEquals("https://file.example/v1", config.baseUrl());
        assertEquals("model-from-file", config.model());
    }

    @Test
    @DisplayName("仅环境变量时，值来自环境变量")
    void onlyEnv() {
        AppConfig config = ConfigLoader.merge(Map.of(), Map.of(
                "CLICODING_API_KEY", "sk-from-env",
                "CLICODING_BASE_URL", "https://env.example/v1",
                "CLICODING_MODEL", "model-from-env"), new String[0]);

        assertEquals("sk-from-env", config.apiKey());
        assertEquals("https://env.example/v1", config.baseUrl());
        assertEquals("model-from-env", config.model());
    }

    @Test
    @DisplayName("环境变量覆盖配置文件")
    void envOverridesFile() {
        AppConfig config = ConfigLoader.merge(
                Map.of("model", "model-from-file", "apiKey", "sk-file"),
                Map.of("CLICODING_MODEL", "model-from-env"),
                new String[0]);

        assertEquals("model-from-env", config.model(), "环境变量应覆盖配置文件");
        assertEquals("sk-file", config.apiKey(), "环境变量没提供的项应保留文件里的值");
    }

    @Test
    @DisplayName("命令行参数覆盖环境变量")
    void argsOverrideEnv() {
        AppConfig config = ConfigLoader.merge(
                Map.of("model", "model-from-file"),
                Map.of("CLICODING_MODEL", "model-from-env", "CLICODING_API_KEY", "sk-env"),
                new String[]{"--model=model-from-arg"});

        assertEquals("model-from-arg", config.model(), "命令行优先级最高");
        assertEquals("sk-env", config.apiKey(), "没被命令行覆盖的项应保留环境变量的值");
    }

    @Test
    @DisplayName("三层同时存在时，各字段独立按优先级取值")
    void fullLayering() {
        AppConfig config = ConfigLoader.merge(
                Map.of("apiKey", "sk-file", "baseUrl", "https://file/v1", "model", "m-file"),
                // 注意键名是环境变量的名字（CLICODING_*），不是配置文件里的键名
                Map.of("CLICODING_BASE_URL", "https://env/v1", "CLICODING_MODEL", "m-env"),
                new String[]{"--model=m-arg"});

        assertEquals("sk-file", config.apiKey(), "只有文件提供了 → 用文件");
        assertEquals("https://env/v1", config.baseUrl(), "文件+环境 → 用环境");
        assertEquals("m-arg", config.model(), "三层都有 → 用命令行");
    }

    // ------------------------------------------------------------------
    // P0 回归测试
    // ------------------------------------------------------------------

    @Test
    @DisplayName("【P0 回归】环境变量为空时，绝不能抹掉配置文件里的值")
    void emptyEnvMustNotWipeConfigFile() {
        // 这是那次 P0 缺陷的核心场景：只配了 ~/.clicoding/config.json，
        // 没设任何 CLICODING_* / OPENAI_* 环境变量。
        //
        // 修复前：firstNonBlank 返回 null，被无条件写回 Builder，
        //         apiKey 变 null → Main 判定"未找到 API Key"→ exit(1)
        //         而提示语恰恰是"请去配置 ~/.clicoding/config.json" —— 用户照做也没用
        Map<String, String> fileValues = Map.of(
                "apiKey", "sk-FROM-CONFIG-FILE",
                "baseUrl", "https://from-config-file.example/v1",
                "model", "model-from-config-file");

        AppConfig config = ConfigLoader.merge(fileValues, Map.of(), new String[0]);

        assertTrue(config.hasApiKey(), "配置文件里的 Key 被环境变量层抹掉了");
        assertEquals("sk-FROM-CONFIG-FILE", config.apiKey());
        assertEquals("https://from-config-file.example/v1", config.baseUrl(),
                "baseUrl 被静默改回了默认值");
        assertEquals("model-from-config-file", config.model(),
                "model 被静默改回默认值 —— 用户以为跑的是自己配的模型");
    }

    @Test
    @DisplayName("【P0 回归】环境变量部分缺失时，只覆盖它真正提供的那几项")
    void partiallyEmptyEnvOnlyOverridesProvidedKeys() {
        AppConfig config = ConfigLoader.merge(
                Map.of("apiKey", "sk-file", "baseUrl", "https://file/v1", "model", "m-file"),
                Map.of("CLICODING_MODEL", "m-env"),   // 只提供了 model
                new String[0]);

        assertEquals("m-env", config.model());
        assertEquals("sk-file", config.apiKey(), "环境变量没提供 apiKey，不该动它");
        assertEquals("https://file/v1", config.baseUrl(), "环境变量没提供 baseUrl，不该动它");
    }

    @Test
    @DisplayName("两个环境变量名都为空串时，也不该覆盖（空串等同于没提供）")
    void blankEnvValuesDoNotOverride() {
        AppConfig config = ConfigLoader.merge(
                Map.of("model", "m-file"),
                Map.of("CLICODING_MODEL", "   ", "OPENAI_MODEL", ""),
                new String[0]);

        assertEquals("m-file", config.model(), "空白的环境变量应视为未提供");
    }

    // ------------------------------------------------------------------
    // 配置文件读取的容错
    // ------------------------------------------------------------------

    @Test
    @DisplayName("配置文件不存在时返回空 Map，不抛异常")
    void missingConfigFileIsTolerated() {
        assertTrue(ConfigLoader.readConfigFile(tempDir.resolve("nope.json")).isEmpty());
    }

    @Test
    @DisplayName("配置文件损坏时忽略它并继续，不让程序起不来")
    void brokenConfigFileIsTolerated() throws Exception {
        Path broken = tempDir.resolve("config.json");
        Files.writeString(broken, "{ 这不是合法 JSON ");

        // 首次运行的用户可能手抖写坏文件；不该因此无法启动
        assertTrue(ConfigLoader.readConfigFile(broken).isEmpty());
    }

    @Test
    @DisplayName("配置文件里的 null 值被忽略，不会变成字符串 \"null\"")
    void nullValuesInFileAreSkipped() throws Exception {
        Path file = tempDir.resolve("config.json");
        Files.writeString(file, """
                {"apiKey": "sk-ok", "model": null}
                """);

        Map<String, String> values = ConfigLoader.readConfigFile(file);

        assertEquals("sk-ok", values.get("apiKey"));
        assertFalse(values.containsKey("model"),
                "null 值应被跳过，而不是变成字符串 \"null\"");
    }

    @Test
    @DisplayName("命令行支持 --key=value 与 --key value 两种写法")
    void supportsBothArgStyles() {
        AppConfig withEquals = ConfigLoader.merge(Map.of(), Map.of(),
                new String[]{"--model=m1"});
        AppConfig withSpace = ConfigLoader.merge(Map.of(), Map.of(),
                new String[]{"--model", "m2"});

        assertEquals("m1", withEquals.model());
        assertEquals("m2", withSpace.model());
    }

    // ------------------------------------------------------------------
    // boolean 的"未设置"陷阱
    // ------------------------------------------------------------------

    @Test
    @DisplayName("--no-stream 关闭流式；未指定时保持默认开启")
    void streamFlagDefaultsToTrue() {
        assertTrue(ConfigLoader.merge(Map.of(), Map.of(), new String[0]).stream(),
                "默认应开启流式");

        assertFalse(ConfigLoader.merge(Map.of(), Map.of(), new String[]{"--no-stream"}).stream());
        assertFalse(ConfigLoader.merge(Map.of(), Map.of(), new String[]{"--stream=false"}).stream());
    }

    @Test
    @DisplayName("配置文件里写 stream=false 能生效，不写则保持默认 true")
    void streamFromConfigFile() {
        // boolean 的"未设置"和 false 无法区分，所以配置文件层必须用
        // containsKey 判断而不是无条件 set —— 这个测试守住这条
        assertTrue(ConfigLoader.merge(Map.of(), Map.of(), new String[0]).stream());
        assertFalse(ConfigLoader.merge(Map.of("stream", "false"), Map.of(), new String[0]).stream());
    }

    // ------------------------------------------------------------------
    // 默认值兜底
    // ------------------------------------------------------------------

    @Test
    @DisplayName("三个来源都为空时，落到内置默认值")
    void fallsBackToDefaults() {
        AppConfig config = ConfigLoader.merge(Map.of(), Map.of(), new String[0]);

        assertNull(config.apiKey(), "apiKey 是唯一没有默认值的配置项");
        assertFalse(config.hasApiKey());
        assertEquals(AppConfig.DEFAULT_BASE_URL, config.baseUrl());
        assertEquals(AppConfig.DEFAULT_MODEL, config.model());
        assertEquals(4096, config.maxTokens());
    }

    @Test
    @DisplayName("兼容 OPENAI_* 环境变量命名")
    void supportsOpenAiEnvNames() {
        AppConfig config = ConfigLoader.merge(Map.of(),
                Map.of("OPENAI_API_KEY", "sk-openai", "OPENAI_MODEL", "gpt-4o"),
                new String[0]);

        assertEquals("sk-openai", config.apiKey());
        assertEquals("gpt-4o", config.model());
    }

    @Test
    @DisplayName("CLICODING_* 优先于同名的 OPENAI_*")
    void clicodingEnvWinsOverOpenAiEnv() {
        Map<String, String> env = new HashMap<>();
        env.put("CLICODING_API_KEY", "sk-clicoding");
        env.put("OPENAI_API_KEY", "sk-openai");

        assertEquals("sk-clicoding", ConfigLoader.merge(Map.of(), env, new String[0]).apiKey());
    }
}
