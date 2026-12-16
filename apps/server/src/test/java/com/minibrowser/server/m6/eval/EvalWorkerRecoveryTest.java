package com.minibrowser.server.m6.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.contract.model.EvalRun;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 评测执行器的持久状态机：启动恢复、断点续跑、残缺任务快照的确定性失败路径。
 */
@SpringBootTest
@AutoConfigureMockMvc
class EvalWorkerRecoveryTest {

    @Autowired
    private EvalWorker worker;

    @Autowired
    private EvalService evals;

    @Autowired
    private EvalRunRepository runs;

    @Autowired
    private EvalTaskRepository tasks;

    @Autowired
    private EvalResultRepository results;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper om;

    @Test
    void recoverOnStartupRunsQueuedBatchAndResumesRunningBatch() throws Exception {
        String project = uniqueProject();

        // 场景一：事务已提交但进程在 dispatch 前退出，run 停在 QUEUED。
        String queuedRunId = saveRun(project, "QUEUED", 2, 0, null);
        saveTask(queuedRunId, "miniwob.click-button", "QUEUED", 0);
        saveTask(queuedRunId, "miniwob.enter-text", "QUEUED", 0);

        // 场景二：进程在第二个任务执行中退出，run 停在 RUNNING。
        String runningRunId = saveRun(project, "RUNNING", 3, 1, Instant.now().minusSeconds(30));
        saveTask(runningRunId, "miniwob.click-button", "SUCCEEDED", 1);
        EvalTaskEntity interrupted = saveTask(runningRunId, "miniwob.click-checkboxes", "RUNNING", 1);
        interrupted.setStartedAt(Instant.now().minusSeconds(10));
        interrupted.setM3RunId(UUID.randomUUID().toString());
        tasks.saveAndFlush(interrupted);
        saveResult(runningRunId, "miniwob.click-button", "SUCCESS", "NONE", 100);
        saveTask(runningRunId, "miniwob.enter-text", "QUEUED", 0);

        worker.recoverOnStartup();

        JsonNode queuedRun = awaitTerminal(project, queuedRunId);
        assertThat(queuedRun.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(queuedRun.get("finishedTasks").asInt()).isEqualTo(2);
        List<EvalTaskEntity> queuedTasks = tasks.findByRunIdOrderByTaskIdAsc(queuedRunId);
        assertThat(queuedTasks).hasSize(2);
        assertThat(queuedTasks).allSatisfy(task -> {
            assertThat(task.getStatus()).isIn("SUCCEEDED", "FAILED", "ERROR");
            assertThat(task.getAttempt()).isEqualTo(1);
        });
        assertThat(results.countByRunId(queuedRunId)).isEqualTo(2);

        JsonNode runningRun = awaitTerminal(project, runningRunId);
        assertThat(runningRun.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(runningRun.get("finishedTasks").asInt()).isEqualTo(3);
        // 已完成任务的尝试次数与结果保持不变，不允许重跑覆盖。
        EvalTaskEntity done = tasks.findByRunIdAndTaskId(runningRunId, "miniwob.click-button").orElseThrow();
        assertThat(done.getStatus()).isEqualTo("SUCCEEDED");
        assertThat(done.getAttempt()).isEqualTo(1);
        // 被中断的孤儿任务明确记为 ENV_ERROR，而不是模型失败或悄悄跳过。
        EvalTaskEntity resumed = tasks.findByRunIdAndTaskId(runningRunId, "miniwob.click-checkboxes").orElseThrow();
        assertThat(resumed.getStatus()).isEqualTo("ERROR");
        assertThat(resumed.getAttempt()).isEqualTo(1);
        EvalResultEntity envError = results.findByRunId(runningRunId).stream()
                .filter(r -> r.getTaskPk().equals(resumed.getId()))
                .findFirst().orElseThrow();
        assertThat(envError.getOutcome()).isEqualTo("ERROR");
        assertThat(envError.getFailureCategory()).isEqualTo("ENV_ERROR");
        assertThat(envError.getCost()).isEqualByComparingTo(BigDecimal.ZERO);
        // 其余 QUEUED 任务在续跑中继续完成。
        EvalTaskEntity continued = tasks.findByRunIdAndTaskId(runningRunId, "miniwob.enter-text").orElseThrow();
        assertThat(continued.getStatus()).isIn("SUCCEEDED", "FAILED", "ERROR");
        assertThat(continued.getAttempt()).isEqualTo(1);
        assertThat(results.countByRunId(runningRunId)).isEqualTo(3);

        // 续跑后的终态报告包含 3 个已判定任务与 1 个 ENV_ERROR。
        JsonNode report = om.readTree(mvc.perform(get("/api/eval/runs/" + runningRunId + "/report")
                        .header("X-Project-Id", project))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertThat(report.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(report.get("finishedTasks").asInt()).isEqualTo(3);
        boolean hasEnvError = false;
        for (JsonNode item : report.get("failureDistribution")) {
            if ("ENV_ERROR".equals(item.get("failureCategory").asText())) {
                hasEnvError = true;
                assertThat(item.get("count").asInt()).isEqualTo(1);
            }
        }
        assertThat(hasEnvError).isTrue();
    }

    @Test
    void cancelledBatchIsNeverExecutedByRecoveryOrDuplicateDispatch() throws Exception {
        String project = uniqueProject();
        String runId = saveRun(project, "QUEUED", 1, 0, null);
        saveTask(runId, "miniwob.click-button", "QUEUED", 0);

        evals.cancel(project, runId);
        worker.dispatch(runId);
        Thread.sleep(300);

        JsonNode run = awaitTerminal(project, runId);
        assertThat(run.get("status").asText()).isEqualTo("CANCELLED");
        assertThat(run.get("finishedTasks").asInt()).isEqualTo(0);
        EvalTaskEntity task = tasks.findByRunIdOrderByTaskIdAsc(runId).get(0);
        assertThat(task.getStatus()).isEqualTo("CANCELLED");
        assertThat(task.getAttempt()).isEqualTo(0);
        assertThat(results.countByRunId(runId)).isEqualTo(0);
    }

    @Test
    void duplicateDispatchDoesNotRerunTerminalBatch() throws Exception {
        String project = uniqueProject();
        String runId = saveRun(project, "QUEUED", 2, 0, null);
        saveTask(runId, "miniwob.click-button", "QUEUED", 0);
        saveTask(runId, "miniwob.enter-text", "QUEUED", 0);

        worker.dispatch(runId);
        JsonNode first = awaitTerminal(project, runId);
        assertThat(first.get("status").asText()).isEqualTo("SUCCEEDED");
        List<EvalTaskEntity> afterFirst = tasks.findByRunIdOrderByTaskIdAsc(runId);
        long resultsAfterFirst = results.countByRunId(runId);

        worker.dispatch(runId);
        Thread.sleep(300);

        EvalRun second = evals.get(project, runId);
        assertThat(second.getStatus().getValue()).isEqualTo("SUCCEEDED");
        assertThat(second.getFinishedTasks()).isEqualTo(2);
        List<EvalTaskEntity> afterSecond = tasks.findByRunIdOrderByTaskIdAsc(runId);
        assertThat(afterSecond).hasSize(2);
        for (int i = 0; i < afterFirst.size(); i++) {
            assertThat(afterSecond.get(i).getStatus()).isEqualTo(afterFirst.get(i).getStatus());
            assertThat(afterSecond.get(i).getAttempt()).isEqualTo(1);
            assertThat(afterSecond.get(i).getM3RunId()).isEqualTo(afterFirst.get(i).getM3RunId());
        }
        assertThat(results.countByRunId(runId)).isEqualTo(resultsAfterFirst).isEqualTo(2);
    }

    @Test
    void incompleteTaskSnapshotFailsExplicitlyWithEnvError() throws Exception {
        String project = uniqueProject();
        // totalTasks=2 但只有 1 条任务行：快照残缺，不能悄悄跳过并标记成功。
        String runId = saveRun(project, "QUEUED", 2, 0, null);
        saveTask(runId, "miniwob.click-button", "QUEUED", 0);

        worker.dispatch(runId);
        JsonNode run = awaitTerminal(project, runId);
        assertThat(run.get("status").asText()).isEqualTo("FAILED");
        assertThat(run.get("finishedTasks").asInt()).isEqualTo(1);
        assertThat(run.has("finishedAt")).isTrue();
        EvalTaskEntity task = tasks.findByRunIdOrderByTaskIdAsc(runId).get(0);
        assertThat(task.getStatus()).isEqualTo("ERROR");
        EvalResultEntity result = results.findByRunId(runId).get(0);
        assertThat(result.getOutcome()).isEqualTo("ERROR");
        assertThat(result.getFailureCategory()).isEqualTo("ENV_ERROR");
    }

    @Test
    void requestValidationStillRejectsBadPayloads() throws Exception {
        String project = uniqueProject();
        String base = "{\"tasksetVersion\":\"miniwob_v1\",\"subsetId\":\"subset_1\","
                + "\"modelVersion\":\"mock-v1\",\"promptVersion\":\"prompt-v1\",\"mode\":\"dev\"";
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/eval/runs")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(base + ",\"taskIds\":[\"miniwob.click-button\",\"miniwob.click-button\"]}"))
                .andExpect(status().isBadRequest());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/eval/runs")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(base + ",\"maxSteps\":0}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/eval/runs").header("X-Project-Id", project))
                .andExpect(status().isOk());
    }

    private JsonNode awaitTerminal(String project, String runId) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000L;
        JsonNode run = null;
        while (System.currentTimeMillis() < deadline) {
            MvcResult result = mvc.perform(get("/api/eval/runs/" + runId)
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

    private String saveRun(String project, String status, int totalTasks, int finishedTasks, Instant startedAt) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String runId = "run_rec_" + suffix;
        EvalRunEntity run = new EvalRunEntity();
        run.setId(runId);
        run.setProjectId(project);
        run.setTasksetVersion("miniwob_v1");
        run.setSubsetId("subset_1");
        run.setModelVersion("mock-v1");
        run.setPromptVersion("prompt-v1");
        run.setMode("dev");
        run.setStatus(status);
        run.setTotalTasks(totalTasks);
        run.setFinishedTasks(finishedTasks);
        run.setCreatedAt(Instant.now());
        run.setStartedAt(startedAt);
        runs.saveAndFlush(run);
        return runId;
    }

    private EvalTaskEntity saveTask(String runId, String taskId, String status, int attempt) {
        EvalTaskEntity task = new EvalTaskEntity();
        task.setId("task_rec_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        task.setRunId(runId);
        task.setTaskId(taskId);
        task.setStatus(status);
        task.setAttempt(attempt);
        if (!"QUEUED".equals(status)) {
            task.setStartedAt(Instant.now().minusSeconds(5));
        }
        tasks.saveAndFlush(task);
        return task;
    }

    private void saveResult(String runId, String taskId, String outcome, String category, int latencyMs) {
        EvalTaskEntity task = tasks.findByRunIdAndTaskId(runId, taskId).orElseThrow();
        EvalResultEntity result = new EvalResultEntity();
        result.setId("res_rec_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        result.setTaskPk(task.getId());
        result.setRunId(runId);
        result.setOutcome(outcome);
        result.setFailureCategory(category);
        result.setJudgeSource("OFFICIAL");
        result.setSteps(2);
        result.setLatencyMs(latencyMs);
        result.setTokenIn(100);
        result.setTokenOut(20);
        result.setCachedTokens(0);
        result.setCost(new BigDecimal("0.000160"));
        result.setCreatedAt(Instant.now());
        results.saveAndFlush(result);
    }

    private static String uniqueProject() {
        return "proj_rec_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
