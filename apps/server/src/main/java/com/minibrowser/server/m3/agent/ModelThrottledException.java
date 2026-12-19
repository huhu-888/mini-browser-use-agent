package com.minibrowser.server.m3.agent;

/**
 * 模型返回 429（限流）且内部重试耗尽。对应终态失败码 MODEL_THROTTLED。
 */
public class ModelThrottledException extends ModelCallException {

    private static final long serialVersionUID = 1L;

    public ModelThrottledException(String message) {
        super(message, 429, null);
    }

    public ModelThrottledException(String message, Throwable cause) {
        super(message, 429, cause);
    }
}
