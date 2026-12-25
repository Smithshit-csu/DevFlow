package com.clicoding.llm;

/**
 * LLM 调用异常。
 *
 * <p>继承 {@link RuntimeException} 而不是受检异常，理由：
 * <ul>
 *   <li>模型调用失败属于"基础设施故障"，几乎每一层都处理不了，
 *       强制每层 try-catch 只会污染签名（异常穿透问题）</li>
 *   <li>真正需要处理的只有最上层的交互循环，在那里统一兜底即可</li>
 * </ul>
 * 这也是 Spring 等主流框架把 SQLException 包装成 DataAccessException 的同一思路。
 */
public class LlmException extends RuntimeException {

    /** HTTP 状态码；非 HTTP 错误（如网络不通）时为 -1 */
    private final int statusCode;

    public LlmException(String message) {
        this(message, -1, null);
    }

    public LlmException(String message, Throwable cause) {
        this(message, -1, cause);
    }

    public LlmException(String message, int statusCode) {
        this(message, statusCode, null);
    }

    public LlmException(String message, int statusCode, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
    }

    public int statusCode() {
        return statusCode;
    }

    /** 是否属于"重试有意义"的错误：限流和服务端故障可以退避重试，4xx 参数错误重试没用 */
    public boolean isRetryable() {
        return statusCode == 429 || statusCode >= 500;
    }
}
