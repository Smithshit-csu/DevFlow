package com.clicoding.agent;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 模型的上下文窗口容量表。
 *
 * <p><b>上下文窗口（context window）</b>是模型单次请求能处理的最大 token 数
 * （输入 + 输出之和）。超出会直接报错，或者被静默截断 —— 后者更危险。
 *
 * <p>这个表是"知识"，不是"逻辑"。各家模型的窗口大小随时在变，
 * 所以设计上有两层保险：
 * <ol>
 *   <li>内置已知模型的精确值</li>
 *   <li>认不出时，尝试从模型名里提取 "8k"/"128k" 这类后缀（Moonshot 就这么命名）</li>
 *   <li>都失败则用一个<b>保守的默认值</b>，宁可低估也不高估</li>
 * </ol>
 */
public final class ModelLimits {

    /**
     * 认不出模型时的兜底值。
     *
     * <p>刻意取得比较小：低估的后果只是"提前触发压缩"（浪费一点性能），
     * 而高估的后果是"请求被服务端拒绝"（功能直接不可用）。
     * <b>在不确定的时候，选择失败代价更小的那一侧</b> —— 这是工程上的通用原则。
     */
    public static final int DEFAULT_CONTEXT_WINDOW = 32_768;

    /** 已知模型的上下文窗口。用 LinkedHashMap 保证遍历顺序稳定（便于前缀匹配） */
    private static final Map<String, Integer> KNOWN = new LinkedHashMap<>();

    /** 从模型名里提取 "8k" / "32k" / "128k" 这类容量后缀 */
    private static final Pattern SIZE_SUFFIX = Pattern.compile("(\\d+)\\s*k\\b", Pattern.CASE_INSENSITIVE);

    static {
        KNOWN.put("deepseek-chat", 64_000);
        KNOWN.put("deepseek-reasoner", 64_000);

        KNOWN.put("gpt-4o", 128_000);
        KNOWN.put("gpt-4-turbo", 128_000);
        KNOWN.put("gpt-4", 8_192);
        KNOWN.put("gpt-3.5-turbo", 16_385);

        KNOWN.put("claude-3-5-sonnet", 200_000);
        KNOWN.put("claude-3-opus", 200_000);

        KNOWN.put("moonshot-v1-8k", 8_192);
        KNOWN.put("moonshot-v1-32k", 32_768);
        KNOWN.put("moonshot-v1-128k", 131_072);

        KNOWN.put("glm-4", 128_000);
        KNOWN.put("qwen-max", 32_768);
        KNOWN.put("qwen-plus", 131_072);
    }

    private ModelLimits() {
        // 工具类，禁止实例化
    }

    /**
     * 查询模型的上下文窗口大小。
     *
     * @param model 模型名，如 {@code deepseek-chat}、{@code gpt-4o-2024-08-06}
     * @return 窗口大小（token 数），认不出时返回 {@link #DEFAULT_CONTEXT_WINDOW}
     */
    public static int contextWindow(String model) {
        if (model == null || model.isBlank()) {
            return DEFAULT_CONTEXT_WINDOW;
        }
        String name = model.toLowerCase().trim();

        // 1. 精确匹配
        Integer exact = KNOWN.get(name);
        if (exact != null) {
            return exact;
        }

        // 2. 前缀匹配：处理 gpt-4o-2024-08-06 这种带日期后缀的版本号。
        //    注意要选<b>最长</b>的匹配前缀 —— 否则 "gpt-4o-mini" 会先匹配到 "gpt-4"
        //    的 8K，而正确答案应该是 128K
        String bestKey = null;
        for (String key : KNOWN.keySet()) {
            if (name.startsWith(key) && (bestKey == null || key.length() > bestKey.length())) {
                bestKey = key;
            }
        }
        if (bestKey != null) {
            return KNOWN.get(bestKey);
        }

        // 3. 从名字里提取容量后缀，如 moonshot-v1-128k
        Matcher m = SIZE_SUFFIX.matcher(name);
        int best = -1;
        while (m.find()) {
            int k = Integer.parseInt(m.group(1));
            // 取最大的那个，避免把 "v1" 之类的数字误当成容量
            best = Math.max(best, k * 1024);
        }
        if (best > 0) {
            return best;
        }

        return DEFAULT_CONTEXT_WINDOW;
    }

    /**
     * 把 token 数格式化成人类易读的形式。
     *
     * <p><b>用 1000 而不是 1024 作为单位。</b>这不是疏忽 —— 模型的上下文窗口
     * 是按十进制标注的：GPT-4o 是 128000、Claude 是 200000、deepseek 是 64000。
     * 除以 1024 会把 128000 显示成 {@code 125K}，和厂商宣传的数字对不上，
     * 用户看到会困惑"我的 128K 窗口怎么缩水了"。
     *
     * <p>代价是 65536（= 64×1024）会显示成 {@code 65K} 而不是 {@code 64K}。
     * 这个偏差（1.5%）在"看个大概"的用途下完全可以接受，
     * 而和厂商口径一致更重要。
     *
     * <p>示例：{@code 65536 → "65K"}、{@code 128000 → "128K"}、
     * {@code 1000000 → "1M"}、{@code 512 → "512"}。
     */
    public static String format(int tokens) {
        if (tokens >= 1_000_000) {
            return (tokens / 1_000_000) + "M";
        }
        if (tokens >= 1_000) {
            return (tokens / 1_000) + "K";
        }
        return String.valueOf(tokens);
    }
}
