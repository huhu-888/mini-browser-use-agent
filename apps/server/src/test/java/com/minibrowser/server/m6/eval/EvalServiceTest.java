package com.minibrowser.server.m6.eval;

import com.minibrowser.server.contract.model.EvalFailureCount;
import com.minibrowser.server.contract.model.EvalReport;
import com.minibrowser.server.contract.model.EvalRun;
import com.minibrowser.server.m2.api.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

@SpringBootTest
class EvalServiceTest {

    @Autowired
    private EvalService evals;

    @Autowired
    private EvalRunRepository runs;

    @Autowired
    private EvalTaskRepository tasks;

    @Autowired
    private EvalResultRepository results;

    @Test
    void reportAggregatesJudgedResultsOnly() {
        String project = uniqueProject();
        String runId = saveRun(project, "SUCCEEDED", 4, 4);
        saveResult(runId, 1, "SUCCESS", "NONE", 100, "0.001000");
        saveResult(runId, 2, "FAILED", "MODEL_ACTION_ERROR", 300, "0.002000");
        saveResult(runId, 3, "FAILED", "LOGIN_REQUIRED", 200, "0.003000");
        saveResult(runId, 4, "ERROR", "ENV_ERROR", 500, "0.004000");

        EvalReport report = evals.report(project, runId);

        assertThat(report.getRunId()).isEqualTo(runId);
        assertThat(report.getStatus()).isEqualTo(EvalReport.StatusEnum.SUCCEEDED);
        assertThat(report.getTotalTasks()).isEqualTo(4);
        assertThat(report.getFinishedTasks()).isEqualTo(4);
        assertThat(report.getInvalidTasks()).isEqualTo(1);
        assertThat(report.getInvalidTaskRule()).isEqualTo("failureCategory=LOGIN_REQUIRED");
        assertThat(report.getEffectiveTasks()).isEqualTo(3);
        assertThat(report.getSuccessRate()).isCloseTo(1.0 / 3.0, within(1e-9));
        assertThat(report.getTotalCost()).isCloseTo(0.01, within(1e-9));
        assertThat(report.getCostPerTask()).isCloseTo(0.003333, within(1e-9));
        assertThat(report.getP50LatencyMs()).isEqualTo(200);
        assertThat(report.getP95LatencyMs()).isEqualTo(500);
        assertThat(report.getGeneratedAt()).isNotNull();

        Map<String, Integer> distribution = report.getFailureDistribution().stream()
                .collect(Collectors.toMap(
                        item -> item.getFailureCategory().getValue(),
                        EvalFailureCount::getCount));
        assertThat(distribution).containsExactlyInAnyOrderEntriesOf(
                Map.of("NONE", 1, "MODEL_ACTION_ERROR", 1, "ENV_ERROR", 1, "LOGIN_REQUIRED", 1));
    }

    @Test
    void reportRejectsNonTerminalRun() {
        String project = uniqueProject();
        String runId = saveRun(project, "QUEUED", 1, 0);
        assertThatThrownBy(() -> evals.report(project, runId))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.getStatus()).isEqualTo(409);
                    assertThat(api.getCode()).isEqualTo("eval-run-not-finished");
                });
    }

    @Test
    void cancelFreezesRunAndPreservesFinishedTasks() {
        String project = uniqueProject();
        String runId = saveRun(project, "RUNNING", 3, 1);
        saveTask(runId, 1, "SUCCEEDED");
        saveTask(runId, 2, "RUNNING");
        saveTask(runId, 3, "QUEUED");
        saveResult(runId, 1, "SUCCESS", "NONE", 100, "0.001000");

        EvalRun cancelled = evals.cancel(project, runId);

        assertThat(cancelled.getStatus()).isEqualTo(EvalRun.StatusEnum.CANCELLED);
        assertThat(cancelled.getFinishedTasks()).isEqualTo(1);
        Map<Integer, String> taskStatuses = tasks.findByRunIdOrderByTaskIdAsc(runId).stream()
                .collect(Collectors.toMap(
                        task -> Integer.parseInt(task.getTaskId().replace("task_", "")),
                        EvalTaskEntity::getStatus));
        assertThat(taskStatuses).containsEntry(1, "SUCCEEDED")
                .containsEntry(2, "CANCELLED")
                .containsEntry(3, "CANCELLED");

        assertThatThrownBy(() -> evals.cancel(project, runId))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.getStatus()).isEqualTo(409);
                    assertThat(api.getCode()).isEqualTo("eval-run-state-conflict");
                });
    }

    @Test
    void costFormulaMatchesContract() {
        assertThat(EvalWorker.calculateCost(1400, 200, 200))
                .isEqualByComparingTo(new BigDecimal("0.004008"));
    }

    private String saveRun(String project, String status, int totalTasks, int finishedTasks) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String runId = "run_rpt_" + suffix;
        EvalRunEntity run = new EvalRunEntity();
        run.setId(runId);
        run.setProjectId(project);
        run.setTasksetVersion("taskset_v1");
        run.setSubsetId("subset_1");
        run.setModelVersion("model_v1");
        run.setPromptVersion("prompt_v1");
        run.setMode("dev");
        run.setStatus(status);
        run.setTotalTasks(totalTasks);
        run.setFinishedTasks(finishedTasks);
        run.setCreatedAt(Instant.now());
        runs.saveAndFlush(run);
        return runId;
    }

    private void saveTask(String runId, int index, String status) {
        EvalTaskEntity task = new EvalTaskEntity();
        task.setId(taskId(runId, index));
        task.setRunId(runId);
        task.setTaskId("task_" + index);
        task.setStatus(status);
        task.setAttempt("QUEUED".equals(status) ? 0 : 1);
        tasks.saveAndFlush(task);
    }

    private void saveResult(String runId, int index, String outcome, String category,
                            int latencyMs, String cost) {
        EvalResultEntity result = new EvalResultEntity();
        result.setId("res_rpt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        result.setTaskPk(taskId(runId, index));
        result.setRunId(runId);
        result.setOutcome(outcome);
        result.setFailureCategory(category);
        result.setJudgeSource("OFFICIAL");
        result.setLatencyMs(latencyMs);
        result.setCost(new BigDecimal(cost));
        results.saveAndFlush(result);
    }

    private static String taskId(String runId, int index) {
        return runId.substring(0, Math.min(runId.length(), 30)) + "_t" + index;
    }

    private static String uniqueProject() {
        return "proj_svc_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
