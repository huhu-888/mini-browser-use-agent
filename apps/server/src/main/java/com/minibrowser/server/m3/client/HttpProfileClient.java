package com.minibrowser.server.m3.client;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * {@link ProfileClient} 的 RestClient 实现。
 *
 * <p>请求 {@code GET ${app.m3.contract-base-url}/profiles/{profileId}}，
 * 携带 {@code Authorization: Bearer <token>} 与 {@code X-Project-Id}。
 * 上游错误统一转换为 {@link M3ClientException}（保留 HTTP status 与 problem code，
 * 例如 404 {@code profile-not-found}、410 {@code profile-deleted}、403 {@code project-mismatch}）。
 */
@Component
public class HttpProfileClient implements ProfileClient {

    private final RestClient client;

    /**
     * 生产构造器：自建 RestClient，base-url 取 {@code app.m3.contract-base-url}，默认
     * {@code http://localhost:8080/api}（已含 {@code /api} 前缀）。
     */
    @Autowired
    public HttpProfileClient(
            @Value("${app.m3.contract-base-url:http://localhost:8080/api}") String baseUrl) {
        this(ClientHttpSupport.timeoutBuilder(ClientHttpSupport.DEFAULT_CONNECT_TIMEOUT_MS,
                ClientHttpSupport.DEFAULT_READ_TIMEOUT_MS), baseUrl);
    }

    /**
     * 测试用构造器：使用调用方提供的 {@link RestClient.Builder}
     * （可先绑定 {@code MockRestServiceServer}）；不改动 builder 的 requestFactory。
     */
    public HttpProfileClient(RestClient.Builder builder, String baseUrl) {
        this.client = builder.baseUrl(ClientHttpSupport.normalizeBaseUrl(baseUrl)).build();
    }

    @Override
    public ProfileInfo getProfile(String projectId, String bearerToken, String profileId) {
        ClientHttpSupport.requireText(projectId, "projectId");
        ClientHttpSupport.requireText(profileId, "profileId");
        String operation = "GET /profiles/" + profileId;
        String authorization = ClientHttpSupport.authorizationHeaderValue(bearerToken);
        ClientHttpSupport.RawResponse response = ClientHttpSupport.call(operation, () -> ClientHttpSupport.exchange(
                client.get()
                        .uri("/profiles/{profileId}", profileId)
                        .headers(headers -> {
                            headers.set("X-Project-Id", projectId);
                            if (authorization != null) {
                                headers.set("Authorization", authorization);
                            }
                        })));
        if (!response.is2xx()) {
            throw ClientHttpSupport.fail(operation, response.status(), response.body());
        }
        ProfileInfo info = ClientHttpSupport.decode(operation, response, ProfileInfo.class);
        if (ClientHttpSupport.isBlank(info.profileId())
                || ClientHttpSupport.isBlank(info.profileRef())
                || ClientHttpSupport.isBlank(info.status())
                || info.currentVersion() == null) {
            throw ClientHttpSupport.invalidResponse(operation,
                    "上游 ProfileMeta 缺少必填字段（profileId/profileRef/status/currentVersion）",
                    response.body());
        }
        return info;
    }
}
