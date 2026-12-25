package com.clicoding.llm;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 对话角色。
 *
 * <p>OpenAI 兼容协议要求 role 是小写字符串，而 Java 枚举常量习惯用大写。
 * 这里用 {@code @JsonValue} 告诉 Jackson：序列化时用 {@link #wireName()} 的返回值，
 * 而不是枚举名。这样既保持了 Java 命名规范，又满足了协议要求 ——
 * 数据模型与传输格式解耦。
 */
public enum Role {

    /** 系统提示词：定义模型的身份、行为准则、可用工具。通常放在消息列表首位 */
    SYSTEM("system"),

    /** 用户输入 */
    USER("user"),

    /** 模型回复 */
    ASSISTANT("assistant"),

    /** 工具执行结果回传给模型时使用的角色（Day 4 才会真正用到） */
    TOOL("tool");

    private final String wireName;

    Role(String wireName) {
        this.wireName = wireName;
    }

    @JsonValue
    public String wireName() {
        return wireName;
    }
}
