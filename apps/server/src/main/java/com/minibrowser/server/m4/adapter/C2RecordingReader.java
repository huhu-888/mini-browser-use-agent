package com.minibrowser.server.m4.adapter;

import com.minibrowser.server.contract.model.Recording;
import com.minibrowser.server.contract.model.SessionResponse;
import com.minibrowser.server.m4.api.ReplayProblem;
import com.minibrowser.server.m4.port.RecordingReader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.Optional;

/** 按 C2 的 HTTP 契约读取 Recording，不触碰 M2 的 Repository 或实体。 */
@Component
public class C2RecordingReader implements RecordingReader {

    private final RestClient client;

    public C2RecordingReader(RestClient.Builder builder,
                             @Value("${app.m4.contract-base-url:http://localhost:8080/api}") String baseUrl) {
        this.client = builder.baseUrl(baseUrl).build();
    }

    @Override
    public Optional<Recording> find(String projectId, String authorization, String sessionId) {
        try {
            Recording recording = client.get()
                    .uri("/sessions/{sessionId}/recording", sessionId)
                    .header("X-Project-Id", projectId)
                    .headers(headers -> {
                        if (authorization != null && !authorization.isBlank()) {
                            headers.set("Authorization", authorization);
                        }
                    })
                    .retrieve()
                    .body(Recording.class);
            return Optional.ofNullable(recording);
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().value() == 404) {
                // C2 的 /recording 对“未启用/不存在/已过期”统一返回 404。为了还能区分
                // DISABLED 与 EXPIRED，再走同一个 C2 的 SessionResponse；它保留
                // recording.retentionUntil，且不要求会话仍是 READY。会话真正不存在时
                // 仍返回空，由状态解析器落到 DISABLED。
                return findFromSession(projectId, authorization, sessionId);
            }
            throw translateRecordingError(ex);
        } catch (RestClientException ex) {
            throw new ReplayProblem(500, "internal", "读取 C2 Recording 失败：" + ex.getMessage());
        }
    }

    private Optional<Recording> findFromSession(String projectId,
                                                String authorization,
                                                String sessionId) {
        try {
            SessionResponse session = client.get()
                    .uri("/sessions/{sessionId}", sessionId)
                    .header("X-Project-Id", projectId)
                    .headers(headers -> {
                        if (authorization != null && !authorization.isBlank()) {
                            headers.set("Authorization", authorization);
                        }
                    })
                    .retrieve()
                    .body(SessionResponse.class);
            return Optional.ofNullable(session == null ? null : session.getRecording());
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().value() == 404) {
                return Optional.empty();
            }
            throw translateRecordingError(ex);
        } catch (RestClientException ex) {
            throw new ReplayProblem(500, "internal", "读取 C2 Session/Recording 失败：" + ex.getMessage());
        }
    }

    private static ReplayProblem translateRecordingError(RestClientResponseException ex) {
        return switch (ex.getStatusCode().value()) {
            case 401 -> new ReplayProblem(401, "unauthenticated", "读取 Recording 时登录态无效");
            case 403 -> new ReplayProblem(403, "project-mismatch", "该 Recording 不属于当前项目");
            default -> new ReplayProblem(500, "internal",
                    "读取 C2 Recording 失败，C2 返回 HTTP " + ex.getStatusCode().value());
        };
    }
}
