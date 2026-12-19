package com.minibrowser.server.m3.agent;

/**
 * 模型输出不是合法的决策 JSON（解析失败、action 不在 9 类、关键参数缺失/类型错误）。
 * 由循环决定重试（追加纠正提示）或终态 MODEL_OUTPUT_INVALID。
 */
public class ModelOutputInvalidException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ModelOutputInvalidException(String message) {
        super(message);
    }

    public ModelOutputInvalidException(String message, Throwable cause) {
        super(message, cause);
    }
}
