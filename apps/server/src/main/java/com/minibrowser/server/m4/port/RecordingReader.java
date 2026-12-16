package com.minibrowser.server.m4.port;

import com.minibrowser.server.contract.model.Recording;

import java.util.Optional;

/** M4 读取 C2 Recording 的契约边界。 */
public interface RecordingReader {

    /**
     * 按 (projectId, authorization) 读取该 sessionId 的 Recording。
     *
     * @return 空值只表示“该会话未启用录像 / C2 明确没有录像记录”（状态解析器映射为 DISABLED）；
     * 已过期必须返回一个 retentionUntil 已过期的 Recording（来自会话快照或 410 标记），
     * 由状态解析器映射为 EXPIRED，不能用空值冒充 DISABLED。归属/认证/上游错误以
     * {@link com.minibrowser.server.m4.api.ReplayProblem} 抛出。
     */
    Optional<Recording> find(String projectId, String authorization, String sessionId);
}
