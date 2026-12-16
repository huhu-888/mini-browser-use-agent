package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 会话控制权状态（M2 {@code Control}）。
 *
 * @param holder    当前持有者：AGENT / HUMAN
 * @param version   控制权版本号
 * @param changedAt 最近一次变更时间（epoch 毫秒，可空）
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ControlInfo(String holder, Integer version, Long changedAt) {
}
