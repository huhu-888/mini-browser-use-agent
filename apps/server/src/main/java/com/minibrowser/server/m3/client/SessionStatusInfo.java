package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 会话当前状态（M2 {@code GET /api/sessions/{id}} 的 status 与 control 字段）。
 *
 * <p>{@code control} 是 M2 权威的控制权快照（holder / version / changedAt）。M3 在 M2 返回
 * 409 后用 {@code control.version()} 刷新本地镜像（M3 只是镜像，绝不自行加一）。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SessionStatusInfo(String status, ControlInfo control) {

    /** 兼容旧调用：只关心 status 时可不传 control。 */
    public SessionStatusInfo(String status) {
        this(status, null);
    }
}
