package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 创建/查询会话后返回的会话摘要（由 M2 {@code SessionResponse} 扁平化而来）。
 *
 * @param sessionId      会话 ID
 * @param projectId      项目 ID
 * @param correlationId  创建时传入的关联 ID（runId）
 * @param status         会话状态（如 READY / RUNNING / STOPPED / FAILED 等，原样透传）
 * @param controlHolder  当前控制权持有者（AGENT / HUMAN）
 * @param controlVersion 控制权版本号（每次控制权变更递增）
 * @param createdAt      M2 会话创建时间（epoch 毫秒，可空）
 * @param readyAt        M2 会话就绪时间（epoch 毫秒，可空）
 * @param startedAt      会话开始时间：优先取 M2 的 readyAt，缺失时回退 createdAt，再缺省取当前时间
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SessionInfo(
        String sessionId,
        String projectId,
        String correlationId,
        String status,
        String controlHolder,
        int controlVersion,
        Long createdAt,
        Long readyAt,
        Long startedAt
) {
}
