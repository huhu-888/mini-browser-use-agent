package com.minibrowser.server.m2.worker;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 通过 HTTP 调 browser-worker。
 *
 * <p>超时分成两档，因为两件事的合理耗时差一个数量级：
 * <ul>
 *   <li>{@code start} 要等 Playwright 起一个真 Chromium，冷启动 3~8 秒很正常。
 *       超时设短了会把"正常但慢"误判成"worker 挂了"，调用方拿到 503 去重试，
 *       反而堆出一串起不来的浏览器进程。</li>
 *   <li>{@code stop} 只是关进程，5 秒还关不掉就说明出问题了，不该继续等。</li>
 * </ul>
 */
@Component
public class HttpWorkerGateway implements WorkerGateway {

    private static final Logger log = LoggerFactory.getLogger(HttpWorkerGateway.class);

    private final String workerUrl;
    private final RestClient http;
    private final RestClient httpLong;
    private final RestClient httpAct;

    public HttpWorkerGateway(
            @Value("${app.m2.worker-url:http://localhost:8081}") String workerUrl,
            @Value("${app.m2.worker-start-timeout-ms:15000}") long startTimeoutMs,
            @Value("${app.m2.worker-stop-timeout-ms:5000}") long stopTimeoutMs,
            @Value("${app.m2.worker-act-timeout-ms:40000}") long actTimeoutMs) {
        this.workerUrl = workerUrl;
        this.http = client(workerUrl, stopTimeoutMs);
        this.httpLong = client(workerUrl, startTimeoutMs);
        // act 单独一档，因为它是唯一"同步等页面反应"的调用：worker 侧单动作上限 8s、
        // 导航 15s、wait 动作最多 10s，再算上排队，40s 是"确实卡死了"和"页面就是慢"的分界。
        // 复用 start 的 15s 会把正常但慢的导航误判成 worker 挂了。
        this.httpAct = client(workerUrl, actTimeoutMs);
    }

    private static RestClient client(String baseUrl, long timeoutMs) {
        HttpClient jdk = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.min(timeoutMs, 3000)))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(jdk);
        factory.setReadTimeout(Duration.ofMillis(timeoutMs));
        return RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    @Override
    public WorkerHandle start(String sessionId, int width, int height, String storageRef,
                              List<String> allowedDomains) {
        try {
            // 用 HashMap 而不是 Map.of：Map.of 不接受 null 值，而 storageRef 在匿名会话里
            // 就是 null。匿名会话不该多发一个 "storageRef": null 的键——worker 那边靠
            // 缺键和空串都走进匿名分支，但少发一个键能让抓包时一眼看出"这次没带凭据"。
            Map<String, Object> body = new HashMap<>();
            body.put("sessionId", sessionId);
            body.put("viewport", Map.of("width", width, "height", height));
            if (storageRef != null && !storageRef.isBlank()) {
                body.put("storageRef", storageRef);
            }
            // 导航白名单随启动下发：空 list 表示不限（worker 侧跳过拦截）；坏 JSON 时
            // SessionService 给的是哨兵 List.of(" ")，原样下发即可，worker 用同一后缀匹配
            // 规则会拒绝所有主机。永远发这个键（哪怕空表），让 worker 不必猜"没带"的含义。
            body.put("allowedDomains", allowedDomains == null ? List.of() : allowedDomains);
            WorkerStartResponse res = httpLong.post()
                    .uri("/internal/sessions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(WorkerStartResponse.class);
            if (res == null || res.workerId() == null) {
                throw new WorkerUnavailableException("worker 返回空响应，sessionId=" + sessionId);
            }
            log.info("M2 worker 已启动会话 {} -> {}", sessionId, res.workerId());
            return new WorkerHandle(res.workerId(), workerUrl);
        } catch (WorkerUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw new WorkerUnavailableException("调用 worker 启动失败，sessionId=" + sessionId, e);
        }
    }

    @Override
    public void stop(String sessionId) {
        try {
            http.delete()
                    .uri("/internal/sessions/{id}", sessionId)
                    .retrieve()
                    .toBodilessEntity();
        } catch (HttpClientErrorException e) {
            // 幂等语义：worker 说"没这个会话"（404）不算错误，会话本来就要没了。
            // 其余 4xx 是请求本身不被接受（不是"已关闭"），不能假装成功。
            if (e.getStatusCode().value() == 404) {
                return;
            }
            throw new WorkerUnavailableException(
                    "worker 拒绝关闭会话（HTTP " + e.getStatusCode().value() + "），sessionId=" + sessionId, e);
        } catch (Exception e) {
            // 连接失败、超时、5xx：浏览器是否真的停了**无法确认**。不能吞掉后让上层
            // 写 STOPPED 并广播——那会造出一条"库里已结束、Chromium 还在占容量"的幽灵状态。
            // 抛给 Service：会话保持 STOPPING，由 reaper 下一轮重试。
            throw new WorkerUnavailableException("调用 worker 关闭会话失败，sessionId=" + sessionId, e);
        }
    }

    @Override
    public boolean isAlive(String sessionId) {
        try {
            http.get()
                    .uri("/internal/sessions/{id}", sessionId)
                    .retrieve()
                    .toBodilessEntity();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public Capture capture(String sessionId, String observationId, int quality, int maxNodes) {
        WorkerObservationResponse res;
        try {
            res = httpLong.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/internal/sessions/{id}/observation")
                            .queryParam("quality", quality)
                            .queryParamIfPresent("observationId", Optional.ofNullable(observationId))
                            .build(sessionId))
                    .retrieve()
                    .body(WorkerObservationResponse.class);
        } catch (Exception e) {
            throw new WorkerUnavailableException("调用 worker 取观察失败，sessionId=" + sessionId, e);
        }
        if (res == null) {
            throw new WorkerUnavailableException("worker 返回空观察，sessionId=" + sessionId);
        }
        byte[] jpeg = null;
        int shotW = 0;
        int shotH = 0;
        if (res.screenshot() != null && res.screenshot().base64() != null) {
            try {
                jpeg = Base64.getDecoder().decode(res.screenshot().base64());
                shotW = res.screenshot().width();
                shotH = res.screenshot().height();
            } catch (IllegalArgumentException e) {
                // base64 坏了不是"没有图"，是传输被截断。按无图继续比抛 500 合理：
                // 观察的主体是节点表，图只是附件。
                log.warn("worker 返回的截图 base64 解不开，按无图继续，sessionId={}", sessionId);
                jpeg = null;
            }
        }
        int vw = res.viewport() == null ? 0 : res.viewport().width();
        int vh = res.viewport() == null ? 0 : res.viewport().height();
        List<Node> nodes = res.nodes() == null ? List.of() : res.nodes();
        return new Capture(res.url(), res.title(), vw, vh, nodes,
                res.nodeTotal(), res.truncated(), jpeg, shotW, shotH);
    }

    @Override
    public ActOutcome act(String sessionId, ActCommand cmd) {
        WorkerActResponse res;
        try {
            res = httpAct.post()
                    .uri("/internal/sessions/{id}/act", sessionId)
                    .contentType(MediaType.APPLICATION_JSON)
                    // 直接把内部 record 交出去：这一层已经是"server 内部协议"，
                    // 再包一个 map 只会多一处需要同步改的地方
                    .body(cmd)
                    .retrieve()
                    .body(WorkerActResponse.class);
        } catch (HttpClientErrorException e) {
            // 409 是 worker 在说"你手里的 observationId 不是这一帧"。它不是故障，
            // 是状态冲突，必须原样冒到 HTTP 面上去变 409 —— 吞成 503 会让调用方重试，
            // 而重试同一个旧 observationId 永远不会成功。
            if (e.getStatusCode().value() == 409) {
                throw new StaleObservationException(sessionId);
            }
            if (e.getStatusCode().value() == 404) {
                throw new WorkerUnavailableException(
                        "worker 上已经没有会话 " + sessionId + "（worker 可能重启过），请重建会话");
            }
            throw new WorkerUnavailableException("调用 worker 执行动作失败，sessionId=" + sessionId, e);
        } catch (Exception e) {
            throw new WorkerUnavailableException("调用 worker 执行动作失败，sessionId=" + sessionId, e);
        }
        if (res == null) {
            throw new WorkerUnavailableException("worker 返回空结果，sessionId=" + sessionId);
        }
        return new ActOutcome(res.ok(), res.pageChanged(), res.staleRef(), res.url(),
                res.errorCode(), res.errorMessage());
    }

    @Override
    public byte[] snapshot(String sessionId, int quality) {
        try {
            return httpLong.get()
                    .uri("/internal/sessions/{id}/screenshot?quality={q}", sessionId, quality)
                    .retrieve()
                    .body(byte[].class);
        } catch (HttpClientErrorException.NotFound e) {
            throw new WorkerUnavailableException(
                    "worker 上已经没有会话 " + sessionId + "（worker 可能重启过），请重建会话");
        } catch (Exception e) {
            throw new WorkerUnavailableException("调用 worker 取存证帧失败，sessionId=" + sessionId, e);
        }
    }

    @Override
    public void input(String sessionId, InputCommand cmd) {
        try {
            http.post()
                    .uri("/internal/sessions/{id}/input", sessionId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(cmd)
                    .retrieve()
                    .toBodilessEntity();
        } catch (HttpClientErrorException.NotFound e) {
            throw new WorkerUnavailableException(
                    "worker 上已经没有会话 " + sessionId + "（worker 可能重启过），请重建会话");
        } catch (Exception e) {
            // 用 http（stop 那一档 5s）而不是 httpAct（40s）：一次人工输入是"发个事件就返回"，
            // 不像 act 那样要等页面反应。5 秒还没返回，说明 worker 的会话线程被别的东西卡住了
            // （比如一次正在跑的 act），这时候继续等只会让人的鼠标感觉彻底失灵。
            throw new WorkerUnavailableException("调用 worker 执行人工输入失败，sessionId=" + sessionId, e);
        }
    }

    record WorkerStartResponse(String workerId) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record WorkerActResponse(boolean ok, boolean pageChanged, boolean staleRef,
                             String url, String errorCode, String errorMessage) {
    }

    /**
     * worker 的原始响应。字段名和 {@code WorkerObservation} 一一对应。
     *
     * <p>这里不复用对外契约的 DTO：内部结构变了不该惊动契约，契约变了也不该逼 worker 跟着改。
     * 中间这层映射看起来是"重复定义"，实际上是把两个独立演进的东西隔开的那道墙。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record WorkerObservationResponse(String url, String title, Viewport viewport,
                                     int nodeTotal, boolean truncated,
                                     List<Node> nodes, Shot screenshot) {
        record Viewport(int width, int height) {
        }

        record Shot(int width, int height, String format, String base64) {
        }
    }
}
