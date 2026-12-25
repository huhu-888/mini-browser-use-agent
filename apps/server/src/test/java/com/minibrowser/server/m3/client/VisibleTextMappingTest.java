package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * {@link HttpSessionClient#observe} 对上游 observation JSON 中页面可见正文三字段
 * （visibleText / visibleTextTruncated / visibleTextLength）的映射回归测试，
 * 以及 {@link ObservationInfo} 的跨版本构造兼容。
 *
 * <p>所有映射用例都真实经过 {@code client.observe(...)} 的 HTTP 交换与 Jackson 反序列化路径
 * （RestClient + MockRestServiceServer 回放上游响应体），不直接构造 record 伪造结果。</p>
 */
class VisibleTextMappingTest {

    private static final String BASE = "http://m2-test.local/api";
    private static final String SESSION = "sess-visible-text";
    private static final String PROJECT = "project-1";
    private static final String TOKEN = "jwt-token";

    private final ObjectMapper mapper = new ObjectMapper();
    private MockRestServiceServer server;
    private HttpSessionClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new HttpSessionClient(builder, BASE);
    }

    // ------------------------------------------------------------------
    // 正常映射
    // ------------------------------------------------------------------

    @Test
    void observeMapsFullVisibleTextPayload() throws Exception {
        Map<String, Object> payload = basePayload();
        payload.put("visibleText", "第一段正文\n第二段 \"quoted\" 正文");
        payload.put("visibleTextTruncated", true);
        payload.put("visibleTextLength", 123456);
        stubObservation(mapper.writeValueAsString(payload));

        ObservationInfo obs = client.observe(SESSION, PROJECT, TOKEN);

        assertThat(obs.visibleText()).isEqualTo("第一段正文\n第二段 \"quoted\" 正文");
        assertThat(obs.visibleTextTruncated()).isTrue();
        assertThat(obs.visibleTextLength()).isEqualTo(123456);
        // 既有字段映射不受新增字段影响
        assertThat(obs.observationId()).isEqualTo("obs-visible-1");
        assertThat(obs.controlHolder()).isEqualTo("AGENT");
        assertThat(obs.controlVersion()).isEqualTo(3);
        assertThat(obs.url()).isEqualTo("https://example.com/article");
        assertThat(obs.title()).isEqualTo("Visible Text Article");
        assertThat(obs.nodes()).hasSize(1);
        assertThat(obs.nodes().get(0).name()).isEqualTo("继续阅读");
        assertThat(obs.capturedAt()).isEqualTo(1800000002500L);
        server.verify();
    }

    @Test
    void observePreservesEmptyVisibleTextAsEmptyStringNotNull() throws Exception {
        Map<String, Object> payload = basePayload();
        payload.put("visibleText", "");
        payload.put("visibleTextTruncated", false);
        payload.put("visibleTextLength", 0);
        stubObservation(mapper.writeValueAsString(payload));

        ObservationInfo obs = client.observe(SESSION, PROJECT, TOKEN);

        assertThat(obs.visibleText()).isNotNull().isEmpty();
        assertThat(obs.visibleTextTruncated()).isNotNull().isFalse();
        assertThat(obs.visibleTextLength()).isNotNull().isZero();
        server.verify();
    }

    @Test
    void observePreservesVisibleTextWhitespaceAndSpecialCharactersVerbatim() throws Exception {
        String text = "  首行\t缩进\n第二行 \"引号\" 与反斜杠 \\ 和 emoji 😀  \n";
        Map<String, Object> payload = basePayload();
        payload.put("visibleText", text);
        payload.put("visibleTextTruncated", true);
        payload.put("visibleTextLength", 4096);
        stubObservation(mapper.writeValueAsString(payload));

        ObservationInfo obs = client.observe(SESSION, PROJECT, TOKEN);

        assertThat(obs.visibleText()).isEqualTo(text);
        assertThat(obs.visibleTextTruncated()).isTrue();
        assertThat(obs.visibleTextLength()).isEqualTo(4096);
        server.verify();
    }

    // ------------------------------------------------------------------
    // 显式 null / 字段缺失
    // ------------------------------------------------------------------

    @Test
    void observeKeepsExplicitNullVisibleTextFieldsAsNull() throws Exception {
        Map<String, Object> payload = basePayload();
        payload.put("visibleText", null);
        payload.put("visibleTextTruncated", null);
        payload.put("visibleTextLength", null);
        String body = mapper.writeValueAsString(payload);
        // 确认夹具确实是「显式 null」而不是「字段缺失」
        assertThat(body).contains("\"visibleText\":null");
        assertThat(body).contains("\"visibleTextTruncated\":null");
        assertThat(body).contains("\"visibleTextLength\":null");
        stubObservation(body);

        ObservationInfo obs = client.observe(SESSION, PROJECT, TOKEN);

        assertThat(obs.visibleText()).isNull();
        assertThat(obs.visibleTextTruncated()).isNull();
        assertThat(obs.visibleTextLength()).isNull();
        assertThat(obs.observationId()).isEqualTo("obs-visible-1");
        server.verify();
    }

    @Test
    void observeMapsLegacyServerWithoutVisibleTextFieldsToNull() throws Exception {
        // 旧服务端：三个字段完全不出现在 JSON 中
        String body = mapper.writeValueAsString(basePayload());
        assertThat(body).doesNotContain("visibleText");
        stubObservation(body);

        ObservationInfo obs = client.observe(SESSION, PROJECT, TOKEN);

        assertThat(obs.visibleText()).isNull();
        assertThat(obs.visibleTextTruncated()).isNull();
        assertThat(obs.visibleTextLength()).isNull();
        assertThat(obs.observationId()).isEqualTo("obs-visible-1");
        assertThat(obs.url()).isEqualTo("https://example.com/article");
        assertThat(obs.nodes()).hasSize(1);
        server.verify();
    }

    @Test
    void observeMapsNewServerOmittedVisibleTextWithFalseFlagAndZeroLength() throws Exception {
        // 新 M2 读取失败真实形态：visibleText 被 NON_NULL 省略，但 flag=false、length=0 仍在
        Map<String, Object> payload = basePayload();
        payload.put("visibleTextTruncated", false);
        payload.put("visibleTextLength", 0);
        String body = mapper.writeValueAsString(payload);
        assertThat(body).doesNotContain("\"visibleText\":");
        assertThat(body).contains("\"visibleTextTruncated\":false");
        assertThat(body).contains("\"visibleTextLength\":0");
        stubObservation(body);

        ObservationInfo obs = client.observe(SESSION, PROJECT, TOKEN);

        assertThat(obs.visibleText()).isNull();
        assertThat(obs.visibleTextTruncated()).isNotNull().isFalse();
        assertThat(obs.visibleTextLength()).isNotNull().isZero();
        assertThat(obs.observationId()).isEqualTo("obs-visible-1");
        server.verify();
    }

    // ------------------------------------------------------------------
    // 未知字段兼容
    // ------------------------------------------------------------------

    @Test
    void observeIgnoresUnknownFieldsWhileMappingVisibleText() throws Exception {
        Map<String, Object> payload = basePayload();
        payload.put("visibleText", "正文内容");
        payload.put("visibleTextTruncated", false);
        payload.put("visibleTextLength", 4);
        payload.put("unknownUpstreamField", "ignored");
        payload.put("anotherFutureField", linkedMap("nested", List.of(1, 2, 3)));
        stubObservation(mapper.writeValueAsString(payload));

        ObservationInfo obs = client.observe(SESSION, PROJECT, TOKEN);

        assertThat(obs.visibleText()).isEqualTo("正文内容");
        assertThat(obs.visibleTextTruncated()).isFalse();
        assertThat(obs.visibleTextLength()).isEqualTo(4);
        assertThat(obs.observationId()).isEqualTo("obs-visible-1");
        server.verify();
    }

    // ------------------------------------------------------------------
    // ObservationInfo 构造兼容
    // ------------------------------------------------------------------

    @Test
    void legacyTwelveArgumentConstructorStillWorksAndLeavesNewFieldsNull() {
        ObservationInfo legacy = new ObservationInfo(
                "obs-legacy",
                "HUMAN",
                2,
                "https://example.com/legacy",
                "Legacy Title",
                new ViewportInfo(1280, 720),
                null,
                List.of(),
                0,
                false,
                null,
                1800000002500L);

        assertThat(legacy.observationId()).isEqualTo("obs-legacy");
        assertThat(legacy.controlHolder()).isEqualTo("HUMAN");
        assertThat(legacy.controlVersion()).isEqualTo(2);
        assertThat(legacy.url()).isEqualTo("https://example.com/legacy");
        assertThat(legacy.title()).isEqualTo("Legacy Title");
        assertThat(legacy.viewport()).isEqualTo(new ViewportInfo(1280, 720));
        assertThat(legacy.screenshot()).isNull();
        assertThat(legacy.nodes()).isEmpty();
        assertThat(legacy.nodeTotal()).isZero();
        assertThat(legacy.truncated()).isFalse();
        assertThat(legacy.dialog()).isNull();
        assertThat(legacy.capturedAt()).isEqualTo(1800000002500L);
        assertThat(legacy.visibleText()).isNull();
        assertThat(legacy.visibleTextTruncated()).isNull();
        assertThat(legacy.visibleTextLength()).isNull();

        // 12 参构造应等价于 15 参构造且新三字段为 null
        ObservationInfo explicit = new ObservationInfo(
                "obs-legacy", "HUMAN", 2, "https://example.com/legacy", "Legacy Title",
                new ViewportInfo(1280, 720), null, List.of(), 0, false, null,
                1800000002500L, null, null, null);
        assertThat(legacy).isEqualTo(explicit);
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private void stubObservation(String responseBody) {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/observation"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Project-Id", PROJECT))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andRespond(withSuccess(responseBody, MediaType.APPLICATION_JSON));
    }

    /** 不含 visibleText 三字段的基础 observation 报文（其余字段与 M2 扁平化后的形状一致）。 */
    private static Map<String, Object> basePayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("observationId", "obs-visible-1");
        payload.put("sessionId", SESSION);
        payload.put("status", "RUNNING");
        payload.put("control", linkedMap("holder", "AGENT", "version", 3, "changedAt", 1800000000000L));
        payload.put("url", "https://example.com/article");
        payload.put("title", "Visible Text Article");
        payload.put("viewport", linkedMap("width", 1280, "height", 720));
        payload.put("nodes", List.of(linkedMap(
                "ref", 1,
                "role", "button",
                "name", "继续阅读",
                "htmlTag", "button",
                "bounds", linkedMap("x", 10, "y", 20, "width", 120, "height", 40),
                "enabled", true,
                "focused", false,
                "inViewport", true)));
        payload.put("nodeTotal", 1);
        payload.put("truncated", false);
        payload.put("capturedAt", 1800000002500L);
        return payload;
    }

    private static Map<String, Object> linkedMap(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }
}
