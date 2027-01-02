package com.minibrowser.server.m3.client;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class HttpMediaClient implements MediaClient {
    private final RestClient client;
    @Autowired public HttpMediaClient(
            @Value("${app.m3.contract-base-url:http://localhost:8080/api}") String baseUrl) {
        this(ClientHttpSupport.timeoutBuilder(ClientHttpSupport.DEFAULT_CONNECT_TIMEOUT_MS,
                ClientHttpSupport.DEFAULT_READ_TIMEOUT_MS), baseUrl);
    }
    // 测试用构造器：使用调用方提供的 RestClient.Builder（可先绑定 MockRestServiceServer）；不改动 builder 的 requestFactory。
    public HttpMediaClient(RestClient.Builder builder, String baseUrl) {
        this.client = builder.baseUrl(ClientHttpSupport.normalizeBaseUrl(baseUrl)).build();
    }
    @Override public String reSign(String projectId, String bearerToken, String key) {
        ClientHttpSupport.requireText(projectId, "projectId");
        ClientHttpSupport.requireText(key, "key");
        String operation = "POST /media/" + key + "/re-sign";
        String authorization = ClientHttpSupport.authorizationHeaderValue(bearerToken);
        ClientHttpSupport.RawResponse response = ClientHttpSupport.call(operation, () -> ClientHttpSupport.exchange(client.post()
                        .uri("/media/{key}/re-sign", key).headers(headers -> {
                            headers.set("X-Project-Id", projectId);
                            if (authorization != null) headers.set("Authorization", authorization);
                        })));
        if (!response.is2xx()) throw ClientHttpSupport.fail(operation, response.status(), response.body());
        MediaUrlWire wire = ClientHttpSupport.decode(operation, response, MediaUrlWire.class);
        if (ClientHttpSupport.isBlank(wire.key()) || ClientHttpSupport.isBlank(wire.url()) || wire.expiresAt() == null)
            throw ClientHttpSupport.invalidResponse(operation, "上游 MediaUrl 缺少必填字段（key/url/expiresAt）", response.body());
        return wire.url();
    }
    @JsonIgnoreProperties(ignoreUnknown = true) private record MediaUrlWire(String key, String url, Long expiresAt) {}
}
