package com.minibrowser.server.m1;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m1.config.JwtConfig;
import com.minibrowser.server.m1.config.ProblemResponder;
import com.minibrowser.server.m1.security.ServiceTokenFilter;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 鉴权边界的回归测试集：401 / 403 / 白名单 / 成员校验 / 密钥。
 *
 * <p>为什么这些用例要放在一起：它们守的是同一个边界——"谁能进来、进来能看哪个项目"。
 * 分开写容易出现"改了过滤器、只跑了过滤器测试，结果漏掉白名单被收紧"的情况。
 *
 * <p>为什么用真实注册登录而不是 mock 一个 JWT：这里要验证的是整条链
 * （BearerTokenAuthenticationFilter 验签 → ProjectMembershipFilter 查表 → 授权），
 * mock 掉任何一环，测的就只是剩下那一环。代价是每个用例多两次请求，可以接受。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class SecurityHardeningTest {

    private static final String PASSWORD = "Passw0rd!2026";
    private static final MediaType PROBLEM_JSON = MediaType.valueOf("application/problem+json");

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper om;

    // ---------------------------------------------------------------- 场景 1

    @Test
    @DisplayName("未认证访问受保护接口 -> 401 problem+json，而不是 403 或空体")
    void unauthenticatedIsRejectedWithProblemJson() throws Exception {
        mvc.perform(get("/api/profiles"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("unauthenticated"));
    }

    // ---------------------------------------------------------------- 场景 2

    @Test
    @DisplayName("无效 Bearer 令牌 -> 401 problem+json（不是 resource server 默认空体）")
    void invalidBearerTokenStillGetsProblemJson() throws Exception {
        String body = mvc.perform(get("/api/profiles").header("Authorization", "Bearer not-a-real-token"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(PROBLEM_JSON))
                .andReturn().getResponse().getContentAsString();
        // 默认的 BearerTokenAuthenticationEntryPoint 返回空体 + WWW-Authenticate，没有 code 字段
        assertTrue(body.contains("\"code\""), "401 必须带契约的 code 字段，实际 body=" + body);
    }

    // ---------------------------------------------------------------- 场景 3

    @Test
    @DisplayName("匿名白名单仍开放：health、login、GET media")
    void anonymousWhitelistStaysOpen() throws Exception {
        mvc.perform(get("/api/health")).andExpect(status().isOk());

        // login 用不存在的账号：能走到业务层说明没被安全层拦成 401，返回 401 也必须是
        // 业务语义的 auth-invalid-credentials，而不是"未认证"
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"nobody-" + UUID.randomUUID() + "@test.local\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("auth-invalid-credentials"));

        // GET media 匿名：签名无效时是业务 403，绝不能是 project-mismatch
        mvc.perform(get("/api/media/k1?exp=1&sig=x"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("media-url-invalid"));
    }

    // ---------------------------------------------------------------- 场景 4

    @Test
    @DisplayName("成员带自己的 projectId -> 200；/auth/me 与 /projects 不需要项目头")
    void memberWithOwnProjectPasses() throws Exception {
        String token = registerAndLogin();
        String projectId = createProject(token, "own");

        mvc.perform(get("/api/profiles").header("Authorization", bearer(token)).header("X-Project-Id", projectId))
                .andExpect(status().isOk());

        mvc.perform(get("/api/auth/me").header("Authorization", bearer(token)))
                .andExpect(status().isOk());

        mvc.perform(get("/api/projects").header("Authorization", bearer(token)))
                .andExpect(status().isOk());
    }

    // ---------------------------------------------------------------- 场景 5

    @Test
    @DisplayName("非成员带别人的 projectId -> 403 project-mismatch（这一条才是真隔离）")
    void nonMemberWithForeignProjectIsForbidden() throws Exception {
        String tokenA = registerAndLogin();
        String tokenB = registerAndLogin();
        String projectOfB = createProject(tokenB, "of-b");

        mvc.perform(get("/api/profiles").header("Authorization", bearer(tokenA)).header("X-Project-Id", projectOfB))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
    }

    // ---------------------------------------------------------------- 场景 6

    @Test
    @DisplayName("不要求项目头的接口，带了别人的项目头 -> 也 403（最容易漏）")
    void optionalHeaderStillCheckedWhenPresent() throws Exception {
        String tokenA = registerAndLogin();
        String tokenB = registerAndLogin();
        String projectOfB = createProject(tokenB, "of-b2");

        // 正常调用不带这个头；带了别人的就是越权试探，不能因为"本接口不需要头"整条跳过
        mvc.perform(get("/api/projects").header("Authorization", bearer(tokenA)).header("X-Project-Id", projectOfB))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));

        mvc.perform(get("/api/auth/me").header("Authorization", bearer(tokenA)).header("X-Project-Id", projectOfB))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
    }

    // ---------------------------------------------------------------- 场景 7

    @Test
    @DisplayName("项目作用域缺头/空白头 -> 已认证用户也 403")
    void missingOrBlankProjectHeaderIsForbidden() throws Exception {
        String token = registerAndLogin();

        mvc.perform(get("/api/profiles").header("Authorization", bearer(token)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));

        mvc.perform(get("/api/profiles").header("Authorization", bearer(token)).header("X-Project-Id", "   "))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
    }

    // ---------------------------------------------------------------- 场景 8

    @Test
    @DisplayName("服务链只认 X-Service-Token：用户 JWT 打不进去")
    void userJwtCannotEnterServiceChain() throws Exception {
        String token = registerAndLogin();

        mvc.perform(post("/api/storage-refs/redeem")
                        .header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"storageRef\":\"sref_x\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));

        mvc.perform(post("/api/profiles/any/observations")
                        .header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));
    }

    // ---------------------------------------------------------------- 场景 9

    @Test
    @DisplayName("JWT 密钥缺失/过短/旧占位串 -> 启动即拒")
    void jwtSecretMustBeConfiguredAndFresh() {
        JwtConfig config = new JwtConfig();

        assertThrows(IllegalStateException.class, () -> config.jwtSecretKey(null));
        assertThrows(IllegalStateException.class, () -> config.jwtSecretKey(""));
        assertThrows(IllegalStateException.class, () -> config.jwtSecretKey("   "));
        assertThrows(IllegalStateException.class, () -> config.jwtSecretKey("too-short"));
        // 仓库里公开过的占位串：长度够但必须拒绝
        assertThrows(IllegalStateException.class,
                () -> config.jwtSecretKey("dev-only-placeholder-at-least-32-bytes"));

        // 合法值仍要通过，否则上面的拒绝可能来自"所有输入都抛"
        assertTrue(config.jwtSecretKey("a-fresh-secret-with-at-least-32-bytes!!").getAlgorithm() != null);
    }

    // ---------------------------------------------------------------- 场景 10

    @Test
    @DisplayName("ServiceTokenFilter 与 M2 Verifier 同一套 trim 语义")
    void serviceTokenTrimSemanticsMatchVerifier() throws Exception {
        ProblemResponder responder = new ProblemResponder(om);
        ServiceTokenFilter filter = new ServiceTokenFilter("  mbs_secret  ", responder);

        assertPassed(filter, "mbs_secret", true, "请求头无空白");
        assertPassed(filter, "  mbs_secret  ", true, "请求头带首尾空白");
        assertPassed(filter, "mbs_wrong", false, "值不匹配");
        assertPassed(filter, "   ", false, "纯空白");
        assertPassed(filter, null, false, "缺失");
    }

    // ---------------------------------------------------------------- 辅助

    private void assertPassed(ServiceTokenFilter filter, String headerValue,
                              boolean expectPass, String label) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/svc");
        if (headerValue != null) {
            request.addHeader(ServiceTokenFilter.HEADER, headerValue);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        FilterChain chain = (req, res) -> passed.set(true);

        filter.doFilter(request, response, chain);

        if (expectPass) {
            assertTrue(passed.get(), label + "：应放行，实际被拒 " + response.getStatus());
        } else {
            assertFalse(passed.get(), label + "：应拒绝，实际放行");
            assertTrue(response.getStatus() == 401, label + "：应 401，实际 " + response.getStatus());
        }
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    private String registerAndLogin() throws Exception {
        String email = "sec-" + UUID.randomUUID() + "@test.local";
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\",\"displayName\":\"sec\"}"))
                .andExpect(status().isCreated());

        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return om.readTree(body).get("token").asText();
    }

    private String createProject(String token, String nameHint) throws Exception {
        String body = mvc.perform(post("/api/projects")
                        .header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + nameHint + "-" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return om.readTree(body).get("id").asText();
    }
}
