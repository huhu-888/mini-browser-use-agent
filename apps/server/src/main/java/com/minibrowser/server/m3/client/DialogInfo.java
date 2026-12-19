package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 观测到的原生对话框（M2 {@code Observation.dialog}）。
 *
 * <p>M2 实际字段为 {@code kind} 与 {@code message}；kind 取值：confirm / alert / prompt / captcha / auth。
 * 浏览器原生 prompt 的输入框不是可交互节点，需要上层提示用户或转人工处理。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DialogInfo(String kind, String message) {
}
