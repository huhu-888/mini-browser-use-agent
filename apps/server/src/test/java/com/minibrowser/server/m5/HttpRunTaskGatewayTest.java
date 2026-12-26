package com.minibrowser.server.m5;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m5.service.HttpRunTaskGateway;
import com.minibrowser.server.m5.service.RunTaskGateway.CreatedRun;
import com.minibrowser.server.m5.service.RunTaskGateway.RunTaskCommand;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 守 M5 调 M3 那一跳的三条硬约定（M5-04）：超时按 503、不自动重试、上游 4xx 原样透传。
 *
 * <p>为什么要单独测这个网关：这条链路只在真联调时才会走到，单元测试里一直是
 * {@code MockRunTaskGateway} 顶着。线上真出过的 bug 就藏在这里——读超时时底层
 * {@code SocketTimeoutException} 会在响应体转换阶段被包成普通 {@code RestClientException}，
 * 只 catch {@code ResourceAccessException} 会漏到全局兜底，用户看到的是 500「服务内部错误」，
 * 而不是「运行没提交上」。没有这条测试，这类退化只能靠人肉再搭一次桩才能发现。
 *
 * <p>桩用 JDK 自带的 {@link HttpServer}，不引第三方依赖，也就不会因为 mock 库升级漂移。
 */
class HttpRunTaskGatewayTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 建一个模板用不着那么多字段，只填空的那几个，其余由 Service 补默认值。 */
    private static final RunTaskCommand COMMAND = new RunTaskCommand(
            "在 example.com 搜索 golang", "https://example.com", null, null, 30, 600, 200000, "WORKFLOW");

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    /**
     * 读超时：503、耗时落在 read timeout 附近、桩只被连了一次。
     *
     * <p>「只连一次」是这里最该守的一条。POST /runs 没有幂等键，一旦有人给网关加上
     * 重试（@Retryable 或换成带重试的客户端），任务列表里就会凭空多出几条，用户以为跑了两遍。
     */
    @Test
    void readTimeoutBecomes503WithoutRetry() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        // 桩收到请求后挂住不应答，比 300ms 的读超时明显更久
        String baseUrl = start(exchange -> {
            hits.incrementAndGet();
            sleep(2000);
            writeJson(exchange, 202, "{\"taskId\":\"late\",\"runId\":\"late\",\"status\":\"QUEUED\"}");
        });

        HttpRunTaskGateway gateway = new HttpRunTaskGateway(baseUrl, 300, 300, JSON);

        long begin = System.nanoTime();
        ApiException ex = assertThrows(ApiException.class,
                () -> gateway.submit("proj_m5_test", "Bearer t", COMMAND));
        long elapsedMs = (System.nanoTime() - begin) / 1_000_000;

        assertEquals(503, ex.getStatus(), "超时必须走 503，落到 500 就说明异常没被网关接住");
        assertEquals("internal", ex.getCode());
        assertTrue(ex.getMessage().contains("不自动重试"), "文案要让用户知道要不要自己重试，实际：" + ex.getMessage());
        assertTrue(elapsedMs >= 250 && elapsedMs < 1500, "耗时应接近读超时而不是等到桩应答，实际 " + elapsedMs + "ms");
        assertEquals(1, hits.get(), "超时后不得重试，实际连了 " + hits.get() + " 次");
    }

    /**
     * 连上了但一个字节都不回（连接被对端直接关掉）。
     *
     * <p>这是真联调时踩到的形态：客户端已经把响应当成空体去转 JSON，异常类型是
     * {@code RestClientException}（Error while extracting response）而不是
     * {@code ResourceAccessException}。同样必须是 503。
     */
    @Test
    void emptyResponseBecomes503() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        String baseUrl = start(exchange -> {
            hits.incrementAndGet();
            exchange.close();
        });

        ApiException ex = assertThrows(ApiException.class,
                () -> new HttpRunTaskGateway(baseUrl, 300, 300, JSON)
                        .submit("proj_m5_test", "Bearer t", COMMAND));

        assertEquals(503, ex.getStatus());
        assertEquals(1, hits.get());
    }

    /** M3 根本连不上（进程没起）：同样 503，不能是 500。 */
    @Test
    void connectionRefusedBecomes503() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        ApiException ex = assertThrows(ApiException.class,
                () -> new HttpRunTaskGateway("http://127.0.0.1:" + closedPort, 300, 300, JSON)
                        .submit("proj_m5_test", "Bearer t", COMMAND));

        assertEquals(503, ex.getStatus());
    }

    /**
     * 上游 4xx 原样透传：状态码、code、detail 都取 M3 的，M5 不重新包装。
     *
     * <p>换个人话是：别再出现「M5 把 M3 的 profile-version-invalid 改写成了 internal」，
     * 那样前端就没法按 code 给出针对性引导。
     */
    @Test
    void upstream4xxIsPassedThroughUntouched() throws Exception {
        String body = "{\"type\":\"urn:minibrowser:error:profile-version-invalid\","
                + "\"title\":\"Profile 版本不存在或不可用\",\"status\":400,"
                + "\"detail\":\"profile prof_abc 没有 version 3\","
                + "\"code\":\"profile-version-invalid\"}";
        String baseUrl = start(exchange -> writeJson(exchange, 400, body));

        ApiException ex = assertThrows(ApiException.class,
                () -> new HttpRunTaskGateway(baseUrl, 300, 300, JSON)
                        .submit("proj_m5_test", "Bearer t", COMMAND));

        assertEquals(400, ex.getStatus());
        assertEquals("profile-version-invalid", ex.getCode());
        assertEquals("profile prof_abc 没有 version 3", ex.getMessage());
    }

    /**
     * 正常路径：拿到 taskId/runId，且转发的内容符合契约。
     *
     * <p>顺带守两件容易改坏的事：{@code source} 必须是 WORKFLOW（不传 M3 会记成 MANUAL，
     * 任务列表里就分不出工作流发起的任务）；身份靠头透传，请求体里不能出现 projectId。
     */
    @Test
    void successForwardsIdentityAndSource() throws Exception {
        AtomicReference<String> project = new AtomicReference<>();
        AtomicReference<String> auth = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        String baseUrl = start(exchange -> {
            project.set(exchange.getRequestHeaders().getFirst("X-Project-Id"));
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            writeJson(exchange, 202, "{\"taskId\":\"task_1\",\"runId\":\"run_1\",\"status\":\"QUEUED\"}");
        });

        CreatedRun created = new HttpRunTaskGateway(baseUrl, 300, 300, JSON)
                .submit("proj_m5_test", "Bearer jwt-token", COMMAND);

        assertEquals("task_1", created.taskId());
        assertEquals("run_1", created.runId());
        assertEquals("QUEUED", created.status());
        assertEquals("proj_m5_test", project.get());
        assertEquals("Bearer jwt-token", auth.get());

        JsonNode sent = JSON.readTree(body.get());
        assertEquals("WORKFLOW", sent.get("source").asText());
        assertEquals("https://example.com", sent.get("startUrl").asText());
        assertEquals(30, sent.get("maxSteps").asInt());
        // profile 没配时不能带空值过去：M3 对 profileId/profileVersion 是成对强校验
        assertTrue(sent.get("profileId") == null, "没配 profile 时不该出现 profileId 字段");
    }

    // --- 桩 ---

    private interface Handler {
        void handle(HttpExchange exchange) throws IOException;
    }

    private String start(Handler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/runs", exchange -> {
            try {
                handler.handle(exchange);
            } catch (RuntimeException ignored) {
                // 客户端超时先走人时写响应会抛 IOException，桩里不该因此炸掉整个用例
            }
        });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        assertNotNull(server.getAddress());
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void writeJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
