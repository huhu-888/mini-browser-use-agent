package com.minibrowser.server.m5.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m2.api.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 通过 HTTP 调 M3 的 {@code POST /api/runs}。
 *
 * <p>为什么是 HTTP 而不是直接注入 M3 的 Service：直调会绕过 M1 的 JWT 鉴权和
 * projectId 过滤，等于绕过契约 C1。单应用多包的情况下，这是同应用内的一次自调用，
 * 转发的就是前端带进来的那套 JWT 与 X-Project-Id。
 *
 * <p>两个硬约束来自 M5-04（已与 M3 签收）：
 * <ul>
 *   <li><b>不自动重试。</b>POST /runs 没有幂等键，超时重试会在任务列表里多出一条，
 *       用户以为跑了两遍。这里用的 SimpleClientHttpRequestFactory 本身不重试，
 *       也**不要**在这个方法上加 @Retryable 或换带重试的客户端。</li>
 *   <li><b>connect 1s / read 3s</b>（合计最坏 4s）。配成 3s+3s=6s 会先撞前端超时，
 *       用户看到「M5 挂了」，而不是「运行没提交上」。</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "app.m5.m3.mode", havingValue = "http")
public class HttpRunTaskGateway implements RunTaskGateway {

    private static final Logger log = LoggerFactory.getLogger(HttpRunTaskGateway.class);

    private final RestClient client;
    private final ObjectMapper json;

    public HttpRunTaskGateway(
            @Value("${app.m5.m3.base-url:http://localhost:8080}") String baseUrl,
            @Value("${app.m5.m3.connect-timeout-ms:1000}") int connectTimeoutMs,
            @Value("${app.m5.m3.read-timeout-ms:3000}") int readTimeoutMs,
            ObjectMapper json) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeoutMs);
        factory.setReadTimeout(readTimeoutMs);
        this.client = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .build();
        this.json = json;
    }

    @Override
    public CreatedRun submit(String projectId, String authorization, RunTaskCommand command) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("goal", command.goal());
        body.put("startUrl", command.startUrl());
        // profileId/profileVersion 成对：模板校验阶段已保证，这里只在有值时一起带
        if (command.profileId() != null && command.profileVersion() != null) {
            body.put("profileId", command.profileId());
            body.put("profileVersion", command.profileVersion());
        }
        body.put("maxSteps", command.maxSteps());
        body.put("deadlineSeconds", command.deadlineSeconds());
        body.put("budgetTokens", command.budgetTokens());
        // 契约里只有 source，没有 sourceRef：追溯靠 M5 自己的 workflow_run 表反查
        body.put("source", command.source());

        try {
            RunTaskResponse resp = client.post()
                    .uri("/api/runs")
                    .headers(headers -> {
                        headers.setContentType(MediaType.APPLICATION_JSON);
                        headers.set("X-Project-Id", projectId);
                        if (authorization != null && !authorization.isBlank()) {
                            headers.set("Authorization", authorization);
                        }
                    })
                    .body(body)
                    .retrieve()
                    .body(RunTaskResponse.class);

            if (resp == null || resp.taskId() == null || resp.runId() == null) {
                throw new ApiException(502, "internal",
                        "M3 的 POST /runs 返回体缺少 taskId/runId，无法留痕");
            }
            return new CreatedRun(resp.taskId(), resp.runId(), resp.status());
        } catch (RestClientResponseException ex) {
            // 上游错误原样透传：400/401/403/429 的语义由 M3 定义，M5 不重新包装
            throw passthrough(ex);
        } catch (RestClientException ex) {
            // 传输层异常统一按 503 处理，**不重试**（M5-04）。
            // 必须 catch RestClientException 而不是只 catch ResourceAccessException：
            // 实测读超时时底层 SocketTimeoutException 会在响应体转换阶段被包成普通
            // RestClientException（"Error while extracting response ..."），
            // 只 catch ResourceAccessException 会漏到全局兜底，变成 500 internal。
            log.warn("M5 调 M3 POST /runs 超时/不可达（按 M5-04 不重试）: {}", ex.getMessage());
            throw new ApiException(503, "internal",
                    "M3 未在 connect 1s / read 3s 内响应，本次运行未提交成功。已按约定不自动重试，请稍后手动重试");
        }
    }

    private ApiException passthrough(RestClientResponseException ex) {
        int status = ex.getStatusCode().value();
        String code = "internal";
        String detail = "M3 返回 " + status + "：" + abbreviate(ex.getResponseBodyAsString());
        try {
            JsonNode node = json.readTree(ex.getResponseBodyAsString());
            if (node != null) {
                if (node.hasNonNull("code")) {
                    code = node.get("code").asText();
                }
                if (node.hasNonNull("detail")) {
                    detail = node.get("detail").asText();
                }
            }
        } catch (Exception ignored) {
            // 上游没按 problem+json 返回时保留原始片段，方便排查
        }
        log.warn("M3 POST /runs 返回 {} {}: {}", status, code, detail);
        return new ApiException(status, code, detail);
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= 300 ? text : text.substring(0, 300) + "…";
    }

    /** M3 {@code RunTaskResponse} 里 M5 用到的三个字段。 */
    private record RunTaskResponse(String taskId, String runId, String status) {
    }
}
