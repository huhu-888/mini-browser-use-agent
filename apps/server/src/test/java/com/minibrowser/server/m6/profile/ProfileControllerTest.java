package com.minibrowser.server.m6.profile;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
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

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ProfileControllerTest {

    private static final String PROJECT = "proj-test";
    private static final String PASSWORD = "Passw0rd!2026";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper om;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private JwtDecoder jwtDecoder;

    private String token;

    /**
     * 鉴权收紧后，这些请求必须带真实身份：注册 → 登录 → 落一行固定 id 的项目 + 成员关系。
     *
     * <p>项目 id 仍写死 {@code proj-test}（本类所有断言都按它来），所以不能走
     * {@code POST /projects}（那会生成 UUID）；直接落库拿固定 id。成员关系不能省——
     * 没有它，带了这个项目头的请求会被 ProjectMembershipFilter 判 403。
     */
    @BeforeEach
    void setUp() throws Exception {
        String email = "pc-" + UUID.randomUUID() + "@test.local";
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isCreated());
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        token = om.readTree(body).get("token").asText();

        long userId = Long.parseLong(jwtDecoder.decode(token).getSubject());
        jdbc.update("insert into projects (id, name) values (?, ?)", PROJECT, "test-project");
        jdbc.update("insert into project_members (user_id, project_id, role) values (?, ?, ?)",
                userId, PROJECT, "OWNER");
    }

    /** 统一带身份：这些用例关注业务行为，不该在每个请求里重复写 Authorization。 */
    private ResultActions perform(MockHttpServletRequestBuilder builder) throws Exception {
        return mvc.perform(builder.header("Authorization", "Bearer " + token));
    }

    @Test
    void createListGetDelete() throws Exception {
        String created = perform(post("/api/profiles")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"demo\",\"site\":\"https://example.com\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.profileId", startsWith("prof_")))
                .andExpect(jsonPath("$.profileRef", matchesPattern("^prf_prof_[a-f0-9]{32}@v1$")))
                .andExpect(jsonPath("$.status").value("UNVERIFIED"))
                .andReturn().getResponse().getContentAsString();

        String id = om.readTree(created).get("profileId").asText();

        perform(get("/api/profiles").header("X-Project-Id", PROJECT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].profileId").value(id));

        perform(get("/api/profiles/" + id).header("X-Project-Id", PROJECT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("demo"));

        perform(delete("/api/profiles/" + id).header("X-Project-Id", PROJECT))
                .andExpect(status().isNoContent());

        // DELETE 是幂等的：重复删除仍返回 204，不能把“已删”当异常
        perform(delete("/api/profiles/" + id).header("X-Project-Id", PROJECT))
                .andExpect(status().isNoContent());

        perform(get("/api/profiles/" + id).header("X-Project-Id", PROJECT))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("profile-deleted"));
    }

    @Test
    void duplicateNameIsRejected() throws Exception {
        create("dup");
        perform(post("/api/profiles")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"dup\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));
    }

    @Test
    void missingProjectHeaderIsForbidden() throws Exception {
        perform(post("/api/profiles")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"x\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
    }

    @Test
    void crossProjectIsForbidden() throws Exception {
        String id = create("private");
        perform(get("/api/profiles/" + id).header("X-Project-Id", "other-project"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
        perform(delete("/api/profiles/" + id).header("X-Project-Id", "other-project"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
    }

    private String create(String name) throws Exception {
        String body = perform(post("/api/profiles")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return om.readTree(body).get("profileId").asText();
    }
}
