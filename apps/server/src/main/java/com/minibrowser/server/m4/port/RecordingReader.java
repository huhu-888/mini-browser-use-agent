package com.minibrowser.server.m4.port;

import com.minibrowser.server.contract.model.Recording;

import java.util.Optional;

/** M4 读取 C2 Recording 的契约边界。 */
public interface RecordingReader {

    /**
     * @return Recording；接口返回 recording-not-found 时为空。空值由状态解析器映射为 DISABLED。
     */
    Optional<Recording> find(String projectId, String authorization, String sessionId);
}
