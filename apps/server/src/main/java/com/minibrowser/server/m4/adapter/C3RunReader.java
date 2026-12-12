package com.minibrowser.server.m4.adapter;

import com.minibrowser.server.contract.model.RunDetail;
import com.minibrowser.server.m4.api.ReplayProblem;
import com.minibrowser.server.m4.port.RunReader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.UUID;

/**
 * 按 C3 的 HTTP 契约读取 Run。
 *
 * <p>这里刻意不 import {@code m3} 的 Service 或 Entity。M3 落实现前后都能保持同一条
 * 调用路径；M3 尚未实现时，运行中的真实请求会得到 run-not-found，单元测试则注入桩。
 */
@Component
public class C3RunReader implements RunReader {

    private final RestClient client;

    public C3RunReader(RestClient.Builder builder,
                       @Value("${app.m4.contract-base-url:http://localhost:8080/api}") String baseUrl) {
        this.client = builder.baseUrl(baseUrl).build();
    }

    @Override
    public RunDetail get(String projectId, String authorization, UUID runId) {
        try {
            RunDetail run = client.get()
                    .uri("/runs/{runId}", runId)
                    .header("X-Project-Id", projectId)
                    .headers(headers -> {
                        if (authorization != null && !authorization.isBlank()) {
                            headers.set("Authorization", authorization);
                        }
                    })
                    .retrieve()
                    .body(RunDetail.class);
            if (run == null) {
                throw new ReplayProblem(500, "internal", "C3 返回了空的 Run 响应");
            }
            return run;
        } catch (RestClientResponseException ex) {
            throw translateRunError(ex);
        } catch (RestClientException ex) {
            throw new ReplayProblem(500, "internal", "读取 C3 Run 失败：" + ex.getMessage());
        }
    }

    private static ReplayProblem translateRunError(RestClientResponseException ex) {
        return switch (ex.getStatusCode().value()) {
            case 401 -> new ReplayProblem(401, "unauthenticated", "读取 Run 时登录态无效");
            case 403 -> new ReplayProblem(403, "project-mismatch", "该 Run 不属于当前项目");
            case 404 -> new ReplayProblem(404, "run-not-found", "本项目内不存在该 Run，或已过保留期");
            default -> new ReplayProblem(500, "internal",
                    "读取 C3 Run 失败，C3 返回 HTTP " + ex.getStatusCode().value());
        };
    }
}
