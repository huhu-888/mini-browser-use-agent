package com.minibrowser.server.m6.eval;

import com.fasterxml.jackson.databind.JsonNode;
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

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class EvalControllerTest {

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

    /**
     * 鉴权收紧后，用户链上的请求必须带真实身份：注册 → 登录 → 记下 userId，
     * 之后 {@link #uniqueProject()} 每造一个项目就把这个用户加成 OWNER。
     */
    @BeforeEach
    void setUp() throws Exception {
        String email = "eval-" + UUID.randomUUID() + "@test.local";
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

    /** 统一带身份：这些用例关注评测逻辑，不该在每个请求里重复写 Authorization。 */
    private ResultActions perform(MockHttpServletRequestBuilder builder) throws Exception {
        return mvc.perform(builder.header("Authorization", "Bearer " + token));
    }

    @Test
    void createRunCompletesAndReportAggregates() throws Exception {
        String project = uniqueProject();
        String body = baseRequest(project)
                + ",\"maxSteps\":5,\"maxBudget\":12.5,"
                + "\"taskIds\":[\"miniwob.alpha\",\"miniwob.beta\",\"miniwob.gamma\"]}";

        MvcResult created = perform(post("/api/eval/runs")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.runId", startsWith("run_")))
                .andExpect(jsonPath("$.source").value("EVAL"))
                .andExpect(jsonPath("$.mode").value("dev"))
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.totalTasks").value(3))
                .andExpect(jsonPath("$.finishedTasks").value(0))
                .andExpect(jsonPath("$.maxSteps").value(5))
                .andExpect(jsonPath("$.maxBudget").value(12.5))
                .andExpect(jsonPath("$.taskIds[0]").value("miniwob.alpha"))
                .andExpect(jsonPath("$.profileId").doesNotExist())
                .andExpect(jsonPath("$.startedAt").doesNotExist())
                .andReturn();
        String runId = om.readTree(created.getResponse().getContentAsString())
                .get("runId").asText();

        JsonNode run = awaitTerminal(project, runId);
        assertThat(run.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(run.get("finishedTasks").asInt()).isEqualTo(3);
        assertThat(run.has("startedAt")).isTrue();
        assertThat(run.has("finishedAt")).isTrue();

        MvcResult tasksResult = perform(get("/api/eval/runs/" + runId + "/tasks")
                        .header("X-Project-Id", project))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items[0].attempt").value(1))
                .andExpect(jsonPath("$.items[0].m3RunId").isNotEmpty())
                .andReturn();
        JsonNode taskItems = om.readTree(tasksResult.getResponse().getContentAsString())
                .get("items");

        int successCount = 0;
        int invalidCount = 0;
        BigDecimal totalCost = BigDecimal.ZERO;
        Map<String, Integer> expectedDistribution = new HashMap<>();
        for (JsonNode task : taskItems) {
            String outcome = task.get("outcome").asText();
            String category = task.get("failureCategory").asText();
            assertThat(outcome).isIn("SUCCESS", "FAILED", "ERROR");
            assertThat(category).isNotBlank();
            if ("SUCCESS".equals(outcome)) {
                successCount++;
            }
            if ("LOGIN_REQUIRED".equals(category)) {
                invalidCount++;
            }
            expectedDistribution.merge(category, 1, Integer::sum);
            BigDecimal cost = task.get("cost").decimalValue();
            BigDecimal expectedCost = EvalWorker.calculateCost(
                    task.get("tokenIn").asInt(),
                    task.get("cachedTokens").asInt(),
                    task.get("tokenOut").asInt());
            assertThat(cost).isEqualByComparingTo(expectedCost);
            assertThat(task.get("steps").asInt()).isGreaterThanOrEqualTo(0);
            assertThat(task.get("latencyMs").asInt()).isGreaterThan(0);
            assertThat(task.has("trajectoryKey")).isFalse();
            totalCost = totalCost.add(cost);
        }

        int effective = 3 - invalidCount;
        double expectedRate = effective == 0 ? 0.0 : (double) successCount / effective;
        BigDecimal expectedPerTask = effective == 0
                ? BigDecimal.ZERO
                : totalCost.divide(BigDecimal.valueOf(effective), 6, RoundingMode.HALF_UP);

        MvcResult reportResult = perform(get("/api/eval/runs/" + runId + "/report")
                        .header("X-Project-Id", project))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runId").value(runId))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.totalTasks").value(3))
                .andExpect(jsonPath("$.finishedTasks").value(3))
                .andExpect(jsonPath("$.invalidTasks").value(invalidCount))
                .andExpect(jsonPath("$.invalidTaskRule").value("failureCategory=LOGIN_REQUIRED"))
                .andExpect(jsonPath("$.effectiveTasks").value(effective))
                .andExpect(jsonPath("$.p50LatencyMs").isNumber())
                .andExpect(jsonPath("$.p95LatencyMs").isNumber())
                .andReturn();
        JsonNode report = om.readTree(reportResult.getResponse().getContentAsString());
        assertThat(report.get("successRate").asDouble()).isCloseTo(expectedRate, within(1e-9));
        assertThat(report.get("totalCost").asDouble()).isCloseTo(totalCost.doubleValue(), within(1e-9));
        assertThat(report.get("costPerTask").asDouble())
                .isCloseTo(expectedPerTask.doubleValue(), within(1e-9));

        Map<String, Integer> actualDistribution = new HashMap<>();
        for (JsonNode item : report.get("failureDistribution")) {
            actualDistribution.put(item.get("failureCategory").asText(), item.get("count").asInt());
        }
        assertThat(actualDistribution).isEqualTo(expectedDistribution);

        perform(get("/api/eval/runs").header("X-Project-Id", project))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].runId").value(runId));

        perform(post("/api/eval/runs/" + runId + "/cancel")
                        .header("X-Project-Id", project))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("eval-run-state-conflict"));

        perform(get("/api/eval/runs/" + runId)
                        .header("X-Project-Id", project + "_other"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));

        perform(get("/api/eval/runs/run_missing")
                        .header("X-Project-Id", project))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("run-not-found"));
    }

    @Test
    void validationAndIsolation() throws Exception {
        String project = uniqueProject();

        perform(post("/api/eval/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(baseRequest(project) + "}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));

        perform(post("/api/eval/runs")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        perform(post("/api/eval/runs")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        perform(post("/api/eval/runs")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subsetId\":\"s\",\"modelVersion\":\"m\",\"promptVersion\":\"p\",\"mode\":\"dev\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        perform(post("/api/eval/runs")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(baseRequest(project).replace("\"mode\":\"dev\"", "\"mode\":\"prod\"") + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        perform(post("/api/eval/runs")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(baseRequest(project) + ",\"taskIds\":{\"a\":1}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        perform(post("/api/eval/runs")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(baseRequest(project) + ",\"profileId\":\"prof_abc\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        perform(post("/api/eval/runs")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(baseRequest(project)
                                + ",\"profileId\":\"prof_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\",\"profileVersion\":1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("profile-version-invalid"));

        perform(post("/api/eval/runs")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(baseRequest(project) + ",\"source\":\"WORKFLOW\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        perform(post("/api/eval/runs")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(baseRequest(project) + ",\"maxSteps\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        perform(get("/api/eval/runs").header("X-Project-Id", project))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void profilePairIsValidatedAndEchoed() throws Exception {
        String project = uniqueProject();
        String profileBody = perform(post("/api/profiles")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"eval-profile\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String profileId = om.readTree(profileBody).get("profileId").asText();

        MvcResult created = perform(post("/api/eval/runs")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(baseRequest(project)
                                + ",\"profileId\":\"" + profileId + "\",\"profileVersion\":1}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.profileId").value(profileId))
                .andExpect(jsonPath("$.profileVersion").value(1))
                .andExpect(jsonPath("$.totalTasks").value(20))
                .andExpect(jsonPath("$.taskIds").doesNotExist())
                .andReturn();
        String runId = om.readTree(created.getResponse().getContentAsString()).get("runId").asText();
        assertThat(awaitTerminal(project, runId).get("status").asText()).isEqualTo("SUCCEEDED");

        perform(post("/api/eval/runs")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(baseRequest(project)
                                + ",\"profileId\":\"" + profileId + "\",\"profileVersion\":2}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("profile-version-invalid"));
    }

    private JsonNode awaitTerminal(String project, String runId) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000L;
        JsonNode run = null;
        while (System.currentTimeMillis() < deadline) {
            MvcResult result = perform(get("/api/eval/runs/" + runId)
                            .header("X-Project-Id", project))
                    .andExpect(status().isOk())
                    .andReturn();
            run = om.readTree(result.getResponse().getContentAsString());
            String status = run.get("status").asText();
            if ("SUCCEEDED".equals(status) || "FAILED".equals(status) || "CANCELLED".equals(status)) {
                return run;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("eval run did not reach terminal state: " + run);
    }

    private static String baseRequest(String project) {
        return "{\"tasksetVersion\":\"miniwob_v1\",\"subsetId\":\"subset_1\","
                + "\"modelVersion\":\"mock-v1\",\"promptVersion\":\"prompt-v1\",\"mode\":\"dev\"";
    }

    /**
     * 造一个只属于当前用户的项目。
     *
     * <p>不能只生成 id：{@code X-Project-Id} 现在要过成员校验，库里没有这行
     * {@code project_members} 的话，后面的请求全是 403。
     */
    private String uniqueProject() {
        String project = "proj_eval_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        jdbc.update("insert into projects (id, name) values (?, ?)", project, "test-" + project);
        jdbc.update("insert into project_members (user_id, project_id, role) values (?, ?, ?)",
                userId, project, "OWNER");
        return project;
    }
}
