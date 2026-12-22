package com.minibrowser.server.m3.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m3.client.SessionClient;
import com.minibrowser.server.m3.client.SnapshotRefInfo;
import com.minibrowser.server.m3.config.M3Properties;
import com.minibrowser.server.m3.entity.AgentRunArtifactEntity;
import com.minibrowser.server.m3.entity.AgentRunEntity;
import com.minibrowser.server.m3.entity.AgentRunEventEntity;
import com.minibrowser.server.m3.event.EventPayloads;
import com.minibrowser.server.m3.event.RunEventWriter;
import com.minibrowser.server.m3.model.Actor;
import com.minibrowser.server.m3.model.RunEventType;
import com.minibrowser.server.m3.model.RunFailReason;
import com.minibrowser.server.m3.model.RunStatus;
import com.minibrowser.server.m3.repo.AgentRunArtifactRepository;
import com.minibrowser.server.m3.repo.AgentRunEventRepository;
import com.minibrowser.server.m3.repo.AgentRunRepository;
import com.minibrowser.server.m3.support.TextUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 集中终态收尾：写 run.finished（唯一最后事件）、failure_seq、evidence_retention_until、result、duration、tokens，
 * 触发 M2 stopSession（best-effort）并取消/唤醒运行循环。给 RunExecutor、ControlService/API、DeadlineScanner 共用。
 *
 * <p>并发仲裁：
 * <ul>
 *   <li>普通成功/失败：调用方不要预先改状态；本类用 casStatus(非终态→SUCCEEDED/FAILED) 或 casStop 抢占，只有一个赢家写 run.finished。</li>
 *   <li>拒绝满 2 次：ControlService 先 casConfirmReject(→FAILED) 并写 confirm.resolved，再调 {@link #finishRejectedTwice(String)}；
 *       它也兼容 run 仍为 WAITING_CONFIRM 的情况（自行 casConfirmReject）。</li>
 * </ul>
 */
@Component
public class RunFinisher {

    private static final Logger log = LoggerFactory.getLogger(RunFinisher.class);

    /** 终态集合（字符串形式，对应 DB status 列）。 */
    public static final List<String> TERMINAL = List.of("SUCCEEDED", "FAILED", "STOPPED");
    /** 非终态集合。 */
    public static final List<String> NON_TERMINAL = List.of("CREATED", "QUEUED", "RUNNING", "WAITING_HUMAN", "WAITING_CONFIG", "WAITING_CONFIRM");

    private static final int MAX_ERROR_MESSAGE = 512;
    private static final int MAX_RESULT_CHARS = 4000;
    private static final int RESULT_SUMMARY_CHARS = 120;

    private final AgentRunRepository runRepo;
    private final AgentRunEventRepository eventRepo;
    private final AgentRunArtifactRepository artifactRepo;
    private final RunEventWriter writer;
    private final RunRegistry registry;
    private final SessionClient sessionClient;
    private final RunCredentials credentials;
    private final M3Properties properties;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

    public RunFinisher(AgentRunRepository runRepo, AgentRunEventRepository eventRepo,
                       AgentRunArtifactRepository artifactRepo, RunEventWriter writer, RunRegistry registry,
                       SessionClient sessionClient, RunCredentials credentials, M3Properties properties) {
        this.runRepo = runRepo;
        this.eventRepo = eventRepo;
        this.artifactRepo = artifactRepo;
        this.writer = writer;
        this.registry = registry;
        this.sessionClient = sessionClient;
        this.credentials = credentials;
        this.properties = properties;
    }

    /** 网络请求在锁外完成。若等待快照期间已经停机或转人工，丢弃迟到的帧。 */
    String saveScreenshotIfRunning(String runId, int step, SnapshotRefInfo snapshot) {
        synchronized (lockFor(runId)) {
            AgentRunEntity run = runRepo.findById(runId).orElse(null);
            if (run == null || !RunStatus.RUNNING.name().equals(run.getStatus())) return null;
            writer.appendScreenshot(runId, step, snapshot);
            return snapshot.key();
        }
    }

    // ------------------------------------------------------------------ stop

    /** finishStop 与 stopRun 同义：POST /stop 或 DeadlineScanner 的收口入口。 */
    public boolean finishStop(String runId, String reason, Actor actor) {
        return stopRun(runId, reason, actor);
    }

    /**
     * 停止 run。
     * <ul>
     *   <li>reason = "deadline" → 终态 FAILED / LIMIT_TIME（actor=SYSTEM），failure_seq = run.finished 自身 seq；</li>
     *   <li>其它（user / system / null→user）→ 终态 STOPPED / USER_STOP，stop_reason=reason，failure_seq = run.finished 自身 seq。</li>
     * </ul>
     *
     * @return true=本次调用完成终态收尾；false=run 不存在或已终态
     */
    public boolean stopRun(String runId, String reason, Actor actor) {
        if (runId == null) return false;
        String r = (reason == null || reason.isBlank()) ? "user" : reason.trim().toLowerCase();
        if ("deadline".equals(r)) {
            return finishFailed(runId, RunFailReason.LIMIT_TIME, "任务超过截止时间", null, Actor.SYSTEM, "deadline");
        }
        synchronized (lockFor(runId)) {
            AgentRunEntity before = runRepo.findById(runId).orElse(null);
            if (before == null) return false;
            int updated = runRepo.casStop(runId, r);
            if (updated == 0) return false;
            registry.cancel(runId);
            AgentRunEntity run = runRepo.findById(runId).orElse(before);
            Instant now = Instant.now();
            Actor eventActor = actor != null ? actor : ("user".equals(r) ? Actor.HUMAN : Actor.SYSTEM);
            String errMsg = "user".equals(r) ? "任务被用户停止" : ("system".equals(r) ? "任务被系统停止" : "任务被停止（" + r + "）");
            long in = nz(run.getInputTokens());
            long cached = nz(run.getCachedTokens());
            long out = nz(run.getOutputTokens());
            int steps = run.getStepsUsed() == null ? 0 : run.getStepsUsed();
            Long durationMs = durationOf(run, now);
            AgentRunEventEntity finished = writer.appendEntityWithSeq(runId, RunEventType.RUN_FINISHED, eventActor,
                    null, null, RunStatus.STOPPED, RunFailReason.USER_STOP.name(), errMsg, null,
                    seq -> EventPayloads.runFinished(RunStatus.STOPPED, RunFailReason.USER_STOP, errMsg, null, steps,
                            durationMs, in, cached, out, seq));
            int failureSeq = finished.getSeq();
            Instant retention = computeRetention(runId, now);
            updateRun(runId, e -> {
                e.setStatus(RunStatus.STOPPED.name());
                e.setErrorCode(RunFailReason.USER_STOP.name());
                e.setErrorMessage(errMsg);
                e.setFailureSeq(failureSeq);
                e.setFinishedAt(now);
                e.setDurationMs(durationMs == null ? null : durationMs.intValue());
                e.setEvidenceRetentionUntil(retention);
                e.setStopReason(r);
            });
            stopSessionBestEffort(run);
            credentials.remove(runId);
            return true;
        }
    }

    // ------------------------------------------------------------------ success

    /**
     * 成功终态：CAS 非终态→SUCCEEDED；result JSON 截断 ≤4000（result_truncated 标记 + result_summary 取原 JSON 前 120 字）；
     * 写 run.finished(SUCCEEDED, errorCode=null, failureSeq=null)。
     */
    public boolean finishSucceeded(String runId, Map<String, Object> result, String summary) {
        if (runId == null) return false;
        synchronized (lockFor(runId)) {
            AgentRunEntity before = runRepo.findById(runId).orElse(null);
            if (before == null) return false;
            int updated = runRepo.casStatus(runId, NON_TERMINAL, RunStatus.SUCCEEDED.name());
            if (updated == 0) return false;
            registry.cancel(runId);
            AgentRunEntity run = runRepo.findById(runId).orElse(before);
            Instant now = Instant.now();

            String raw;
            try {
                raw = mapper.writeValueAsString(result == null ? Map.of() : result);
            } catch (Exception e) {
                raw = "{}";
            }
            boolean truncated = raw.length() > MAX_RESULT_CHARS;
            String resultJson;
            JsonNode resultNode;
            try {
                resultJson = truncated ? TextUtils.truncateJson(mapper, raw, MAX_RESULT_CHARS) : raw;
                resultNode = mapper.readTree(resultJson);
            } catch (Exception e) {
                resultJson = "{\"truncated\":true,\"originalLength\":" + raw.length() + "}";
                try {
                    resultNode = mapper.readTree(resultJson);
                } catch (Exception ex) {
                    resultNode = null;
                }
                truncated = true;
            }
            String resultSummary = summary != null && !summary.isBlank() ? summary : firstChars(raw, RESULT_SUMMARY_CHARS);

            long in = nz(run.getInputTokens());
            long cached = nz(run.getCachedTokens());
            long out = nz(run.getOutputTokens());
            int steps = run.getStepsUsed() == null ? 0 : run.getStepsUsed();
            Long durationMs = durationOf(run, now);
            final String finalResultJson = resultJson;
            final boolean finalTruncated = truncated;
            final String finalSummary = resultSummary;
            final JsonNode finalResultNode = resultNode;
            AgentRunEventEntity finished = writer.appendEntityWithSeq(runId, RunEventType.RUN_FINISHED, Actor.AGENT,
                    null, null, RunStatus.SUCCEEDED, null, null, null,
                    seq -> EventPayloads.runFinished(RunStatus.SUCCEEDED, null, null, finalResultNode, steps, durationMs,
                            in, cached, out, null));
            Instant retention = computeRetention(runId, now);
            updateRun(runId, e -> {
                e.setStatus(RunStatus.SUCCEEDED.name());
                e.setResult(finalResultJson);
                e.setResultTruncated(finalTruncated);
                e.setResultSummary(finalSummary);
                e.setErrorCode(null);
                e.setErrorMessage(null);
                e.setFailureSeq(null);
                e.setFinishedAt(now);
                e.setDurationMs(durationMs == null ? null : durationMs.intValue());
                e.setEvidenceRetentionUntil(retention);
            });
            stopSessionBestEffort(run);
            return true;
        }
    }

    // ------------------------------------------------------------------ failure

    /** 失败终态（failure_seq 按规则自动计算；MODEL_* 无可用 agent.action 锚点时退回 run.finished 自身）。 */
    public boolean finishFailed(String runId, RunFailReason reason, String errorMessage) {
        return finishFailed(runId, reason, errorMessage, null);
    }

    /**
     * 失败终态，可显式指定 failure_seq（如 RunExecutor 传入本轮跟踪到的最后失败 agent.action seq）。
     *
     * @param failureSeqOverride null=按 {@link FailureSeqRules} 自动从事件表解析
     */
    public boolean finishFailed(String runId, RunFailReason reason, String errorMessage, Long failureSeqOverride) {
        RunFailReason r = reason == null ? RunFailReason.INTERNAL : reason;
        Actor actor = r == RunFailReason.LIMIT_TIME ? Actor.SYSTEM : (r == RunFailReason.REJECTED_TWICE ? Actor.HUMAN : Actor.AGENT);
        return finishFailed(runId, r, errorMessage, failureSeqOverride, actor, null);
    }

    private boolean finishFailed(String runId, RunFailReason reason, String errorMessage, Long failureSeqOverride,
                                 Actor actor, String stopReasonOverride) {
        if (runId == null) return false;
        synchronized (lockFor(runId)) {
            AgentRunEntity before = runRepo.findById(runId).orElse(null);
            if (before == null) return false;
            int updated = runRepo.casStatus(runId, NON_TERMINAL, RunStatus.FAILED.name());
            if (updated == 0) return false;
            registry.cancel(runId);
            AgentRunEntity run = runRepo.findById(runId).orElse(before);
            Instant now = Instant.now();

            boolean anchoredAtFinished = FailureSeqRules.anchorsAtFinished(reason);
            Integer anchor = null;
            if (!anchoredAtFinished) {
                if (failureSeqOverride != null) {
                    anchor = failureSeqOverride.intValue();
                } else {
                    anchor = resolveAnchor(runId, reason);
                }
            }
            final Integer fixedAnchor = anchor;
            final String errMsg = errorMessage == null ? null : TextUtils.sanitizeMessage(errorMessage, MAX_ERROR_MESSAGE);
            long in = nz(run.getInputTokens());
            long cached = nz(run.getCachedTokens());
            long out = nz(run.getOutputTokens());
            int steps = run.getStepsUsed() == null ? 0 : run.getStepsUsed();
            Long durationMs = durationOf(run, now);
            AgentRunEventEntity finished = writer.appendEntityWithSeq(runId, RunEventType.RUN_FINISHED, actor,
                    null, null, RunStatus.FAILED, reason.name(), errMsg, null,
                    seq -> {
                        Integer fs = fixedAnchor != null ? fixedAnchor : seq;
                        return EventPayloads.runFinished(RunStatus.FAILED, reason, errMsg, null, steps, durationMs,
                                in, cached, out, fs);
                    });
            Integer failureSeq = fixedAnchor != null ? fixedAnchor : finished.getSeq();
            Instant retention = computeRetention(runId, now);
            updateRun(runId, e -> {
                e.setStatus(RunStatus.FAILED.name());
                e.setErrorCode(reason.name());
                e.setErrorMessage(errMsg);
                e.setFailureSeq(failureSeq);
                e.setFinishedAt(now);
                e.setDurationMs(durationMs == null ? null : durationMs.intValue());
                e.setEvidenceRetentionUntil(retention);
                if (stopReasonOverride != null) e.setStopReason(stopReasonOverride);
            });
            stopSessionBestEffort(run);
            return true;
        }
    }

    /**
     * 拒绝满 {@code app.m3.max-rejects}（默认 2）次后的终态收尾：FAILED / REJECTED_TWICE。
     *
     * <p>调用约定（ControlService）：先 casConfirmReject(runId, "FAILED", expectedVersion, newVersion) 让 reject_count+1 且 status=FAILED，
     * 再写 confirm.resolved(decision="reject", note, rejectCount) 事件，最后调用本方法。本方法：
     * <ul>
     *   <li>若 run 已是 FAILED 且尚无 run.finished → 认领并写 run.finished(FAILED, REJECTED_TWICE)，failure_seq=最后一个 confirm.resolved 的 seq（无则 finished 自身）；</li>
     *   <li>若 run 仍是 WAITING_CONFIRM → 自行 casConfirmReject(→FAILED, version+1)（reject_count 再 +1）后同上；</li>
     *   <li>若 run 已终态且已有 run.finished、或被其它终态抢先 → 返回 false，不写第二条 finished。</li>
     * </ul>
     * 不修改 reject_count（除自行 casConfirmReject 的分支外）、不写 confirm.resolved（由 ControlService 写）、不写 run.finished 之外的任何事件。
     */
    public boolean finishRejectedTwice(String runId) {
        if (runId == null) return false;
        synchronized (lockFor(runId)) {
            AgentRunEntity run = runRepo.findById(runId).orElse(null);
            if (run == null) return false;
            boolean alreadyFinished = eventRepo.findTopByRunIdAndTypeOrderBySeqDesc(runId, RunEventType.RUN_FINISHED.wire()).isPresent();
            if (alreadyFinished) return false;
            String status = run.getStatus();
            if (RunStatus.WAITING_CONFIRM.name().equals(status)) {
                int cv = run.getControlVersion() == null ? 0 : run.getControlVersion();
                int n = runRepo.casConfirmReject(runId, RunStatus.FAILED.name(), cv, cv + 1);
                if (n == 0) return false;
                run = runRepo.findById(runId).orElse(run);
            } else if (!RunStatus.FAILED.name().equals(status)) {
                // 其它非终态直接抢占；已是终态（非 FAILED 或已 finished）不处理
                if (TERMINAL.contains(status)) return false;
                int n = runRepo.casStatus(runId, NON_TERMINAL, RunStatus.FAILED.name());
                if (n == 0) return false;
                run = runRepo.findById(runId).orElse(run);
            }
            registry.cancel(runId);
            Instant now = Instant.now();
            AgentRunEventEntity lastResolved = eventRepo.findTopByRunIdAndTypeOrderBySeqDesc(runId, RunEventType.CONFIRM_RESOLVED.wire()).orElse(null);
            Integer anchor = lastResolved != null && lastResolved.getSeq() != null ? lastResolved.getSeq() : null;
            final String errMsg = "用户连续驳回达到上限";
            final Integer fixedAnchor = anchor;
            long in = nz(run.getInputTokens());
            long cached = nz(run.getCachedTokens());
            long out = nz(run.getOutputTokens());
            int steps = run.getStepsUsed() == null ? 0 : run.getStepsUsed();
            Long durationMs = durationOf(run, now);
            AgentRunEventEntity finished = writer.appendEntityWithSeq(runId, RunEventType.RUN_FINISHED, Actor.HUMAN,
                    null, null, RunStatus.FAILED, RunFailReason.REJECTED_TWICE.name(), errMsg, null,
                    seq -> EventPayloads.runFinished(RunStatus.FAILED, RunFailReason.REJECTED_TWICE, errMsg, null, steps,
                            durationMs, in, cached, out, fixedAnchor != null ? fixedAnchor : seq));
            Integer failureSeq = fixedAnchor != null ? fixedAnchor : finished.getSeq();
            Instant retention = computeRetention(runId, now);
            updateRun(runId, e -> {
                e.setStatus(RunStatus.FAILED.name());
                e.setErrorCode(RunFailReason.REJECTED_TWICE.name());
                e.setErrorMessage(errMsg);
                e.setFailureSeq(failureSeq);
                e.setFinishedAt(now);
                e.setDurationMs(durationMs == null ? null : durationMs.intValue());
                e.setEvidenceRetentionUntil(retention);
            });
            stopSessionBestEffort(run);
            return true;
        }
    }

    // ------------------------------------------------------------------ waiting-config

    /** markWaitingConfig(runId, reason)：reason 为 C5 kebab 错误码（如 profile-login-required / profile-version-conflict / profile-not-verified）。 */
    public boolean markWaitingConfig(String runId, String reason) {
        return markWaitingConfig(runId, null, reason);
    }

    /**
     * 进入 WAITING_CONFIG 流程（只应在 run 仍为 RUNNING 或 QUEUED 且调用方已确认需要用户重选 Profile 时调用）：
     * <ol>
     *   <li>CAS 非终态→WAITING_CONFIG（已 STOPPED/终态则返回 false 不改任何东西）；</li>
     *   <li>写 run.waiting_config 事件（actor SYSTEM，errorCode=reason，payload {profileVersion, reason}），run.resume_action="NEW_RUN"；</li>
     *   <li>若已有 session：best-effort transferControl(HUMAN, "agent_handover", expectedVersion=当前镜像)；</li>
     *   <li>按 lead 运行时约定自动收口：casStop(runId, "config") → 写 run.finished(status STOPPED, errorCode=null, failureSeq=finished 自身 seq)，
     *       设置 stop_reason="config"、finished_at、duration_ms、evidence_retention_until；</li>
     *   <li>best-effort stopSession 并取消运行循环。</li>
     * </ol>
     * 注意：遗留设计文档 05（行 45/200）描述 WAITING_CONFIG 不写 run.finished、由 stop/deadline 收口；本实现按 lead 最新运行时约定自动收口，
     * 已在交付说明中标注该差异。
     */
    public boolean markWaitingConfig(String runId, Integer requestedProfileVersion, String reason) {
        if (runId == null) return false;
        synchronized (lockFor(runId)) {
            AgentRunEntity before = runRepo.findById(runId).orElse(null);
            if (before == null) return false;
            int updated = runRepo.casStatus(runId, NON_TERMINAL, RunStatus.WAITING_CONFIG.name());
            if (updated == 0) return false;
            registry.cancel(runId);
            AgentRunEntity run = runRepo.findById(runId).orElse(before);
            String reasonCode = (reason == null || reason.isBlank()) ? "profile-login-required" : TextUtils.truncate(reason.trim(), 32);
            final Integer profileVersion = requestedProfileVersion;
            writer.append(runId, RunEventType.RUN_WAITING_CONFIG, Actor.SYSTEM, null, null, RunStatus.WAITING_CONFIG,
                    reasonCode, null, null, EventPayloads.waitingConfig(profileVersion, reasonCode));
            updateRun(runId, e -> {
                e.setResumeAction("NEW_RUN");
            });

            // 有 session 时尝试释放控制锁（失败吞掉 warn，不阻塞）
            String sessionId = run.getSessionId();
            if (sessionId != null && !sessionId.isBlank()) {
                Integer cv = run.getControlVersion();
                try {
                    String token = credentials.get(runId);
                    var info = sessionClient.transferControl(sessionId, run.getProjectId(), token, "HUMAN", "agent_handover", cv == null ? 0 : cv);
                    if (info != null && info.version() != null) {
                        updateRun(runId, e -> e.setControlVersion(info.version()));
                    }
                } catch (Exception ex) {
                    log.warn("m3 markWaitingConfig transferControl failed runId={} sessionId={}: {}", runId, sessionId, ex.toString());
                }
            }

            // 自动收口为 STOPPED / stop_reason=config
            int stopped = runRepo.casStop(runId, "config");
            if (stopped == 0) {
                // 并发 stop/deadline 已收口：不写第二条 finished
                return true;
            }
            AgentRunEntity fresh = runRepo.findById(runId).orElse(run);
            Instant now = Instant.now();
            long in = nz(fresh.getInputTokens());
            long cached = nz(fresh.getCachedTokens());
            long out = nz(fresh.getOutputTokens());
            int steps = fresh.getStepsUsed() == null ? 0 : fresh.getStepsUsed();
            Long durationMs = durationOf(fresh, now);
            AgentRunEventEntity finished = writer.appendEntityWithSeq(runId, RunEventType.RUN_FINISHED, Actor.SYSTEM,
                    null, null, RunStatus.STOPPED, null, null, null,
                    seq -> EventPayloads.runFinished(RunStatus.STOPPED, null, null, null, steps, durationMs, in, cached, out, seq));
            Integer failureSeq = finished.getSeq();
            Instant retention = computeRetention(runId, now);
            updateRun(runId, e -> {
                e.setStatus(RunStatus.STOPPED.name());
                e.setStopReason("config");
                e.setErrorCode(null);
                e.setErrorMessage(null);
                e.setFailureSeq(failureSeq);
                e.setFinishedAt(now);
                e.setDurationMs(durationMs == null ? null : durationMs.intValue());
                e.setEvidenceRetentionUntil(retention);
            });
            stopSessionBestEffort(fresh);
            credentials.remove(runId);
            return true;
        }
    }

    // ------------------------------------------------------------------ helpers

    /**
     * 按 {@link FailureSeqRules} 从事件表解析锚点 seq（仅用于非"finished 自身"类原因）；无匹配返回 null。
     * MODEL_*：最后一个"失败动作"对应的 agent.action（agent.observe 带 errorCode 视为其前一条 agent.action 失败）。
     */
    public Integer resolveAnchor(String runId, RunFailReason reason) {
        if (reason == null) return null;
        try {
            switch (reason) {
                case MODEL_ERROR, MODEL_THROTTLED, MODEL_OUTPUT_INVALID -> {
                    List<AgentRunEventEntity> events = eventRepo.findByRunIdOrderBySeqAsc(runId);
                    Integer lastFailedAction = null;
                    Integer pendingAction = null;
                    for (AgentRunEventEntity ev : events) {
                        String type = ev.getType();
                        if (RunEventType.AGENT_ACTION.wire().equals(type)) {
                            pendingAction = ev.getSeq();
                        } else if (RunEventType.AGENT_OBSERVE.wire().equals(type)) {
                            boolean failedObserve = ev.getErrorCode() != null && !ev.getErrorCode().isBlank();
                            if (failedObserve) {
                                lastFailedAction = pendingAction != null ? pendingAction : ev.getSeq();
                            }
                            pendingAction = null;
                        }
                    }
                    return lastFailedAction;
                }
                case SESSION_LOST -> {
                    return eventRepo.findTopByRunIdAndTypeOrderBySeqDesc(runId, RunEventType.AGENT_OBSERVE.wire())
                            .map(AgentRunEventEntity::getSeq).orElse(null);
                }
                case REJECTED_TWICE -> {
                    return eventRepo.findTopByRunIdAndTypeOrderBySeqDesc(runId, RunEventType.CONFIRM_RESOLVED.wire())
                            .map(AgentRunEventEntity::getSeq).orElse(null);
                }
                case LOGIN_REQUIRED -> {
                    return eventRepo.findTopByRunIdAndTypeOrderBySeqDesc(runId, RunEventType.RUN_WAITING_CONFIG.wire())
                            .map(AgentRunEventEntity::getSeq).orElse(null);
                }
                default -> {
                    return null;
                }
            }
        } catch (RuntimeException e) {
            log.warn("m3 resolve failure anchor failed runId={} reason={}: {}", runId, reason, e.toString());
            return null;
        }
    }

    /** evidence_retention_until = max(finishedAt + evidenceRetentionDays, 该 run 所有 artifact.retention_until 的最大值)。 */
    Instant computeRetention(String runId, Instant finishedAt) {
        int days = 30;
        try {
            if (properties != null) days = properties.getEvidenceRetentionDays();
        } catch (RuntimeException ignored) {
        }
        Instant base = finishedAt.plus(Math.max(0, days), ChronoUnit.DAYS);
        Instant max = base;
        try {
            if (artifactRepo != null) {
                List<AgentRunArtifactEntity> artifacts = artifactRepo.findByRunIdAndIsEvidenceTrueOrderBySeqAsc(runId);
                if (artifacts != null) {
                    for (AgentRunArtifactEntity a : artifacts) {
                        if (a != null && a.getRetentionUntil() != null && a.getRetentionUntil().isAfter(max)) {
                            max = a.getRetentionUntil();
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            log.warn("m3 computeRetention artifacts lookup failed runId={}: {}", runId, e.toString());
        }
        return max;
    }

    /** 更新 run 行（乐观锁冲突时重读重试 ≤3 次）。 */
    AgentRunEntity updateRun(String runId, java.util.function.Consumer<AgentRunEntity> mutator) {
        RuntimeException last = null;
        for (int attempt = 0; attempt < 4; attempt++) {
            AgentRunEntity e = runRepo.findById(runId).orElse(null);
            if (e == null) return null;
            mutator.accept(e);
            try {
                return runRepo.saveAndFlush(e);
            } catch (RuntimeException ex) {
                last = ex;
                if (!isOptimistic(ex)) throw ex;
                log.debug("m3 updateRun optimistic conflict runId={} attempt={}", runId, attempt);
            }
        }
        throw last != null ? last : new IllegalStateException("updateRun failed");
    }

    private static boolean isOptimistic(Throwable ex) {
        Throwable t = ex;
        int depth = 0;
        while (t != null && depth++ < 6) {
            if (t instanceof OptimisticLockingFailureException || t instanceof jakarta.persistence.OptimisticLockException
                    || t instanceof org.hibernate.StaleStateException) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    private Long durationOf(AgentRunEntity run, Instant finishedAt) {
        Instant started = run.getStartedAt();
        if (started == null) return null;
        long ms = Duration.between(started, finishedAt).toMillis();
        return Math.max(0L, ms);
    }

    private static long nz(Integer v) {
        return v == null ? 0L : v;
    }

    private static String firstChars(String s, int n) {
        if (s == null) return null;
        return s.length() <= n ? s : s.substring(0, n);
    }

    private Object lockFor(String runId) {
        return locks.computeIfAbsent(runId, k -> new Object());
    }

    /** M2 stopSession best-effort：404/409 吞掉，其它只 warn；永不抛。 */
    private void stopSessionBestEffort(AgentRunEntity run) {
        if (run == null || sessionClient == null) return;
        String sessionId = run.getSessionId();
        if (sessionId == null || sessionId.isBlank()) return;
        String runId = run.getId();
        try {
            String token = credentials == null ? null : credentials.get(runId);
            sessionClient.stopSession(sessionId, run.getProjectId(), token);
        } catch (Exception ex) {
            String msg = ex.getMessage();
            boolean expected = false;
            if (ex instanceof com.minibrowser.server.m3.client.M3ClientException ce) {
                expected = ce.getStatus() == 404 || ce.getStatus() == 409;
            }
            if (expected) {
                log.debug("m3 stopSession already stopped/gone runId={} sessionId={}", runId, sessionId);
            } else {
                log.warn("m3 stopSession failed runId={} sessionId={}: {}", runId, sessionId, ex.toString());
            }
        }
    }
}
