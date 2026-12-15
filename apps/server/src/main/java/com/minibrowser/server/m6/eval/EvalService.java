package com.minibrowser.server.m6.eval;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.contract.model.EvalFailureCount;
import com.minibrowser.server.contract.model.EvalReport;
import com.minibrowser.server.contract.model.EvalRun;
import com.minibrowser.server.contract.model.EvalRunList;
import com.minibrowser.server.contract.model.EvalTaskResult;
import com.minibrowser.server.contract.model.EvalTaskResultList;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m6.profile.ProfileEntity;
import com.minibrowser.server.m6.profile.ProfileRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * C6 评测批次的业务层：项目隔离、创建快照、任务/报告读取、取消。
 */
@Service
public class EvalService {

    private static final String INVALID_TASK_RULE = "failureCategory=LOGIN_REQUIRED";
    private static final int MAX_STORED_TASK_IDS_LENGTH = 4000;
    private static final Set<String> TERMINAL_OUTCOMES = Set.of("SUCCESS", "FAILED", "ERROR");
    private static final List<EvalFailureCount.FailureCategoryEnum> CATEGORY_ORDER =
            Arrays.asList(EvalFailureCount.FailureCategoryEnum.values());

    private final EvalRunRepository runs;
    private final EvalTaskRepository tasks;
    private final EvalResultRepository results;
    private final ProfileRepository profiles;
    private final ObjectMapper objectMapper;
    private final EvalWorker worker;

    public EvalService(EvalRunRepository runs,
                       EvalTaskRepository tasks,
                       EvalResultRepository results,
                       ProfileRepository profiles,
                       ObjectMapper objectMapper,
                       EvalWorker worker) {
        this.runs = runs;
        this.tasks = tasks;
        this.results = results;
        this.profiles = profiles;
        this.objectMapper = objectMapper;
        this.worker = worker;
    }

    @Transactional
    public EvalRun create(String projectId, JsonNode body) {
        EvalRequestParser.Command cmd = EvalRequestParser.parse(body);
        validateProfile(projectId, cmd);

        List<String> resolvedTasks = cmd.taskIds().isEmpty()
                ? EvalTaskCatalog.defaultTasks()
                : cmd.taskIds();
        String storedTaskIds = cmd.taskIds().isEmpty() ? null : writeTaskIds(cmd.taskIds());
        if (storedTaskIds != null && storedTaskIds.length() > MAX_STORED_TASK_IDS_LENGTH) {
            throw invalid("taskIds 总长度超过存储上限，请减少任务数量");
        }

        EvalRunEntity run = new EvalRunEntity();
        run.setId("run_" + compactUuid());
        run.setProjectId(projectId);
        run.setTasksetVersion(cmd.tasksetVersion());
        run.setSubsetId(cmd.subsetId());
        run.setModelVersion(cmd.modelVersion());
        run.setPromptVersion(cmd.promptVersion());
        run.setProfileId(cmd.profileId());
        run.setProfileVersion(cmd.profileVersion());
        run.setMode(cmd.mode());
        run.setStatus("QUEUED");
        run.setMaxSteps(cmd.maxSteps());
        run.setMaxBudget(cmd.maxBudget());
        run.setTaskIds(storedTaskIds);
        run.setTotalTasks(resolvedTasks.size());
        run.setFinishedTasks(0);
        run.setCreatedAt(Instant.now());
        runs.save(run);

        List<EvalTaskEntity> taskEntities = new ArrayList<>(resolvedTasks.size());
        for (String taskId : resolvedTasks) {
            EvalTaskEntity task = new EvalTaskEntity();
            task.setId("task_" + compactUuid());
            task.setRunId(run.getId());
            task.setTaskId(taskId);
            task.setStatus("QUEUED");
            task.setAttempt(0);
            taskEntities.add(task);
        }
        tasks.saveAll(taskEntities);

        EvalRun dto = toRun(run);
        scheduleWorker(run.getId());
        return dto;
    }

    @Transactional(readOnly = true)
    public EvalRunList list(String projectId) {
        List<EvalRunEntity> rows = runs.findByProjectIdOrderByCreatedAtDesc(projectId);
        EvalRunList list = new EvalRunList(rows.stream().map(this::toRun).toList());
        list.setTotal(rows.size());
        return list;
    }

    @Transactional(readOnly = true)
    public EvalRun get(String projectId, String runId) {
        return toRun(requireOwned(projectId, runId));
    }

    @Transactional(readOnly = true)
    public EvalTaskResultList listTasks(String projectId, String runId) {
        requireOwned(projectId, runId);
        List<EvalTaskEntity> taskRows = tasks.findByRunIdOrderByTaskIdAsc(runId);
        Map<String, EvalResultEntity> resultByTask = results.findByRunId(runId).stream()
                .collect(Collectors.toMap(EvalResultEntity::getTaskPk, r -> r, (a, b) -> a));
        List<EvalTaskResult> items = taskRows.stream()
                .map(task -> toTaskResult(task, resultByTask.get(task.getId())))
                .toList();
        EvalTaskResultList list = new EvalTaskResultList(items);
        list.setTotal(items.size());
        return list;
    }

    @Transactional(readOnly = true)
    public EvalReport report(String projectId, String runId) {
        EvalRunEntity run = requireOwned(projectId, runId);
        String status = run.getStatus();
        if (!"SUCCEEDED".equals(status) && !"FAILED".equals(status) && !"CANCELLED".equals(status)) {
            throw new ApiException(409, "eval-run-not-finished", "评测批次尚未结束，报告不可用");
        }

        List<EvalResultEntity> judged = results.findByRunId(runId).stream()
                .filter(r -> r.getOutcome() != null && TERMINAL_OUTCOMES.contains(r.getOutcome()))
                .toList();
        int finished = judged.size();
        int invalid = (int) judged.stream()
                .filter(r -> "LOGIN_REQUIRED".equals(r.getFailureCategory()))
                .count();
        int effective = finished - invalid;
        long successes = judged.stream().filter(r -> "SUCCESS".equals(r.getOutcome())).count();
        BigDecimal totalCost = judged.stream()
                .map(EvalResultEntity::getCost)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        double totalCostValue = totalCost.doubleValue();
        double successRate = effective == 0 ? 0.0 : (double) successes / effective;
        double costPerTask = effective == 0
                ? 0.0
                : totalCost.divide(BigDecimal.valueOf(effective), 6, RoundingMode.HALF_UP).doubleValue();

        Map<String, Long> counts = judged.stream()
                .collect(Collectors.groupingBy(
                        r -> r.getFailureCategory() == null ? "NONE" : r.getFailureCategory(),
                        Collectors.counting()));
        List<EvalFailureCount> distribution = CATEGORY_ORDER.stream()
                .filter(category -> counts.getOrDefault(category.getValue(), 0L) > 0)
                .map(category -> new EvalFailureCount(category,
                        counts.get(category.getValue()).intValue()))
                .toList();

        EvalReport report = new EvalReport(
                run.getId(),
                EvalReport.StatusEnum.fromValue(status),
                run.getTotalTasks(),
                finished,
                invalid,
                INVALID_TASK_RULE,
                effective,
                successRate,
                totalCostValue,
                costPerTask,
                distribution,
                System.currentTimeMillis());

        List<Integer> latencies = judged.stream()
                .map(EvalResultEntity::getLatencyMs)
                .filter(Objects::nonNull)
                .sorted()
                .toList();
        if (!latencies.isEmpty()) {
            report.setP50LatencyMs(percentile(latencies, 50));
            report.setP95LatencyMs(percentile(latencies, 95));
        }
        return report;
    }

    @Transactional
    public EvalRun cancel(String projectId, String runId) {
        EvalRunEntity run = runs.findByIdForUpdate(runId)
                .orElseThrow(() -> new ApiException(404, "run-not-found", "评测批次不存在"));
        if (!projectId.equals(run.getProjectId())) {
            throw new ApiException(403, "project-mismatch", "评测批次不属于当前项目");
        }
        if (!"QUEUED".equals(run.getStatus()) && !"RUNNING".equals(run.getStatus())) {
            throw new ApiException(409, "eval-run-state-conflict", "评测批次已结束，不能取消");
        }

        Instant now = Instant.now();
        run.setStatus("CANCELLED");
        run.setFinishedAt(now);
        for (EvalTaskEntity task : tasks.findByRunIdOrderByTaskIdAsc(runId)) {
            if (!"SUCCEEDED".equals(task.getStatus())
                    && !"FAILED".equals(task.getStatus())
                    && !"ERROR".equals(task.getStatus())
                    && !"CANCELLED".equals(task.getStatus())) {
                task.setStatus("CANCELLED");
                task.setFinishedAt(now);
                tasks.save(task);
            }
        }
        run.setFinishedTasks((int) results.countByRunId(runId));
        runs.save(run);
        return toRun(run);
    }

    private void validateProfile(String projectId, EvalRequestParser.Command cmd) {
        if (cmd.profileId() == null) {
            return;
        }
        ProfileEntity profile = profiles.findById(cmd.profileId()).orElse(null);
        if (profile == null
                || profile.isDeleted()
                || !projectId.equals(profile.getProjectId())
                || cmd.profileVersion() > profile.getCurrentVersion()) {
            throw new ApiException(400, "profile-version-invalid", "Profile 版本不存在或不可用");
        }
    }

    private EvalRunEntity requireOwned(String projectId, String runId) {
        EvalRunEntity run = runs.findById(runId)
                .orElseThrow(() -> new ApiException(404, "run-not-found", "评测批次不存在"));
        if (!projectId.equals(run.getProjectId())) {
            throw new ApiException(403, "project-mismatch", "评测批次不属于当前项目");
        }
        return run;
    }

    private void scheduleWorker(String runId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    worker.dispatch(runId);
                }
            });
        } else {
            worker.dispatch(runId);
        }
    }

    private EvalRun toRun(EvalRunEntity run) {
        EvalRun dto = new EvalRun(
                run.getId(),
                run.getTasksetVersion(),
                run.getSubsetId(),
                run.getModelVersion(),
                run.getPromptVersion(),
                EvalRun.ModeEnum.fromValue(run.getMode()),
                EvalRun.StatusEnum.fromValue(run.getStatus()),
                run.getTotalTasks(),
                run.getFinishedTasks(),
                run.getCreatedAt().toEpochMilli());
        dto.setProfileId(run.getProfileId());
        dto.setProfileVersion(run.getProfileVersion());
        dto.setSource(EvalRun.SourceEnum.EVAL);
        dto.setMaxSteps(run.getMaxSteps());
        if (run.getMaxBudget() != null) {
            dto.setMaxBudget(run.getMaxBudget().doubleValue());
        }
        dto.setTaskIds(parseTaskIds(run.getTaskIds()));
        dto.setCreatedBy(run.getCreatedBy());
        if (run.getStartedAt() != null) {
            dto.setStartedAt(run.getStartedAt().toEpochMilli());
        }
        if (run.getFinishedAt() != null) {
            dto.setFinishedAt(run.getFinishedAt().toEpochMilli());
        }
        return dto;
    }

    private static EvalTaskResult toTaskResult(EvalTaskEntity task, EvalResultEntity result) {
        EvalTaskResult dto = new EvalTaskResult(
                task.getTaskId(),
                EvalTaskResult.StatusEnum.fromValue(task.getStatus()),
                task.getAttempt());
        if (task.getM3RunId() != null && !task.getM3RunId().isBlank()) {
            try {
                dto.setM3RunId(UUID.fromString(task.getM3RunId()));
            } catch (IllegalArgumentException ignored) {
                // 历史数据里若存了非 UUID，响应里省略而不是让整个列表 500。
            }
        }
        dto.setTaskVersion(task.getTaskVersion());
        if (result != null) {
            if (result.getOutcome() != null) {
                dto.setOutcome(EvalTaskResult.OutcomeEnum.fromValue(result.getOutcome()));
            }
            if (result.getFailureCategory() != null) {
                dto.setFailureCategory(
                        EvalTaskResult.FailureCategoryEnum.fromValue(result.getFailureCategory()));
            }
            if (result.getJudgeSource() != null) {
                dto.setJudgeSource(EvalTaskResult.JudgeSourceEnum.fromValue(result.getJudgeSource()));
            }
            dto.setSteps(result.getSteps());
            dto.setLatencyMs(result.getLatencyMs());
            dto.setTokenIn(result.getTokenIn());
            dto.setTokenOut(result.getTokenOut());
            dto.setCachedTokens(result.getCachedTokens());
            if (result.getCost() != null) {
                dto.setCost(result.getCost().doubleValue());
            }
            dto.setTrajectoryKey(result.getTrajectoryKey());
            dto.setScreenshotKey(result.getScreenshotKey());
        }
        if (task.getStartedAt() != null) {
            dto.setStartedAt(task.getStartedAt().toEpochMilli());
        }
        if (task.getFinishedAt() != null) {
            dto.setFinishedAt(task.getFinishedAt().toEpochMilli());
        }
        return dto;
    }

    private String writeTaskIds(List<String> taskIds) {
        try {
            return objectMapper.writeValueAsString(taskIds);
        } catch (JsonProcessingException ex) {
            throw new ApiException(500, "internal", "taskIds 序列化失败");
        }
    }

    private List<String> parseTaskIds(String stored) {
        if (stored == null || stored.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(stored, new TypeReference<List<String>>() {
            });
        } catch (JsonProcessingException ex) {
            throw new ApiException(500, "internal", "taskIds 快照解析失败");
        }
    }

    private static Integer percentile(List<Integer> sortedLatencies, int percentile) {
        int rank = (int) Math.ceil(percentile / 100.0 * sortedLatencies.size());
        int index = Math.max(0, Math.min(sortedLatencies.size() - 1, rank - 1));
        return sortedLatencies.get(index);
    }

    private static String compactUuid() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static ApiException invalid(String detail) {
        return new ApiException(400, "invalid-argument", detail);
    }
}
