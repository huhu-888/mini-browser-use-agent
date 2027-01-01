package com.minibrowser.server.m3.client;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true) public record SessionStatusInfo(String status, ControlInfo control) {
    // 兼容旧调用：只关心 status 时可不传 control。
    public SessionStatusInfo(String status) { this(status, null); }
}
