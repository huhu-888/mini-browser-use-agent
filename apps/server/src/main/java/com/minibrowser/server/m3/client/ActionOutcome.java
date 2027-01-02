package com.minibrowser.server.m3.client;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

// 注意：HTTP 200 且 ok == false 表示业务层面的动作失败（如目标未找到、超时、导航被拦截），不是 HTTP 错误，不会抛异常；只有非 2xx 响应才抛 M3ClientException。
@JsonIgnoreProperties(ignoreUnknown = true) public record ActionOutcome(boolean ok, String action, Integer durationMs,
        Boolean pageChanged, Boolean staleRef, String url, Integer controlVersion, String controlHolder, String errorCode,
        String errorMessage) {}
