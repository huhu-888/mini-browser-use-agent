package com.minibrowser.server.m3.client;
// M2 请求携带项目头和用户令牌。保留 HTTP 状态，网络错误为 0，响应结构异常为 502。
public interface SessionClient {
    SessionInfo createSession(String projectId, String bearerToken, CreateSessionCommand command);
    boolean hasReadySession(String projectId, String bearerToken, String correlationId);
    ObservationInfo observe(String sessionId, String projectId, String bearerToken);
    ActionOutcome act(String sessionId, String projectId, String bearerToken, ActCommand command);
    SnapshotRefInfo createSnapshot(String sessionId, String projectId, String bearerToken, String label, Integer step);
    ControlInfo transferControl(String sessionId, String projectId, String bearerToken,
                                String holder, String reason, Integer expectedVersion);
    // M2 的 stop 是幂等的；本方法对 404/409 等非 2xx 仍抛出 M3ClientException，由调用方（例如 run 结束清理逻辑）自行决定吞掉或上报。
    void stopSession(String sessionId, String projectId, String bearerToken);
    SessionStatusInfo getSession(String sessionId, String projectId, String bearerToken);
}
