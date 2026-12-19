package com.minibrowser.server.m3.service;

import com.minibrowser.server.m3.client.M3ClientException;
import com.minibrowser.server.m3.client.ProfileClient;
import com.minibrowser.server.m3.client.ProfileInfo;
import com.minibrowser.server.m3.config.M3Properties;
import com.minibrowser.server.m3.entity.AgentRunEntity;
import com.minibrowser.server.m3.entity.AgentTaskEntity;
import com.minibrowser.server.m3.event.RunEventWriter;
import com.minibrowser.server.m3.model.Actor;
import com.minibrowser.server.m3.model.RunEventType;
import com.minibrowser.server.m3.model.RunStatus;
import com.minibrowser.server.m3.model.TaskSource;
import com.minibrowser.server.m3.repo.AgentCaseRepository;
import com.minibrowser.server.m3.repo.AgentRunRepository;
import com.minibrowser.server.m3.repo.AgentTaskRepository;
import com.minibrowser.server.m3.run.QueueFullException;
import com.minibrowser.server.m3.run.RunCredentials;
import com.minibrowser.server.m3.run.RunScheduler;
import com.minibrowser.server.m3.web.M3ApiException;
import com.minibrowser.server.m3.web.dto.M3Dtos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * POST /runs 的入口编排：参数校验 → Profile 可用性校验 → 两阶段准入 → 单事务落库 → 事务提交后投递。
 *
 * <p>队列满时在落库之前就返回 429，库里不会出现孤儿 task/run；提交后投递失败只能按内部错误返回，
 * run 保持 CREATED（不会被误标 QUEUED）。
 */
@Service
public class TaskService {
    private static final Logger log = LoggerFactory.getLogger(TaskService.class);
    private static final Pattern PROFILE_ID = Pattern.compile("^prof_[A-Za-z0-9_]+$");
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private final AgentTaskRepository taskRepo;
    private final AgentRunRepository runRepo;
    private final AgentCaseRepository caseRepo;
    private final ProfileClient profileClient;
    private final RunScheduler scheduler;
    private final RunCredentials credentials;
    private final RunEventWriter events;
    private final M3Properties properties;
    private final TransactionTemplate tx;

    public TaskService(AgentTaskRepository taskRepo, AgentRunRepository runRepo, AgentCaseRepository caseRepo,
                       ProfileClient profileClient, RunScheduler scheduler, RunCredentials credentials, RunEventWriter events,
                       M3Properties properties, PlatformTransactionManager txManager) {
        this.taskRepo = taskRepo;
        this.runRepo = runRepo;
        this.caseRepo = caseRepo;
        this.profileClient = profileClient;
        this.scheduler = scheduler;
        this.credentials = credentials;
        this.events = events;
        this.properties = properties;
        this.tx = new TransactionTemplate(txManager);
    }

    /**
     * 创建任务并投递 run。
     *
     * @param projectId    已由 M1 成员关系过滤器校验过的项目
     * @param bearerToken  用户 JWT（转发给 M6 查询 Profile）
     * @param userId       JWT subject，落 agent_task.created_by
     * @param req          请求体（允许为 null，由校验统一返 400）
     */
    public M3Dtos.RunTaskResponse create(String projectId, String bearerToken, String userId, M3Dtos.RunTaskRequest req) {
        Validated v = validate(req);
        verifyProfile(projectId, bearerToken, v);

        final RunScheduler.Admission admission;
        try {
            admission = scheduler.reserve();
        } catch (QueueFullException ex) {
            throw new M3ApiException(429, "queue-full",
                    "当前并发任务已满，请稍后重试（容量 " + ex.capacity() + "，队列剩余 " + ex.remaining() + "）")
                    .header("Retry-After", String.valueOf(ex.retryAfterSeconds()))
                    .header("X-RateLimit-Remaining", "0");
        }
        if (admission == null) {
            // reserve() 在容量满或调度器关闭时返回 null（不抛异常），必须在落库前映射为 429。
            throw new M3ApiException(429, "queue-full",
                    "当前并发任务已满，请稍后重试（容量 " + (properties.getMaxConcurrentRuns() + properties.getQueueCapacity()) + "）")
                    .header("Retry-After", "1")
                    .header("X-RateLimit-Remaining", "0");
        }

        final Instant now = Instant.now();
        final String taskId = UUID.randomUUID().toString();
        final String runId = UUID.randomUUID().toString();
        final Instant deadlineAt = now.plusSeconds(v.deadlineSeconds);

        try {
            tx.executeWithoutResult(status -> {
                credentials.put(runId, bearerToken);
                AgentTaskEntity task = new AgentTaskEntity();
                task.setId(taskId);
                task.setProjectId(projectId);
                task.setTitle(v.title);
                task.setGoal(v.goal);
                task.setStartUrl(v.startUrl);
                task.setCaseId(v.caseId);
                task.setProfileId(v.profileId);
                task.setProfileVersion(v.profileVersion);
                task.setSource(v.source.name());
                task.setCurrentRunId(runId);
                task.setCreatedBy(userId);
                task.setCreatedAt(now);
                taskRepo.save(task);

                AgentRunEntity run = new AgentRunEntity();
                run.setId(runId);
                run.setTaskId(taskId);
                run.setProjectId(projectId);
                run.setStatus(RunStatus.CREATED.name());
                run.setControlVersion(0);
                run.setRejectCount(0);
                run.setStepsUsed(0);
                run.setMaxSteps(v.maxSteps);
                run.setBudgetTokens(v.budgetTokens);
                run.setTokensUsed(0);
                run.setInputTokens(0);
                run.setCachedTokens(0);
                run.setOutputTokens(0);
                run.setResultTruncated(false);
                run.setDeadlineAt(deadlineAt);
                run.setCreatedAt(now);
                runRepo.save(run);

                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("taskId", taskId);
                payload.put("maxSteps", v.maxSteps);
                payload.put("budgetTokens", v.budgetTokens);
                payload.put("deadlineAt", deadlineAt.toEpochMilli());
                events.append(runId, RunEventType.RUN_CREATED, Actor.SYSTEM, null, null,
                        null, null, null, null, payload);
            });
        } catch (RuntimeException ex) {
            // 落库失败/回滚：名额必须归还，否则会永久漏桶。
            scheduler.cancelReservation(admission);
            credentials.remove(runId);
            log.warn("m3 run create rolled back runId={}: {}", runId, ex.toString());
            throw ex;
        }

        try {
            if (!scheduler.submitReserved(runId, admission)) {
                // 调度器已关闭：名额已释放，run 停在 CREATED，不能假报 QUEUED。
                credentials.remove(runId);
                log.error("m3 run submit rejected (scheduler shutting down) runId={}", runId);
                throw new M3ApiException(500, "internal", "任务已登记但调度器未能接收，请稍后重试");
            }
        } catch (RuntimeException ex) {
            // 提交后线程池已关闭：名额已由 submitReserved 释放；run 保持 CREATED，不会假报 QUEUED。
            credentials.remove(runId);
            if (ex instanceof M3ApiException) {
                throw ex;
            }
            log.error("m3 run submit failed after commit runId={}: {}", runId, ex.toString());
            throw new M3ApiException(500, "internal", "任务已登记但调度器未能接收，请稍后重试");
        }

        return new M3Dtos.RunTaskResponse(taskId, runId, RunStatus.QUEUED, now.toEpochMilli());
    }

    private void verifyProfile(String projectId, String bearerToken, Validated v) {
        if (v.profileId == null) {
            return;
        }
        final ProfileInfo info;
        try {
            info = profileClient.getProfile(projectId, bearerToken, v.profileId);
        } catch (M3ClientException ex) {
            int status = ex.status();
            if (status == 404 || status == 410) {
                throw new M3ApiException(400, "profile-version-invalid", "Profile 不存在或已删除，请重新选择/验证 Profile");
            }
            if (status == 403) {
                throw new M3ApiException(403, "project-mismatch", "无权访问该 Profile");
            }
            log.warn("m3 profile lookup failed profileId={} status={} code={}", v.profileId, status, ex.code());
            throw new M3ApiException(500, "internal", "Profile 校验服务暂不可用");
        } catch (RuntimeException ex) {
            log.warn("m3 profile lookup error profileId={}: {}", v.profileId, ex.toString());
            throw new M3ApiException(500, "internal", "Profile 校验服务暂不可用");
        }
        boolean versionMatches = info.currentVersion() != null && info.currentVersion().intValue() == v.profileVersion;
        boolean valid = "VALID".equals(info.status());
        if (!versionMatches || !valid) {
            throw new M3ApiException(400, "profile-version-invalid", "Profile 版本不存在或登录态不可用，请重新选择/验证 Profile");
        }
    }

    private Validated validate(M3Dtos.RunTaskRequest req) {
        if (req == null) {
            throw invalid("请求体不能为空");
        }
        String rawGoal = req.goal();
        if (rawGoal == null || rawGoal.isBlank() || rawGoal.length() > 2000) {
            throw invalid("goal 必填，长度 1..2000");
        }
        String goal = rawGoal.trim();
        if (goal.isEmpty()) {
            throw invalid("goal 必填，长度 1..2000");
        }

        String rawUrl = req.startUrl();
        if (rawUrl == null || rawUrl.isBlank() || rawUrl.length() > 2048) {
            throw invalid("startUrl 必填，长度不超过 2048");
        }
        String startUrl = rawUrl.trim();
        try {
            URI uri = new URI(startUrl);
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                    || uri.getHost() == null || uri.getHost().isBlank()) {
                throw invalid("startUrl 必须是 http/https 绝对地址");
            }
        } catch (java.net.URISyntaxException ex) {
            throw invalid("startUrl 不是合法 URI");
        }

        String title;
        String rawTitle = req.title();
        if (rawTitle == null) {
            title = firstCodePoints(goal, 40);
        } else {
            if (rawTitle.length() > 200) {
                throw invalid("title 长度不能超过 200");
            }
            String trimmed = rawTitle.trim();
            title = trimmed.isEmpty() ? firstCodePoints(goal, 40) : trimmed;
        }

        String caseId = req.caseId();
        if (caseId != null) {
            if (caseId.isBlank() || !UUID_PATTERN.matcher(caseId.trim()).matches()) {
                throw invalid("caseId 必须是合法 UUID");
            }
            caseId = caseId.trim();
            if (caseRepo.findByIdAndEnabledTrue(caseId).isEmpty()) {
                throw invalid("caseId 对应的案例不存在或已停用");
            }
        } else {
            caseId = null;
        }

        String profileId = req.profileId();
        Integer profileVersion = req.profileVersion();
        if ((profileId == null) != (profileVersion == null)) {
            throw invalid("profileId 与 profileVersion 必须成对出现");
        }
        if (profileId != null) {
            if (profileId.isBlank() || profileId.length() > 64 || !PROFILE_ID.matcher(profileId).matches()) {
                throw invalid("profileId 格式不合法");
            }
            if (profileVersion < 1) {
                throw invalid("profileVersion 必须 >= 1");
            }
        }

        int maxSteps = req.maxSteps() == null ? properties.getDefaultMaxSteps() : req.maxSteps();
        int deadlineSeconds = req.deadlineSeconds() == null ? properties.getDefaultDeadlineSeconds() : req.deadlineSeconds();
        int budgetTokens = req.budgetTokens() == null ? properties.getDefaultBudgetTokens() : req.budgetTokens();
        if (maxSteps < 1 || maxSteps > 60) {
            throw invalid("maxSteps 取值范围 1..60");
        }
        if (deadlineSeconds < 60 || deadlineSeconds > 3600) {
            throw invalid("deadlineSeconds 取值范围 60..3600");
        }
        if (budgetTokens < 10000 || budgetTokens > 2000000) {
            throw invalid("budgetTokens 取值范围 10000..2000000");
        }

        TaskSource source = req.source() == null ? TaskSource.MANUAL : req.source();

        return new Validated(goal, startUrl, title, caseId, profileId, profileVersion,
                maxSteps, deadlineSeconds, budgetTokens, source);
    }

    private static M3ApiException invalid(String detail) {
        return new M3ApiException(400, "invalid-argument", detail);
    }

    private static String firstCodePoints(String s, int max) {
        if (s.codePointCount(0, s.length()) <= max) {
            return s;
        }
        return s.substring(0, s.offsetByCodePoints(0, max));
    }

    private record Validated(String goal, String startUrl, String title, String caseId,
                             String profileId, Integer profileVersion, int maxSteps,
                             int deadlineSeconds, int budgetTokens, TaskSource source) {
    }
}
