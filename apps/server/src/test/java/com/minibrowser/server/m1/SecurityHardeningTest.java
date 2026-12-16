package com.minibrowser.server.m1;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m1.config.JwtConfig;
import com.minibrowser.server.m1.config.ProblemResponder;
import com.minibrowser.server.m1.security.ServiceTokenFilter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.SecretKey;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M1 鉴权闭环的行为测试：默认拒绝、白名单、JWT 密钥校验、项目成员校验、problem+json、服务链不被误伤。
 *
 * <p>不使用 spring-security-test（项目没有这个依赖）：注册/登录拿真实 JWT，或者直接调用
 * {@code JwtConfig} / {@code ServiceTokenFilter} 的纯单元测试。所有 HTTP 断言看的是真实过滤器链。
 *
 * <p>测试专用 {@code app.security.jwt-secret} 与 {@code SERVICE_TOKEN} 来自
 * {@code src/test/resources/application.properties}。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class SecurityHardeningTest {

    private static final String PASSWORD = "Passw0rd!123";
    private static final String TEST_SERVICE_TOKEN = "test-service-token";
    private static final String AUTH_HEADER = "Authorization";
    private static final String PROJECT_HEADER = "X-Project-Id";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper om;

    // ------------------------------------------------------------ 默认拒绝 + 401 problem+json

    @Test
    @DisplayName("未认证访问受保护的 /api/** 一律 401 problem+json（不再 anyRequest().permitAll）")
    void unauthenticatedRequestsGet401ProblemJson() throws Exception {
        String[] protectedGets = {
                "/api/auth/me", "/api/projects", "/api/profiles", "/api/sessions",
                "/api/sessions/ses-1", "/api/eval/runs", "/api/runs/run-1/replay"
        };
        for (String path : protectedGets) {
            mvc.perform(get(path))
                    .andExpect(status().isUnauthorized())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.status").value(401))
                    .andExpect(jsonPath("$.code").value("unauthenticated"))
                    .andExpect(jsonPath("$.instance").value(path));
        }

        // 写接口同样先认证：POST /api/sessions、POST /api/media/{key}/re-sign（只放行 GET media）
        mvc.perform(post("/api/sessions").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("unauthenticated"));
        mvc.perform(post("/api/media/obs-test.jpg/re-sign"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("unauthenticated"));
    }

    @Test
    @DisplayName("无效 Bearer 令牌返回 401 problem+json，而不是 resource server 默认的空体 401")
    void invalidBearerTokenGets401ProblemJson() throws Exception {
        String[] badTokens = {"not-a-jwt", "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.invalid-signature"};
        for (String bad : badTokens) {
            mvc.perform(get("/api/sessions").header(AUTH_HEADER, "Bearer " + bad))
                    .andExpect(status().isUnauthorized())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.status").value(401))
                    .andExpect(jsonPath("$.code").value("unauthenticated"))
                    .andExpect(jsonPath("$.type").value("urn:minibrowser:error:unauthenticated"))
                    .andExpect(jsonPath("$.title").value("unauthenticated"));
        }
    }

    // ------------------------------------------------------------ 匿名白名单

    @Test
    @DisplayName("匿名白名单保持开放：health、login、GET media；登录业务 401 仍由业务异常出口给出")
    void anonymousWhitelistRemainsOpen() throws Exception {
        mvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        // 登录是 permitAll：错误凭证走到 AuthService，返回业务码 auth-invalid-credentials，
        // 而不是安全链的 unauthenticated。这证明请求没有被安全层提前拦截。
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"nobody-" + UUID.randomUUID() + "@example.test\",\"password\":\"wrong-pass\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("auth-invalid-credentials"));

        // GET /api/media/** 匿名可读：不带 exp/sig 时由 MediaController 给出业务 403 media-url-invalid，
        // 不是安全层的 401/unauthenticated，也不是项目成员过滤器的 project-mismatch。
        mvc.perform(get("/api/media/obs-test.jpg"))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("media-url-invalid"));
    }

    // ------------------------------------------------------------ 成员放行 + 不需要项目头的接口

    @Test
    @DisplayName("项目成员：/api/auth/me、/api/projects 无需项目头；带自己项目头可访问项目作用域接口")
    void memberCanAccessOwnProjectAndHeaderlessApis() throws Exception {
        String email = uniqueEmail();
        String token = registerAndLogin(email);
        String projectId = createProject(token, "sec-owned-project");
        assertThat(projectId).isNotBlank();

        mvc.perform(get("/api/auth/me").header(AUTH_HEADER, bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email));

        mvc.perform(get("/api/projects").header(AUTH_HEADER, bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(projectId));

        // 项目作用域接口 + 自己的项目头 → 成员校验通过，进入 Controller 正常返回
        mvc.perform(get("/api/sessions").header(AUTH_HEADER, bearer(token)).header(PROJECT_HEADER, projectId))
                .andExpect(status().isOk());
        mvc.perform(get("/api/profiles").header(AUTH_HEADER, bearer(token)).header(PROJECT_HEADER, projectId))
                .andExpect(status().isOk());

        // 不要求项目头的接口带了"自己是成员"的项目头也不应被误杀
        mvc.perform(post("/api/projects").header(AUTH_HEADER, bearer(token)).header(PROJECT_HEADER, projectId)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"second-project\"}"))
                .andExpect(status().isCreated());
    }

    // ------------------------------------------------------------ 非成员 → 403

    @Test
    @DisplayName("非成员：带别人的 X-Project-Id 访问任何 /api/** 都 403 project-mismatch problem+json")
    void nonMemberIsForbiddenWithProjectMismatch() throws Exception {
        String tokenA = registerAndLogin(uniqueEmail());
        String projectA = createProject(tokenA, "owned-by-a");
        String tokenB = registerAndLogin(uniqueEmail());

        String[] getPaths = {"/api/sessions", "/api/sessions/ses-1", "/api/eval/runs",
                "/api/runs/run-1/replay", "/api/profiles", "/api/profiles/prof_1"};
        for (String path : getPaths) {
            expectForbidden(get(path).header(AUTH_HEADER, bearer(tokenB)).header(PROJECT_HEADER, projectA), path);
        }

        // media re-sign 需要项目头，也在成员校验范围内
        expectForbidden(post("/api/media/obs-test.jpg/re-sign")
                .header(AUTH_HEADER, bearer(tokenB)).header(PROJECT_HEADER, projectA), "/api/media/obs-test.jpg/re-sign");

        // 不存在的项目 UUID 同样是 403（不泄露项目是否存在）
        expectForbidden(get("/api/sessions").header(AUTH_HEADER, bearer(tokenB))
                .header(PROJECT_HEADER, UUID.randomUUID().toString()), "/api/sessions");

        // 对照：项目 A 的真实成员仍可访问
        mvc.perform(get("/api/sessions").header(AUTH_HEADER, bearer(tokenA)).header(PROJECT_HEADER, projectA))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("即使是不要求项目头的接口，只要带了不属于自己的 X-Project-Id 也 403；空白头按未携带处理")
    void foreignProjectHeaderIsRejectedOnProjectOptionalApis() throws Exception {
        String tokenA = registerAndLogin(uniqueEmail());
        String projectA = createProject(tokenA, "optional-owned-by-a");
        String tokenB = registerAndLogin(uniqueEmail());

        expectForbidden(get("/api/projects").header(AUTH_HEADER, bearer(tokenB)).header(PROJECT_HEADER, projectA),
                "/api/projects");
        expectForbidden(get("/api/auth/me").header(AUTH_HEADER, bearer(tokenB)).header(PROJECT_HEADER, projectA),
                "/api/auth/me");

        // 成员带自己的项目头调用 /api/projects → 放行
        mvc.perform(get("/api/projects").header(AUTH_HEADER, bearer(tokenA)).header(PROJECT_HEADER, projectA))
                .andExpect(status().isOk());
        // 空白头在"不要求项目头"的接口上按未携带处理 → 放行
        mvc.perform(get("/api/projects").header(AUTH_HEADER, bearer(tokenB)).header(PROJECT_HEADER, "   "))
                .andExpect(status().isOk());
    }

    // ------------------------------------------------------------ 项目作用域接口缺头/空白头 → 403

    @Test
    @DisplayName("项目作用域 /api/** 缺少或空白 X-Project-Id：已认证用户也 403 project-mismatch problem+json")
    void missingOrBlankProjectHeaderIsForbiddenForProjectScopedApis() throws Exception {
        String token = registerAndLogin(uniqueEmail());
        String projectId = createProject(token, "missing-header-project");

        // 对照：带上自己的项目头是 200，证明下面的 403 只因为缺头/空白头
        mvc.perform(get("/api/sessions").header(AUTH_HEADER, bearer(token)).header(PROJECT_HEADER, projectId))
                .andExpect(status().isOk());

        String[] getPaths = {"/api/sessions", "/api/sessions/ses-1", "/api/eval/runs",
                "/api/eval/runs/run-1/report", "/api/runs/run-1/replay", "/api/profiles", "/api/profiles/prof_1"};
        for (String path : getPaths) {
            // 缺头
            expectForbidden(get(path).header(AUTH_HEADER, bearer(token)), path);
            // 空白头
            expectForbidden(get(path).header(AUTH_HEADER, bearer(token)).header(PROJECT_HEADER, "   "), path);
        }

        // 写接口同样缺头即 403
        expectForbidden(post("/api/sessions").header(AUTH_HEADER, bearer(token))
                .contentType(MediaType.APPLICATION_JSON).content("{}"), "/api/sessions");
        expectForbidden(post("/api/sessions").header(AUTH_HEADER, bearer(token)).header(PROJECT_HEADER, "")
                .contentType(MediaType.APPLICATION_JSON).content("{}"), "/api/sessions");
        expectForbidden(post("/api/media/obs-test.jpg/re-sign").header(AUTH_HEADER, bearer(token)),
                "/api/media/obs-test.jpg/re-sign");
        expectForbidden(post("/api/media/obs-test.jpg/re-sign").header(AUTH_HEADER, bearer(token))
                .header(PROJECT_HEADER, "  \t "), "/api/media/obs-test.jpg/re-sign");
        expectForbidden(delete("/api/profiles/prof_1").header(AUTH_HEADER, bearer(token)), "/api/profiles/prof_1");
        expectForbidden(delete("/api/profiles/prof_1").header(AUTH_HEADER, bearer(token)).header(PROJECT_HEADER, " "),
                "/api/profiles/prof_1");
    }

    // ------------------------------------------------------------ 服务链不被误伤 + token trim 统一

    @Test
    @DisplayName("服务链仍只认 X-Service-Token：缺令牌 401、带首尾空白的正确令牌可到达业务层、用户 JWT 无效")
    void serviceChainRemainsOnServiceTokenOnlyAndAcceptsTrimmedToken() throws Exception {
        // 缺服务令牌：由 ServiceTokenFilter 返回 401 problem+json
        mvc.perform(post("/api/storage-refs/redeem")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"storageRef\":\"bad\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("unauthenticated"));

        // 带首尾空白的正确令牌：ServiceTokenFilter 与 ServiceTokenVerifier 都 trim → 到达 StorageRefService，
        // 非法 ref 由业务层返回 400 storage-ref-invalid（如果任何一侧不 trim，这里会是 401 或 500）。
        mvc.perform(post("/api/storage-refs/redeem")
                        .header("X-Service-Token", "  " + TEST_SERVICE_TOKEN + "  ")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"storageRef\":\"bad\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("storage-ref-invalid"));

        // 服务链接口不接受用户 JWT：只带 Bearer + X-Project-Id 仍是 401，且不会被成员过滤器改写为 403
        String token = registerAndLogin(uniqueEmail());
        mvc.perform(post("/api/profiles/prof_x/observations")
                        .header(AUTH_HEADER, bearer(token))
                        .header(PROJECT_HEADER, "any-project")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("unauthenticated"));
    }

    // ------------------------------------------------------------ JWT 密钥启动期校验（纯单元）

    @Test
    @DisplayName("JwtConfig：未配置/空白/不足 32 字节/旧公开占位密钥都抛 IllegalStateException 并提示 JWT_SECRET")
    void jwtSecretValidationRejectsMissingWeakAndLegacySecrets() {
        JwtConfig config = new JwtConfig();
        String[] badSecrets = {
                null,
                "",
                "   ",
                " ".repeat(40),
                "short-secret",
                "a".repeat(31),
                // application.yml 里曾经公开过的占位值
                "dev-only-placeholder-at-least-32-bytes",
                // 首尾空白不能绕过占位密钥拦截
                "  dev-only-placeholder-should-still-be-rejected-1234567890"
        };
        for (String bad : badSecrets) {
            assertThatThrownBy(() -> config.jwtSecretKey(bad))
                    .as("密钥 [%s]", bad)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("JWT_SECRET");
        }

        // 合法：恰好 32 字节即可
        String valid = "k".repeat(32);
        SecretKey key = config.jwtSecretKey(valid);
        assertThat(key.getAlgorithm()).isEqualTo("HmacSHA256");
        assertThat(key.getEncoded()).hasSize(32);
    }

    // ------------------------------------------------------------ ServiceTokenFilter trim 语义（纯单元）

    @Test
    @DisplayName("ServiceTokenFilter 与 Verifier 同一 trim 语义：两侧空白不敏感，未配置/错误/空白一律 401 problem+json")
    void serviceTokenFilterTrimsBothSidesAndReturns401ProblemJson() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ProblemResponder responder = new ProblemResponder(mapper);
        ServiceTokenFilter filter = new ServiceTokenFilter("  " + TEST_SERVICE_TOKEN + "  ", responder);

        // 配置值与请求头都带空白 → trim 后字节相等 → 放行到下游
        MockHttpServletRequest okRequest = new MockHttpServletRequest("POST", "/api/storage-refs/redeem");
        okRequest.addHeader(ServiceTokenFilter.HEADER, "  " + TEST_SERVICE_TOKEN + "\n");
        MockHttpServletResponse okResponse = new MockHttpServletResponse();
        MockFilterChain okChain = new MockFilterChain();
        filter.doFilter(okRequest, okResponse, okChain);
        assertThat(okChain.getRequest()).as("trim 后匹配应放行").isNotNull();
        assertThat(okResponse.getStatus()).isEqualTo(200);

        String[] badHeaders = {null, "", "   ", "wrong-token", TEST_SERVICE_TOKEN + "x"};
        for (String bad : badHeaders) {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/storage-refs/redeem");
            if (bad != null) {
                request.addHeader(ServiceTokenFilter.HEADER, bad);
            }
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(request, response, chain);

            assertThat(chain.getRequest()).as("令牌 [%s] 不得放行", bad).isNull();
            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(MediaType.parseMediaType(response.getContentType())
                    .isCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)).isTrue();
            JsonNode body = mapper.readTree(response.getContentAsString());
            assertThat(body.get("code").asText()).isEqualTo("unauthenticated");
            assertThat(body.get("status").asInt()).isEqualTo(401);
            assertThat(body.get("instance").asText()).isEqualTo("/api/storage-refs/redeem");
        }

        // 未配置令牌（空白）时拒绝一切，保持过滤器原有行为
        ServiceTokenFilter unconfigured = new ServiceTokenFilter("   ", responder);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/storage-refs/redeem");
        request.addHeader(ServiceTokenFilter.HEADER, TEST_SERVICE_TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        unconfigured.doFilter(request, response, chain);
        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(401);
    }

    // ------------------------------------------------------------ helpers

    private void expectForbidden(MockHttpServletRequestBuilder request, String path) throws Exception {
        mvc.perform(request)
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.code").value("project-mismatch"))
                .andExpect(jsonPath("$.title").value("project-mismatch"))
                .andExpect(jsonPath("$.type").value("urn:minibrowser:error:project-mismatch"))
                .andExpect(jsonPath("$.instance").value(path));
    }

    private String registerAndLogin(String email) throws Exception {
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD
                                + "\",\"displayName\":\"sec-tester\"}"))
                .andExpect(status().isCreated());
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String token = om.readTree(body).get("token").asText();
        assertThat(token).isNotBlank();
        return token;
    }

    private String createProject(String token, String name) throws Exception {
        String body = mvc.perform(post("/api/projects")
                        .header(AUTH_HEADER, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String id = om.readTree(body).get("id").asText();
        assertThat(id).isNotBlank();
        return id;
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    private static String uniqueEmail() {
        return "sec-" + UUID.randomUUID().toString().replace("-", "") + "@example.test";
    }
}
