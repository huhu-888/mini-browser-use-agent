package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * {@link MediaClient} 的 RestClient 实现。
 *
 * <p>请求 {@code POST ${app.m3.contract-base-url}/media/{key}/re-sign}（无请求体），
 * 携带 {@code Authorization: Bearer <token>} 与 {@code X-Project-Id}。成功返回 200 与
 * {@code MediaUrl{key,url,expiresAt}}，本类只把新的预签名 {@code url} 交给调用方。
 * 上游错误统一转换为 {@link M3ClientException}（保留 HTTP status 与 problem code，
 * 例如 404 {@code media-not-found}、403 {@code project-mismatch}、400 {@code invalid-argument}、
 * 401 {@code unauthenticated}）。
 */
@Component
public class HttpMediaClient implements MediaClient {

    private final RestClient client;

    /**
     * 生产构造器：自建 RestClient，base-url 取 {@code app.m3.contract-base-url}，默认
     * {@code http://localhost:8080/api}（已含 {@code /api} 前缀）。
     */
    @Autowired
    public HttpMediaClient(
            @Value("${app.m3.contract-base-url:http://localhost:8080/api}") String baseUrl) {
        this(ClientHttpSupport.timeoutBuilder(ClientHttpSupport.DEFAULT_CONNECT_TIMEOUT_MS,
                ClientHttpSupport.DEFAULT_READ_TIMEOUT_MS), baseUrl);
    }

    /**
     * 测试用构造器：使用调用方提供的 {@link RestClient.Builder}
     * （可先绑定 {@code MockRestServiceServer}）；不改动 builder 的 requestFactory。
     */
    public HttpMediaClient(RestClient.Builder builder, String baseUrl) {
        this.client = builder.baseUrl(ClientHttpSupport.normalizeBaseUrl(baseUrl)).build();
    }

    @Override
    public String reSign(String projectId, String bearerToken, String key) {
        ClientHttpSupport.requireText(projectId, "projectId");
        ClientHttpSupport.requireText(key, "key");
        String operation = "POST /media/" + key + "/re-sign";
        String authorization = ClientHttpSupport.authorizationHeaderValue(bearerToken);
        ClientHttpSupport.RawResponse response = ClientHttpSupport.call(operation, () -> ClientHttpSupport.exchange(
                client.post()
                        .uri("/media/{key}/re-sign", key)
                        .headers(headers -> {
                            headers.set("X-Project-Id", projectId);
                            if (authorization != null) {
                                headers.set("Authorization", authorization);
                            }
                        })));
        if (!response.is2xx()) {
            throw ClientHttpSupport.fail(operation, response.status(), response.body());
        }
        MediaUrlWire wire = ClientHttpSupport.decode(operation, response, MediaUrlWire.class);
        if (ClientHttpSupport.isBlank(wire.key())
                || ClientHttpSupport.isBlank(wire.url())
                || wire.expiresAt() == null) {
            throw ClientHttpSupport.invalidResponse(operation,
                    "上游 MediaUrl 缺少必填字段（key/url/expiresAt）", response.body());
        }
        return wire.url();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record MediaUrlWire(String key, String url, Long expiresAt) {
    }
}
