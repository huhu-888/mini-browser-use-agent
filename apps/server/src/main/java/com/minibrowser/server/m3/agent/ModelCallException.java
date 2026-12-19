package com.minibrowser.server.m3.agent;

/**
 * 模型调用失败（非限流）：未配置 apiKey、4xx、5xx/网络重试耗尽、坏响应等。
 * 对应终态失败码 MODEL_ERROR。
 */
public class ModelCallException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final Integer httpStatus;

    public ModelCallException(String message) {
        this(message, null, null);
    }

    public ModelCallException(String message, Throwable cause) {
        this(message, null, cause);
    }

    public ModelCallException(String message, Integer httpStatus, Throwable cause) {
        super(message, cause);
        this.httpStatus = httpStatus;
    }

    /** 上游 HTTP 状态（无响应/未配置为 null）。 */
    public Integer getHttpStatus() {
        return httpStatus;
    }
}
