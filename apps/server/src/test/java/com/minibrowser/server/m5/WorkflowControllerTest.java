package com.minibrowser.server.m5;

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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M5 工作流的接口级测试，覆盖一期的验收口径：建模板、换参数再运行、历史完整。
 *
 * <p>用 @SpringBootTest 而不是 Mock 掉 Service：渲染、落库、历史追加都是 M5 自己的
 * 逻辑，只有「调 M3」那一跳被 MockRunTaskGateway 替身，正好可以在不依赖 M3 的情况下
 * 把这些行为验穿。
 *
 * <p>鉴权已收紧：用户链要求真实 JWT，且 {@code X-Project-Id} 要过成员校验，
 * 所以每个用例先注册登录、造一个「本人是 OWNER」的项目。
 */
// 关掉示例模板种子：多个用例断言的是「列表为空 / total=0」，开着会被 3 条种子干扰
@SpringBootTest(properties = "app.m5.seed-starter=false")
@AutoConfigureMockMvc
class WorkflowControllerTest {

    private static final String UUID_RE =
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper om;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private JwtDecoder jwtDecoder;

    private String token;
    private long userId;

    @BeforeEach
    void setUp() throws Exception {
        String email = "m5-" + UUID.randomUUID() + "@test.local";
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
        userId = Long.parseLong(jwtDecoder.decode(token).getSubject());
    }

    /** 统一带身份：这些用例关注工作流逻辑，不该在每个请求里重复写 Authorization。 */
    private ResultActions perform(MockHttpServletRequestBuilder builder) throws Exception {
        return mvc.perform(builder.header("Authorization", "Bearer " + token));
    }

    /** 建 → 查 → 改：默认值补全、updatedAt 由服务端写入。 */
    @Test
    void createListGetUpdate() throws Exception {
        String project = uniqueProject();

        MvcResult created = perform(post("/api/workflows")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "name", "招聘站投递简历",
                                "description", "演示用模板",
                                "goalTemplate", "在 {site} 搜索 {keyword}，记录前 3 条结果",
                                "startUrlTemplate", "https://{site}/search?q={keyword}"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id", matchesPattern(UUID_RE)))
                .andExpect(jsonPath("$.name").value("招聘站投递简历"))
                // 默认上限：请求里没给，服务端补默认值
                .andExpect(jsonPath("$.maxSteps").value(30))
                .andExpect(jsonPath("$.deadlineSeconds").value(600))
                .andExpect(jsonPath("$.budgetTokens").value(200000))
                .andExpect(jsonPath("$.createdAt").isNumber())
                .andExpect(jsonPath("$.updatedAt").doesNotExist())
                // projectId 只走头，不允许出现在响应里
                .andExpect(jsonPath("$.projectId").doesNotExist())
                .andReturn();
        String id = om.readTree(created.getResponse().getContentAsString()).get("id").asText();

        perform(get("/api/workflows").header("X-Project-Id", project))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value(id))
                .andExpect(jsonPath("$.items[0].name").value("招聘站投递简历"));

        perform(get("/api/workflows/" + id).header("X-Project-Id", project))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.goalTemplate").value("在 {site} 搜索 {keyword}，记录前 3 条结果"));

        perform(put("/api/workflows/" + id)
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "name", "改名后的模板",
                                "goalTemplate", "在 {site} 搜索 {keyword}",
                                "startUrlTemplate", "https://{site}"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("改名后的模板"))
                .andExpect(jsonPath("$.updatedAt").isNumber());
    }

    /** 参数合法性：错误码必须是契约里的 invalid-argument / workflow-not-found / project-mismatch。 */
    @Test
    void validationAndIsolation() throws Exception {
        String project = uniqueProject();

        // 不带 JWT：用户链收紧后是 401，不是 403
        mvc.perform(get("/api/workflows").header("X-Project-Id", project))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));

        // 带 JWT 但缺 X-Project-Id：和 C1 一致返 403，不是 400
        mvc.perform(post("/api/workflows")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));

        // 带 JWT 但项目不是自己参与的：同样 403，不泄露项目是否存在
        perform(get("/api/workflows").header("X-Project-Id", "proj_not_mine_" + UUID.randomUUID()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));

        // 空体 / 缺必填
        perform(post("/api/workflows")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        perform(post("/api/workflows")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "name", "只给了 name",
                                "startUrlTemplate", "https://example.com"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        // 参数名重复
        perform(post("/api/workflows")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "name", "t",
                                "goalTemplate", "g",
                                "startUrlTemplate", "https://example.com",
                                "inputParams", List.of(
                                        Map.of("name", "site", "type", "string"),
                                        Map.of("name", "site", "type", "string"))))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        // type 只允许 string/number/boolean
        perform(post("/api/workflows")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "name", "t",
                                "goalTemplate", "g",
                                "startUrlTemplate", "https://example.com",
                                "inputParams", List.of(Map.of("name", "site", "type", "date"))))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        // maxSteps 越界
        perform(post("/api/workflows")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "name", "t",
                                "goalTemplate", "g",
                                "startUrlTemplate", "https://example.com",
                                "maxSteps", 999))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        // profileId 与 profileVersion 必须成对（M3 侧同样强校验，单给一个 run 一定 400）
        perform(post("/api/workflows")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "name", "t",
                                "goalTemplate", "g",
                                "startUrlTemplate", "https://example.com",
                                "profileId", "prof_abc"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        // profileId 必须形如 prof_xxx
        perform(post("/api/workflows")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "name", "t",
                                "goalTemplate", "g",
                                "startUrlTemplate", "https://example.com",
                                "profileId", "not-a-profile",
                                "profileVersion", 1))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        // 成对给出时接受并回显（M5 只存引用，不校验 Profile 是否存在——那是 C5 的事）
        perform(post("/api/workflows")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "name", "带 profile 的模板",
                                "goalTemplate", "g",
                                "startUrlTemplate", "https://example.com",
                                "profileId", "prof_abc",
                                "profileVersion", 3))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.profileId").value("prof_abc"))
                .andExpect(jsonPath("$.profileVersion").value(3));

        // 陌生 id：404 workflow-not-found，不是 400/500
        perform(get("/api/workflows/" + UUID.randomUUID()).header("X-Project-Id", project))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("workflow-not-found"));

        perform(put("/api/workflows/" + UUID.randomUUID())
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "name", "t", "goalTemplate", "g",
                                "startUrlTemplate", "https://example.com"))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("workflow-not-found"));

        perform(post("/api/workflows/" + UUID.randomUUID() + "/run")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("workflow-not-found"));
    }

    /** 跨项目不可见：A 项目建的模板，B 项目查不到（一律 404，不泄露存在性）。 */
    @Test
    void crossProjectIsInvisible() throws Exception {
        String projectA = uniqueProject();
        String projectB = uniqueProject();

        String id = om.readTree(perform(post("/api/workflows")
                        .header("X-Project-Id", projectA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "name", "A 的模板",
                                "goalTemplate", "g",
                                "startUrlTemplate", "https://example.com"))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).get("id").asText();

        perform(get("/api/workflows/" + id).header("X-Project-Id", projectB))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("workflow-not-found"));

        perform(get("/api/workflows").header("X-Project-Id", projectB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
    }

    /**
     * 一期的核心验收：跑一次 → 参数被渲染 → 留痕；换参数再跑 → 历史追加而不是覆盖。
     */
    @Test
    void runRendersParamsAndAppendsHistory() throws Exception {
        String project = uniqueProject();
        String id = om.readTree(perform(post("/api/workflows")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "name", "搜索模板",
                                "goalTemplate", "在 {site} 搜索 {keyword}，记录前 3 条结果",
                                "startUrlTemplate", "https://{site}/s?q={keyword}",
                                "inputParams", List.of(
                                        Map.of("name", "site", "type", "string", "required", true),
                                        Map.of("name", "keyword", "type", "string", "default", "java"))))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).get("id").asText();

        // 第一次：只给 site，keyword 走参数定义里的 default
        MvcResult first = perform(post("/api/workflows/" + id + "/run")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("params", Map.of("site", "example.com")))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.workflowRunId").isNumber())
                .andExpect(jsonPath("$.taskId", matchesPattern(UUID_RE)))
                .andExpect(jsonPath("$.runId", matchesPattern(UUID_RE)))
                .andReturn();
        long firstRunId = om.readTree(first.getResponse().getContentAsString())
                .get("workflowRunId").asLong();

        perform(get("/api/workflows/" + id + "/runs").header("X-Project-Id", project))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value(firstRunId))
                .andExpect(jsonPath("$.items[0].workflowId").value(id))
                // 渲染是服务端做的：留痕里必须是替换后的字面值，不是模板原文
                .andExpect(jsonPath("$.items[0].renderedGoal")
                        .value("在 example.com 搜索 java，记录前 3 条结果"))
                .andExpect(jsonPath("$.items[0].renderedStartUrl")
                        .value("https://example.com/s?q=java"))
                // 快照只记本次实际传来的参数
                .andExpect(jsonPath("$.items[0].paramsSnapshot.site").value("example.com"));

        // 保证两次 createdAt 可区分，避免同毫秒导致排序断言不稳
        Thread.sleep(5);

        // 第二次：换参数，应是新增一条而不是覆盖
        perform(post("/api/workflows/" + id + "/run")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("params", Map.of("site", "example.org", "keyword", "golang")))))
                .andExpect(status().isAccepted());

        perform(get("/api/workflows/" + id + "/runs").header("X-Project-Id", project))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].renderedGoal")
                        .value("在 example.org 搜索 golang，记录前 3 条结果"))
                .andExpect(jsonPath("$.items[1].renderedGoal")
                        .value("在 example.com 搜索 java，记录前 3 条结果"));
    }

    /** 运行前的校验：缺必填参数、渲染后 startUrl 不是 http(s)。 */
    @Test
    void runRejectsMissingParamAndNonHttpStartUrl() throws Exception {
        String project = uniqueProject();
        String id = om.readTree(perform(post("/api/workflows")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "name", "必填参数模板",
                                "goalTemplate", "在 {site} 搜索",
                                "startUrlTemplate", "https://{site}",
                                "inputParams", List.of(
                                        Map.of("name", "site", "type", "string", "required", true))))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).get("id").asText();

        // 缺必填且无默认值 → 400，不往下发任务
        perform(post("/api/workflows/" + id + "/run")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("params", Map.of("keyword", "java")))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        // 渲染后 startUrl 不是 http(s) → 400
        String badId = om.readTree(perform(post("/api/workflows")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "name", "坏 startUrl 模板",
                                "goalTemplate", "g",
                                "startUrlTemplate", "{site}",
                                "inputParams", List.of(
                                        Map.of("name", "site", "type", "string", "required", true))))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).get("id").asText();

        perform(post("/api/workflows/" + badId + "/run")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("params", Map.of("site", "example.com")))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        // 校验失败的两次都不该留下历史
        perform(get("/api/workflows/" + id + "/runs").header("X-Project-Id", project))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
        perform(get("/api/workflows/" + badId + "/runs").header("X-Project-Id", project))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
    }

    private String json(Object value) throws Exception {
        return om.writeValueAsString(value);
    }

    /**
     * 造一个只属于当前用户的项目。
     *
     * <p>不能只生成 id：{@code X-Project-Id} 现在要过成员校验，库里没有
     * {@code project_members} 这行的话，后面的请求全是 403。
     */
    private String uniqueProject() {
        String project = "proj_m5_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        jdbc.update("insert into projects (id, name) values (?, ?)", project, "test-" + project);
        jdbc.update("insert into project_members (user_id, project_id, role) values (?, ?, ?)",
                userId, project, "OWNER");
        return project;
    }
}
