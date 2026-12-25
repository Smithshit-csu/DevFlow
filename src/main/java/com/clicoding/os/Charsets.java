package com.clicoding.os;

import java.nio.charset.Charset;

/**
 * 系统本地编码 —— "操作系统用什么编码说话"这一层的知识。
 *
 * <p>两个使用方：{@code FileSupport} 读 GBK 文件要按它兜底解码，
 * {@code ShellSupport} 解码子进程输出要用它。两边问的是同一个问题，
 * 所以答案只许有一份 —— 各写一份的话，将来修编码 bug 必然只修一边。
 *
 * <p><b>它在 {@code os} 包而不在 {@code tool} 包</b>，理由和
 * {@link ShellSupport} 一样：编码是操作系统的属性，不是文件工具的属性；
 * 住在 tool 会让 hook→tool、tool→hook 成包级双向依赖（见 ShellSupport 类注释）。
 */
public final class Charsets {

    private Charsets() {
    }

    /**
     * 系统本地编码。
     *
     * <p><b>为什么用 {@code native.encoding} 而不是 {@code Charset.defaultCharset()}？</b>
     * Java 18 起 {@code native.encoding} 直接暴露操作系统的代码页
     * （中文 Windows 上是 GBK/MS936）；{@code defaultCharset()} 还受
     * {@code file.encoding} / JVM 启动参数影响，两者可能不一致。
     * 这里要的恰恰是"用户在资源管理器里看到的那个编码"。
     *
     * <p>认不出属性值时兜底 {@code defaultCharset()} —— 有答案总比抛异常强。
     */
    public static Charset nativeCharset() {
        String name = System.getProperty("native.encoding");
        if (name != null && !name.isBlank()) {
            try {
                return Charset.forName(name);
            } catch (Exception ignored) {
                // 属性存在但编码名认不出，落到兜底
            }
        }
        return Charset.defaultCharset();
    }
}
