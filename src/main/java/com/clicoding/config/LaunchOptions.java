package com.clicoding.config;

import java.util.LinkedHashMap;
import java.util.Map;

/** 启动能力的显式开关，避免扩展参数泄漏给 Maven 或被当作用户输入。 */
public final class LaunchOptions {
    private final Map<String, String> values = new LinkedHashMap<>();

    public LaunchOptions(String[] args) {
        for (int i = 0; i < args.length; i++) {
            if (!args[i].startsWith("--")) continue;
            String option = args[i].substring(2);
            int equal = option.indexOf('=');
            if (equal >= 0) values.put(option.substring(0, equal), option.substring(equal + 1));
            else values.put(option, i + 1 < args.length && !args[i + 1].startsWith("-") ? args[++i] : "true");
        }
    }

    public String get(String key) { return values.get(key); }
    public String get(String key, String fallback) { return values.getOrDefault(key, fallback); }
    public boolean enabled(String key) { return Boolean.parseBoolean(values.getOrDefault(key, "false")); }
}
