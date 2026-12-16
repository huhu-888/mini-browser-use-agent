package com.minibrowser.server.m4.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.contract.model.Recording;
import com.minibrowser.server.contract.model.RecordingMode;
import com.minibrowser.server.contract.model.SessionResponse;
import com.minibrowser.server.m4.api.ReplayProblem;
import com.minibrowser.server.m4.port.RecordingReader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * 按 C2 的 HTTP 契约读取 Recording，不触碰 M2 的 Repository 或实体。
 *
 * <p>C2 的 {@code GET /sessions/{id}/recording} 对“未启用 / 记录不存在 / 已过留存期”统一返回
 * 404 composition code=recording-not-found（不带 retentionUntil），因此不能把任意 404 都当成
 * DISABLED。区分依据只用结构化字段：
 * <ol>
 *   <li>problem.code 明确给出 recording-expired / recording-disabled / session-not-found 时直接映射；</li>
 *   <li>上游返回 410 Gone 时直接按“已过期”处理；</li>
 *   <li>只有 recording-not-found（或缺失 code 的裸 404）才回读同一个 C2 的会话快照
 *       {@code GET /sessions/{id}}：会话内嵌的 recording 保留 status 与 retentionUntil，
 *       据此交给 {@link com.minibrowser.server.m4.service.ReplayStatusResolver} 判 EXPIRED/DISABLED。</li>
 * </ol>
 * 绝不解析 detail 文案来猜状态。
 */
@Component
public class C2RecordingReader implements RecordingReader {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CODE_SESSION_NOT_FOUND = "session-not-found";
    private static final String CODE_RECORDING_EXPIRED = "recording-expired";
    private static final String CODE_RECORDING_DISABLED = "recording-disabled";
    private static final String CODE_PROJECT_MISMATCH = "project-mismatch";
    private static final String CODE_UNAUTHENTICATED = "unauthenticated";

    private final RestClient client;

    public C2RecordingReader(RestClient.Builder builder,
                             @Value("${app.m4.contract-base-url:http://localhost:8080/api}") String baseUrl) {
        this.client = builder.baseUrl(baseUrl).build();
    }

    @Override
    public Optional<Recording> find(String projectId, String authorization, String sessionId) {
        try {
            Recording recording = getRecording(projectId, authorization, sessionId);
            return Optional.ofNullable(recording);
        } catch (RestClientResponseException ex) {
            return mapRecordingFailure(ex, projectId, authorization, sessionId);
        } catch (RestClientException ex) {
            throw new ReplayProblem(500, "internal", "读取 C2 Recording 失败：" + ex.getMessage());
        }
    }

    private Recording getRecording(String projectId, String authorization, String sessionId) {
        return client.get()
                .uri("/sessions/{sessionId}/recording", sessionId)
                .header("X-Project-Id", projectId)
                .headers(headers -> {
                    if (authorization != null && !authorization.isBlank()) {
                        headers.set("Authorization", authorization);
                    }
                })
                .retrieve()
                .body(Recording.class);
    }

    private Optional<Recording> mapRecordingFailure(RestClientResponseException ex,
                                                    String projectId,
                                                    String authorization,
                                                    String sessionId) {
        int http = ex.getStatusCode().value();
        String code = problemCode(ex);
        if (http == 410) {
            // 非当前 C2 契约（当前过期也是 404 recording-not-found），但上游若用 410 Gone
            // 表达“录像已过期”，直接按过期处理，绝不落到 404 的 DISABLED 分支。
            return Optional.of(expired(projectId, authorization, sessionId));
        }
        if (http != 404) {
            throw translateByStatus(http, code, "Recording");
        }
        if (CODE_RECORDING_EXPIRED.equals(code)) {
            return Optional.of(expiredMarker());
        }
        if (CODE_RECORDING_DISABLED.equals(code) || CODE_SESSION_NOT_FOUND.equals(code)) {
            return Optional.empty();
        }
        if (CODE_PROJECT_MISMATCH.equals(code)) {
            throw new ReplayProblem(403, "project-mismatch", "该 Recording 不属于当前项目");
        }
        if (CODE_UNAUTHENTICATED.equals(code)) {
            throw new ReplayProblem(401, "unauthenticated", "读取 Recording 时登录态无效");
        }
        // 其余 404（code=recording-not-found 或缺失）：同一 C2 的会话快照是唯一能区分
        // DISABLED 与 EXPIRED 的结构化来源；即使 code 是 recording-not-found 也以快照的
        // recording 为准（过期时保留真实的 retentionUntil，由状态解析器给出 EXPIRED）。
        return resolveFromSession(projectId, authorization, sessionId);
    }

    private Optional<Recording> resolveFromSession(String projectId, String authorization, String sessionId) {
        SessionResponse session;
        try {
            session = client.get()
                    .uri("/sessions/{sessionId}", sessionId)
                    .header("X-Project-Id", projectId)
                    .headers(headers -> {
                        if (authorization != null && !authorization.isBlank()) {
                            headers.set("Authorization", authorization);
                        }
                    })
                    .retrieve()
                    .body(SessionResponse.class);
        } catch (RestClientResponseException ex) {
            int http = ex.getStatusCode().value();
            if (http == 410) {
                // 会话快照 Gone：只能说明已过保留期，不能当成“录像未启用”。
                return Optional.of(expiredMarker());
            }
            if (http == 404) {
                // 会话本身不存在（session-not-found）：C2 里没有可回放的录像记录。
                // 注意 M2 的会话行不删除（只有状态变化），正常过期录像仍会走 200 + 内嵌 recording。
                return Optional.empty();
            }
            throw translateByStatus(http, problemCode(ex), "Session");
        } catch (RestClientException ex) {
            throw new ReplayProblem(500, "internal", "读取 C2 Session 失败：" + ex.getMessage());
        }
        if (session == null) {
            return Optional.empty();
        }
        Recording embedded = session.getRecording();
        if (embedded == null) {
            // 会话存在但未启用录像：M2 对 recording.enabled=false 的会话不返回 recording 对象。
            return Optional.empty();
        }
        return Optional.of(embedded);
    }

    /**
     * 上游用 410 / recording-expired 明确表示已过期、但没带 Recording 时的兜底：
     * 先尝试从会话快照取真实的 retentionUntil；取不到就返回“已过期”标记
     * （status=READY + retentionUntil=0，时间戳 0 必然早于 now），由 ReplayStatusResolver
     * 统一判为 EXPIRED。这里只构造契约内的最小 Recording，不伪造 manifestUrl 或帧数据。
     */
    private Recording expired(String projectId, String authorization, String sessionId) {
        try {
            return resolveFromSession(projectId, authorization, sessionId)
                    .orElseGet(C2RecordingReader::expiredMarker);
        } catch (ReplayProblem ex) {
            if (ex.status() == 401 || ex.status() == 403) {
                throw ex;
            }
            return expiredMarker();
        }
    }

    private static Recording expiredMarker() {
        return new Recording(RecordingMode.KEYFRAMES, Recording.StatusEnum.READY, 0L);
    }

    private static ReplayProblem translateByStatus(int http, String code, String resource) {
        if (http == 401 || CODE_UNAUTHENTICATED.equals(code)) {
            return new ReplayProblem(401, "unauthenticated", "读取 C2 " + resource + " 时登录态无效");
        }
        if (http == 403 || CODE_PROJECT_MISMATCH.equals(code)) {
            return new ReplayProblem(403, "project-mismatch", "该 " + resource + " 不属于当前项目");
        }
        return new ReplayProblem(500, "internal",
                "读取 C2 " + resource + " 失败，C2 返回 HTTP " + http);
    }

    private static String problemCode(RestClientResponseException ex) {
        try {
            String body = ex.getResponseBodyAsString(StandardCharsets.UTF_8);
            if (body == null || body.isBlank()) {
                return null;
            }
            JsonNode code = JSON.readTree(body).path("code");
            return code.isTextual() && !code.asText().isBlank() ? code.asText() : null;
        } catch (Exception ignored) {
            return null;
        }
    }
}
