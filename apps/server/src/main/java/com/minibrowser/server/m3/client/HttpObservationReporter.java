package com.minibrowser.server.m3.client;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component @lombok.extern.slf4j.Slf4j
public class HttpObservationReporter implements ObservationReporter {
    private final RestClient client;
    private final String serviceToken;
    // 生产构造器：自建短超时 RestClient（连接/读取各 5s），避免上报拖慢会话主流程。
    @Autowired public HttpObservationReporter(
            @Value("${app.m3.contract-base-url:http://localhost:8080/api}") String baseUrl,
            @Value("${app.security.service-token:}") String serviceToken) {
        this(ClientHttpSupport.timeoutBuilder(ClientHttpSupport.SHORT_TIMEOUT_MS, ClientHttpSupport.SHORT_TIMEOUT_MS),
                baseUrl, serviceToken);
    }
    // 测试用构造器：使用调用方提供的 RestClient.Builder（可先绑定 MockRestServiceServer）；不改动 builder 的 requestFactory。
    public HttpObservationReporter(RestClient.Builder builder, String baseUrl, String serviceToken) {
        this.client = builder.baseUrl(ClientHttpSupport.normalizeBaseUrl(baseUrl)).build();
        this.serviceToken = serviceToken == null ? "" : serviceToken.trim();
    }
    @Override public boolean report(String profileId, Integer profileVersion, String result, String runId,
                          int stepIndex, long observedAt) {
        if (serviceToken.isEmpty()) {
            log.warn("未配置 app.security.service-token，跳过 Profile 观测上报（profileId={}, result={}, runId={}）", profileId, result, runId);
            return false;
        }
        if (ClientHttpSupport.isBlank(profileId) || profileVersion == null || ClientHttpSupport.isBlank(result)
                || ClientHttpSupport.isBlank(runId)) {
            log.warn("Profile 观测上报参数不完整，跳过（profileId={}, profileVersion={}, result={}, runId={}）",
                    profileId, profileVersion, result, runId);
            return false;
        }
        String operation = "POST /profiles/" + profileId + "/observations";
        ReportBody body = new ReportBody(profileVersion, result, runId, stepIndex, observedAt);
        try {
            ClientHttpSupport.RawResponse response = ClientHttpSupport.call(operation, () -> ClientHttpSupport.exchange(
                    client.post().uri("/profiles/{profileId}/observations", profileId).header("X-Service-Token", serviceToken)
                            .contentType(MediaType.APPLICATION_JSON).body(ClientHttpSupport.toJson(body))));
            if (response.is2xx()) return true;
            M3ClientException error = ClientHttpSupport.errorFrom(response.status(), response.body());
            log.warn("Profile 观测上报失败（不重试）：{} status={} code={} detail={}", operation, error.status(), error.code(), error.detail());
            return false;
        } catch (M3ClientException ex) {
            log.warn("Profile 观测上报失败（不重试）：{} status={} code={} detail={}", operation, ex.status(), ex.code(), ex.detail());
            return false;
        } catch (RuntimeException ex) {
            log.warn("Profile 观测上报异常（不重试）：{} {}", operation, ex.toString());
            return false;
        }
    }
    @JsonInclude(JsonInclude.Include.NON_NULL) private record ReportBody(Integer profileVersion, String result, String runId,
            int stepIndex, long observedAt) {}
}
