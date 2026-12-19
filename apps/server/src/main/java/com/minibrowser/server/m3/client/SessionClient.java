package com.minibrowser.server.m3.client;

/**
 * 浏览器会话跨模块客户端（M3 -> M2 HTTP 契约）。
 *
 * <p>所有方法都需要传入 {@code projectId}（作为 {@code X-Project-Id} 头）与用户原始 JWT
 * {@code bearerToken}（不带 {@code Bearer } 前缀；如已带前缀也兼容）。
 * 上游非 2xx 统一抛出 {@link M3ClientException}（保留 HTTP status 与 problem code），
 * 网络异常抛 {@code status=0, code=network-error}；上游 2xx 但响应体不符合契约抛
 * {@code status=502, code=invalid-response}。
 */
public interface SessionClient {

    /**
     * 创建浏览器会话：{@code POST /api/sessions}（成功 201）。
     *
     * @param projectId   项目 ID，作为 {@code X-Project-Id} 头，必填
     * @param bearerToken 用户原始 JWT（也兼容已带 {@code Bearer } 前缀的写法）
     * @param command 创建参数（correlationId 即 runId，必填）
     * @return 会话信息，{@code startedAt} 优先取上游 readyAt
     */
    SessionInfo createSession(String projectId, String bearerToken, CreateSessionCommand command);

    /**
     * 获取当前观测：{@code GET /api/sessions/{sessionId}/observation}（成功 200）。
     *
     * @return 扁平化的观测结果；节点 ref 仅在本次 observationId 内有效
     */
    ObservationInfo observe(String sessionId, String projectId, String bearerToken);

    /**
     * 执行一个行为动作：{@code POST /api/sessions/{sessionId}/act}（成功 200）。
     *
     * <p>HTTP 200 且 {@code ok=false} 是业务动作失败，原样返回在 {@link ActionOutcome} 中，不抛异常；
     * 409 {@code observation-stale}、403 {@code project-mismatch} 等非 2xx 抛 {@link M3ClientException}。
     */
    ActionOutcome act(String sessionId, String projectId, String bearerToken, ActCommand command);

    /**
     * 创建快照：{@code POST /api/sessions/{sessionId}/snapshots}（成功 201）。
     *
     * @param label 可选标签；空白时不发送
     * @param step  可选步骤号；null 时不发送
     */
    SnapshotRefInfo createSnapshot(String sessionId, String projectId, String bearerToken, String label, Integer step);

    /**
     * 转移会话控制权：{@code POST /api/sessions/{sessionId}/control}（成功 200）。
     *
     * @param holder         目标持有者：AGENT / HUMAN
     * @param reason         原因：user_takeover / user_release / agent_handover / timeout_auto_release（可空）
     * @param expectedVersion 期望的当前控制权版本（CAS）；不一致时上游返回 409 {@code session-version-conflict}
     * @throws M3ClientException 非 2xx（409 保留 {@code session-version-conflict} 等 code）或网络异常
     */
    ControlInfo transferControl(String sessionId, String projectId, String bearerToken,
                                String holder, String reason, Integer expectedVersion);

    /**
     * 停止会话：{@code POST /api/sessions/{sessionId}/stop}（成功 202，无响应体）。
     *
     * <p>M2 的 stop 是幂等的；本方法对 404/409 等非 2xx 仍抛出 {@link M3ClientException}，
     * 由调用方（例如 run 结束清理逻辑）自行决定吞掉或上报。
     */
    void stopSession(String sessionId, String projectId, String bearerToken);

    /**
     * 查询会话当前状态：{@code GET /api/sessions/{sessionId}}（成功 200）。
     *
     * <p>供 RunDetail 等场景获取 sessionStatus；404/409 等由上层决定转换为 null。
     */
    SessionStatusInfo getSession(String sessionId, String projectId, String bearerToken);
}
