package com.minibrowser.server.m6.profile;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Profile 用户侧 HTTP 行为测试。
 *
 * <p>SecurityConfig 默认要求真实 JWT + 项目成员校验，所以每个测试先在 {@link #setUp()} 里通过真实
 * 注册/登录接口拿 JWT，再用该 JWT 调 {@code POST /api/projects} 建项目（创建者自动成为 OWNER），
 * 之后所有用户侧请求都带 {@code Authorization: Bearer ...} 与 {@code X-Project-Id}。
 * {@code @Transactional} 让注册/建项目/Profile 写入都在同一测试事务里回滚。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ProfileControllerTest {

    private static final String AUTH_HEADER = "Authorization";
    private static final String PROJECT_HEADER = "X-Project-Id";
    private static final String PASSWORD = "Passw0rd!123";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper om;

    private String token;
    private String project;
    private String otherProject;

    @BeforeEach
    void setUp() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        token = registerAndLogin("prof-" + suffix + "@example.test");
        project = createProject(token, "prof-project-" + suffix);
        otherProject = createProject(token, "prof-other-" + suffix);
    }

    @Test
    void createListGetDelete() throws Exception {
        String created = mvc.perform(user(post("/api/profiles"), project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"demo\",\"site\":\"https://example.com\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.profileId", startsWith("prof_")))
                .andExpect(jsonPath("$.profileRef", matchesPattern("^prf_prof_[a-f0-9]{32}@v1$")))
                .andExpect(jsonPath("$.status").value("UNVERIFIED"))
                .andReturn().getResponse().getContentAsString();

        String id = om.readTree(created).get("profileId").asText();

        mvc.perform(user(get("/api/profiles"), project))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].profileId").value(id));

        mvc.perform(user(get("/api/profiles/" + id), project))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("demo"));

        mvc.perform(user(delete("/api/profiles/" + id), project))
                .andExpect(status().isNoContent());

        // DELETE 是幂等的：重复删除仍返回 204，不能把“已删”当异常
        mvc.perform(user(delete("/api/profiles/" + id), project))
                .andExpect(status().isNoContent());

        mvc.perform(user(get("/api/profiles/" + id), project))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("profile-deleted"));
    }

    @Test
    void duplicateNameIsRejected() throws Exception {
        create("dup");
        mvc.perform(user(post("/api/profiles"), project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"dup\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));
    }

    @Test
    void unauthenticatedRequestIsRejectedWith401() throws Exception {
        // 缺 JWT：无论带不带项目头都先 401，不会触达业务层。
        mvc.perform(post("/api/profiles")
                        .header(PROJECT_HEADER, project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"x\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));
        mvc.perform(post("/api/profiles")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"x\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));
        mvc.perform(get("/api/profiles").header(AUTH_HEADER, "Bearer not-a-jwt"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));
    }

    @Test
    void missingProjectHeaderIsForbiddenForAuthenticatedUser() throws Exception {
        mvc.perform(post("/api/profiles")
                        .header(AUTH_HEADER, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"x\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
        mvc.perform(get("/api/profiles").header(AUTH_HEADER, "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
        mvc.perform(delete("/api/profiles/prof_missing").header(AUTH_HEADER, "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
        // 空白头按未携带处理。
        mvc.perform(get("/api/profiles")
                        .header(AUTH_HEADER, "Bearer " + token)
                        .header(PROJECT_HEADER, "   "))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
    }

    @Test
    void nonMemberIsForbiddenOnEveryProfileEndpoint() throws Exception {
        String id = create("private");
        String otherUser = registerAndLogin("prof-outsider-" + UUID.randomUUID().toString().replace("-", "") + "@example.test");

        mvc.perform(get("/api/profiles")
                        .header(AUTH_HEADER, "Bearer " + otherUser)
                        .header(PROJECT_HEADER, project))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
        mvc.perform(get("/api/profiles/" + id)
                        .header(AUTH_HEADER, "Bearer " + otherUser)
                        .header(PROJECT_HEADER, project))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
        mvc.perform(delete("/api/profiles/" + id)
                        .header(AUTH_HEADER, "Bearer " + otherUser)
                        .header(PROJECT_HEADER, project))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
        mvc.perform(post("/api/profiles")
                        .header(AUTH_HEADER, "Bearer " + otherUser)
                        .header(PROJECT_HEADER, project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"intrude\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
        // 不存在的项目 ID 同样 403（不向非成员泄露项目是否存在）。
        mvc.perform(get("/api/profiles")
                        .header(AUTH_HEADER, "Bearer " + otherUser)
                        .header(PROJECT_HEADER, UUID.randomUUID().toString()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));

        // 对照：档案仍然存在，没有因越权请求被改动。
        mvc.perform(user(get("/api/profiles/" + id), project))
                .andExpect(status().isOk());
    }

    @Test
    void profileFromAnotherOwnedProjectIsNotVisibleOrDeletable() throws Exception {
        String id = create("owned-in-first-project");
        // 同一用户是自己另一个项目（otherProject）的成员，安全层放行，但 Profile 层仍按 X-Project-Id 隔离。
        mvc.perform(user(get("/api/profiles/" + id), otherProject))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
        mvc.perform(user(delete("/api/profiles/" + id), otherProject))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
        mvc.perform(user(get("/api/profiles/" + id), project))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UNVERIFIED"));
    }

    private MockHttpServletRequestBuilder user(MockHttpServletRequestBuilder builder, String projectId) {
        return builder.header(AUTH_HEADER, "Bearer " + token).header(PROJECT_HEADER, projectId);
    }

    private String create(String name) throws Exception {
        String body = mvc.perform(user(post("/api/profiles"), project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return om.readTree(body).get("profileId").asText();
    }

    private String registerAndLogin(String email) throws Exception {
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD
                                + "\",\"displayName\":\"prof-tester\"}"))
                .andExpect(status().isCreated());
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String jwt = om.readTree(body).get("token").asText();
        if (jwt == null || jwt.isBlank()) {
            throw new IllegalStateException("登录响应缺少 token: " + body);
        }
        return jwt;
    }

    private String createProject(String jwt, String name) throws Exception {
        String body = mvc.perform(post("/api/projects")
                        .header(AUTH_HEADER, "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String id = om.readTree(body).get("id").asText();
        if (id == null || id.isBlank()) {
            throw new IllegalStateException("建项目响应缺少 id: " + body);
        }
        return id;
    }
}
