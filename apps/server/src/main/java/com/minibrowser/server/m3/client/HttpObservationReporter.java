package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * {@link ObservationReporter} 的 RestClient 实现。
 *
 * <p>请求 {@code POST ${app.m3.contract-base-url}/profiles/{profileId}/observations}：
 * <ul>
 *   <li>认证只使用 {@code X-Service-Token: ${app.security.service-token:}}，不发送 Authorization 与 X-Project-Id；</li>
 *   <li>请求体严格只有 {@code profileVersion, result, runId, stepIndex, observedAt} 五个字段；</li>
 *   <li>service-token 为空时不发送任何请求，warn 后返回 false；</li>
 *   <li>任何非 2xx、网络异常或超时只 warn 并返回 false，不重试、不向调用方抛异常；</li>
 *   <li>200 与 202（重放）都算成功。</li>
 * </ul>
 */
@Component
public class HttpObservationReporter implements ObservationReporter {

    private static final Logger log = LoggerFactory.getLogger(HttpObservationReporter.class);

    private final RestClient client;
    private final String serviceToken;

    /**
     * 生产构造器：自建短超时 RestClient（连接/读取各 5s），避免上报拖慢会话主流程。
     */
    @Autowired
    public HttpObservationReporter(
            @Value("${app.m3.contract-base-url:http://localhost:8080/api}") String baseUrl,
            @Value("${app.security.service-token:}") String serviceToken) {
        this(ClientHttpSupport.timeoutBuilder(ClientHttpSupport.SHORT_TIMEOUT_MS, ClientHttpSupport.SHORT_TIMEOUT_MS),
                baseUrl, serviceToken);
    }

    /**
     * 测试用构造器：使用调用方提供的 {@link RestClient.Builder}
     * （可先绑定 {@code MockRestServiceServer}）；不改动 builder 的 requestFactory。
     */
    public HttpObservationReporter(RestClient.Builder builder, String baseUrl, String serviceToken) {
        this.client = builder.baseUrl(ClientHttpSupport.normalizeBaseUrl(baseUrl)).build();
        this.serviceToken = serviceToken == null ? "" : serviceToken.trim();
    }

    @Override
    public boolean report(String profileId, Integer profileVersion, String result, String runId,
                          int stepIndex, long observedAt) {
        if (serviceToken.isEmpty()) {
            log.warn("未配置 app.security.service-token，跳过 Profile 观测上报（profileId={}, result={}, runId={}）",
                    profileId, result, runId);
            return false;
        }
        if (ClientHttpSupport.isBlank(profileId)
                || profileVersion == null
                || ClientHttpSupport.isBlank(result)
                || ClientHttpSupport.isBlank(runId)) {
            log.warn("Profile 观测上报参数不完整，跳过（profileId={}, profileVersion={}, result={}, runId={}）",
                    profileId, profileVersion, result, runId);
            return false;
        }
        String operation = "POST /profiles/" + profileId + "/observations";
        ReportBody body = new ReportBody(profileVersion, result, runId, stepIndex, observedAt);
        try {
            ClientHttpSupport.RawResponse response = ClientHttpSupport.call(operation, () -> ClientHttpSupport.exchange(
                    client.post()
                            .uri("/profiles/{profileId}/observations", profileId)
                            .header("X-Service-Token", serviceToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(ClientHttpSupport.toJson(body))));
            if (response.is2xx()) {
                return true;
            }
            M3ClientException error = ClientHttpSupport.errorFrom(response.status(), response.body());
            log.warn("Profile 观测上报失败（不重试）：{} status={} code={} detail={}",
                    operation, error.status(), error.code(), error.detail());
            return false;
        } catch (M3ClientException ex) {
            log.warn("Profile 观测上报失败（不重试）：{} status={} code={} detail={}",
                    operation, ex.status(), ex.code(), ex.detail());
            return false;
        } catch (RuntimeException ex) {
            log.warn("Profile 观测上报异常（不重试）：{} {}", operation, ex.toString());
            return false;
        }
    }

    /**
     * 上报请求体：字段集合与顺序严格对应 M6 {@code ProfileObservationRequest}
     * （profileVersion, result, runId, stepIndex, observedAt），不允许出现额外字段。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record ReportBody(
            Integer profileVersion,
            String result,
            String runId,
            int stepIndex,
            long observedAt
    ) {
    }
}
