package com.clicoding.tool;

import java.util.Map;

/**
 * 工具参数的读取辅助 —— <b>全项目唯一的一份"宽容规则"</b>。
 *
 * <p><b>为什么要抽这个类？</b>
 * 因为模型产出的参数<b>类型是不可信的</b>。它可能把数字写成字符串
 * （{@code "limit": "100"}）、把布尔写成 1（{@code "replace_all": 1}）、
 * 或者干脆少给一个字段。每个工具都得容错，于是同一套转换逻辑被复制了五份。
 *
 * <p>复制本身还不算最糟的 —— 真正的问题是<b>它们会逐渐长歪</b>。
 * 代码审查实测发现：
 * <pre>
 *   EditFileTool.asBoolean("1")   → true    ✅ 认 Number 和 "1"/"yes"
 *   MoveFileTool.asBoolean("1")   → true    ✅ 同上
 *   GrepTool.asBoolean(1)         → false   ❌ 只认字符串 "true"
 * </pre>
 * 于是 {@code {"case_sensitive": 1}} 在 grep 里被静默忽略，
 * 而写法相同的 {@code {"replace_all": 1}} 在 edit_file 里生效 ——
 * <b>同一份模型输出，在两个工具里得到不同解释，而且没有任何提示。</b>
 *
 * <p>规则只应该有一份。这个类就是那一份。
 */
public final class JsonArgs {

    private JsonArgs() {
    }

    // ------------------------------------------------------------------
    // 字符串
    // ------------------------------------------------------------------

    /** 取字符串；缺失或为 null 时返回 null */
    public static String str(Map<String, Object> args, String key) {
        Object value = args == null ? null : args.get(key);
        return value == null ? null : String.valueOf(value);
    }

    /** 取非空字符串；缺失、为 null 或全是空白时返回 default */
    public static String str(Map<String, Object> args, String key, String defaultValue) {
        String value = str(args, key);
        return (value == null || value.isBlank()) ? defaultValue : value;
    }

    // ------------------------------------------------------------------
    // 整数
    // ------------------------------------------------------------------

    /**
     * 取整数。
     *
     * <p>两种容错都要有：
     * <ul>
     *   <li>数值类型不一定是 {@code Integer} —— JSON 里的大数会被解析成 {@code Long}，
     *       直接强转会抛 {@code ClassCastException}</li>
     *   <li>模型有时把数字写成字符串 {@code "100"}</li>
     * </ul>
     */
    public static int intValue(Map<String, Object> args, String key, int defaultValue) {
        Object value = args == null ? null : args.get(key);
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    /**
     * 取整数并夹到区间内。
     *
     * <p>模型可能给出 {@code limit: 0}、{@code limit: 999999} 这类越界值 ——
     * 与其在每个工具里判断，不如在这里一步夹好。
     */
    public static int intClamped(Map<String, Object> args, String key,
                                 int defaultValue, int min, int max) {
        return clamp(intValue(args, key, defaultValue), min, max);
    }

    public static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    // ------------------------------------------------------------------
    // 布尔
    // ------------------------------------------------------------------

    /**
     * 取布尔值，<b>接受所有常见写法</b>。
     *
     * <p>识别：{@code true} / {@code "true"} / {@code "1"} / {@code "yes"} /
     * 非零数字。这是全项目统一的规则 —— 改动这里会同时影响所有工具，
     * 这正是把它抽出来的意义。
     */
    public static boolean bool(Map<String, Object> args, String key) {
        return bool(args, key, false);
    }

    public static boolean bool(Map<String, Object> args, String key, boolean defaultValue) {
        Object value = args == null ? null : args.get(key);
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.intValue() != 0;
        }
        String text = String.valueOf(value).trim().toLowerCase();
        return switch (text) {
            case "true", "1", "yes", "y" -> true;
            case "false", "0", "no", "n", "" -> false;
            default -> defaultValue;
        };
    }
}
