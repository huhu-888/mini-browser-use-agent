package com.minibrowser.server.m5;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 示例模板种子（app.m5.seed-starter）的行为约束。
 *
 * <p>为什么单独一个测试类：种子是开着的，而 {@code WorkflowControllerTest} 里多个用例
 * 断言「列表为空 / total=0」，所以那边把开关关了。同一个开关值才能共用 Spring 上下文，
 * 两类断言必须拆成两个上下文。
 */
@SpringBootTest(properties = "app.m5.seed-starter=true")
@AutoConfigureMockMvc
class WorkflowStarterSeedTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper om;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    private String token;

    @BeforeEach
    void setUp() throws Exception {
        String email = "m5-seed-" + UUID.randomUUID() + "@test.local";
        String password = "Passw0rd!2026";
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isCreated());
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        token = om.readTree(body).get("token").asText();
    }

    /** 每个用户在自己项目下第一次打开列表，就该看到 3 个示例；再刷一次不能变成 6 个。 */
    @Test
    void seedsThreeTemplatesOncePerProject() throws Exception {
        String projectId = createProject();

        mvc.perform(get("/api/workflows")
                        .header("Authorization", "Bearer " + token)
                        .header("X-Project-Id", projectId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items[0].name").value(org.hamcrest.Matchers.startsWith("示例：")));

        // 幂等：第二次读列表不再补种
        mvc.perform(get("/api/workflows")
                        .header("Authorization", "Bearer " + token)
                        .header("X-Project-Id", projectId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3));
    }

    /**
     * 项目里已有自己的模板时，仍然要能看到这 3 个示例——这是「不管有没有模板都能用」的口径。
     * 但不能覆盖、也不能重复：结果是 1 条自己的 + 3 条示例 = 4 条。
     */
    @Test
    void keepsStartersVisibleEvenWhenProjectHasOwnTemplates() throws Exception {
        String projectId = createProject();

        mvc.perform(post("/api/workflows")
                        .header("Authorization", "Bearer " + token)
                        .header("X-Project-Id", projectId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"我自己的模板\",\"goalTemplate\":\"打开 example.com\","
                                + "\"startUrlTemplate\":\"https://example.com\"}"))
                .andExpect(status().isCreated());

        mvc.perform(get("/api/workflows?size=50")
                        .header("Authorization", "Bearer " + token)
                        .header("X-Project-Id", projectId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(4))
                // 自己的模板与 3 个示例共存（列表按创建时间倒序，示例是后补的，会排在前面）
                .andExpect(jsonPath("$.items[*].name",
                        org.hamcrest.Matchers.hasItem("我自己的模板")));

        // 再读一次还是 4，不会把自己的模板也当成「缺的一条」重复补
        mvc.perform(get("/api/workflows?size=50")
                        .header("Authorization", "Bearer " + token)
                        .header("X-Project-Id", projectId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(4));
    }

    /** 示例被删掉后，下次读列表会补回来——这是「人人都有」的代价，用开关可关。 */
    @Test
    void restoresDeletedStarter() throws Exception {
        String projectId = createProject();

        String listBody = mvc.perform(get("/api/workflows?size=50")
                        .header("Authorization", "Bearer " + token)
                        .header("X-Project-Id", projectId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3))
                .andReturn().getResponse().getContentAsString();
        String victimId = om.readTree(listBody).get("items").get(0).get("id").asText();

        // M5 一期没有删除接口（契约 6 个操作里没有 DELETE），直接删库模拟「用户把示例清掉」
        jdbc.update("delete from workflow where id = ?", victimId);

        mvc.perform(get("/api/workflows?size=50")
                        .header("Authorization", "Bearer " + token)
                        .header("X-Project-Id", projectId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3));
    }

    private String createProject() throws Exception {
        String body = mvc.perform(post("/api/projects")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"种子项目 " + UUID.randomUUID() + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return om.readTree(body).get("id").asText();
    }
}
