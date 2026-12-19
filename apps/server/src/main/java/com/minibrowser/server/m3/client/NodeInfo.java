package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 观测结果中的可交互节点（M2 {@code Observation.nodes[]}）。
 *
 * @param ref        节点引用序号，同一 observationId 内有效
 * @param role       ARIA role
 * @param name       可访问名称
 * @param value      当前值（可空）
 * @param htmlTag    标签名（如 button / input）
 * @param bounds     包围盒（可空）
 * @param enabled    是否可用
 * @param focused    是否聚焦
 * @param inViewport 是否位于视口内
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record NodeInfo(
        int ref,
        String role,
        String name,
        String value,
        String htmlTag,
        BoundsInfo bounds,
        boolean enabled,
        boolean focused,
        boolean inViewport
) {
}
