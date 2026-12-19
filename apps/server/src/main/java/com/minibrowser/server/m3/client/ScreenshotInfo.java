package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 观测结果中的截图引用；url 为短期有效的带签名访问地址。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ScreenshotInfo(String key, String url) {
}
