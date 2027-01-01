package com.minibrowser.server.m3.run;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m3.client.SessionClient;
import com.minibrowser.server.m3.client.SnapshotRefInfo;
import com.minibrowser.server.m3.config.M3Properties;
import com.minibrowser.server.m3.entity.*;
import com.minibrowser.server.m3.event.EventPayloads;
import com.minibrowser.server.m3.event.RunEventWriter;
import com.minibrowser.server.m3.model.*;
import com.minibrowser.server.m3.repo.*;
import com.minibrowser.server.m3.support.CredentialRedactor;
import com.minibrowser.server.m3.support.TextUtils;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

// 只有赢得 CAS 的路径写入终态。失败锚点必须与事件一致，驳回后的取消和停会话在提交后执行。
@Component @lombok.RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class RunFinisher {
    public static final List<String> TERMINAL = List.of("SUCCEEDED", "FAILED", "STOPPED");
    public static final List<String> NON_TERMINAL = List.of("CREATED", "QUEUED", "RUNNING", "WAITING_HUMAN", "WAITING_CONFIG", "WAITING_CONFIRM");
    private static final int MAX_ERROR_MESSAGE = 512, MAX_RESULT_CHARS = 4000, RESULT_SUMMARY_CHARS = 120;
    private final AgentRunRepository runRepo;
    private final AgentRunEventRepository eventRepo;
    private final AgentRunArtifactRepository artifactRepo;
    private final RunEventWriter writer;
    private final RunRegistry registry;
    private final SessionClient sessionClient;
    private final RunCredentials credentials;
    private final M3Properties properties;
    private final ObjectMapper mapper = new ObjectMapper();
    // 网络请求在锁外完成。
    String saveScreenshotIfRunning(String runId, int step, SnapshotRefInfo snapshot, boolean duringDecision) {
        synchronized (lockFor(runId)) {
            AgentRunEntity run = runRepo.findById(runId).orElse(null);
            if (run == null || !RunStatus.RUNNING.name().equals(run.getStatus())) return null;
            writer.appendScreenshot(runId, step, snapshot, duringDecision);
            return snapshot.key();
        }
    }
    public boolean finishStop(String runId, String reason, Actor actor) { return stopRun(runId, reason, actor); }
    public boolean stopRun(String runId, String reason, Actor actor) {
        if (runId == null) return false;
        String r = (reason == null || reason.isBlank()) ? "user" : reason.trim().toLowerCase();
        if ("deadline".equals(r)) return finishFailed(runId, RunFailReason.LIMIT_TIME, "任务超过截止时间", null, Actor.SYSTEM, "deadline");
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
            persistFinished(runId, run, now, new Outcome(RunStatus.STOPPED, eventActor, RunFailReason.USER_STOP, errMsg, null, r, null));
            stopSessionBestEffort(run);
            credentials.remove(runId);
            return true;
        }
    }
    public boolean finishSucceeded(String runId, Map<String, Object> result, String summary) {
        if (runId == null) return false;
        synchronized (lockFor(runId)) {
            AgentRunEntity before = runRepo.findById(runId).orElse(null);
            if (before == null) return false;
            Instant now = Instant.now();
            if (runRepo.casSucceedBeforeDeadline(runId, now) == 0) {
                // 另一线程已停止或接管时不能覆盖它的状态。
                AgentRunEntity current = runRepo.findById(runId).orElse(null);
                if (current != null && RunStatus.RUNNING.name().equals(current.getStatus())
                        && current.getDeadlineAt() != null && !Instant.now().isBefore(current.getDeadlineAt())) {
                    stopRun(runId, "deadline", Actor.SYSTEM);
                }
                return false;
            }
            registry.cancel(runId);
            AgentRunEntity run = runRepo.findById(runId).orElse(before);
            String raw;
            try { raw = mapper.writeValueAsString(result == null ? Map.of() : CredentialRedactor.fields(result)); } catch (Exception e) {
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
                try { resultNode = mapper.readTree(resultJson); } catch (Exception ex) { resultNode = null; }
                truncated = true;
            }
            String resultSummary = summary != null && !summary.isBlank()
                    ? TextUtils.redactSecrets(summary) : firstChars(raw, RESULT_SUMMARY_CHARS);
            var success = new Result(resultJson, truncated, resultSummary, resultNode);
            persistFinished(runId, run, now, new Outcome(RunStatus.SUCCEEDED, Actor.AGENT, null, null, null, null, success));
            stopSessionBestEffort(run);
            return true;
        }
    }
    public boolean finishFailed(String runId, RunFailReason reason, String errorMessage) {
        return finishFailed(runId, reason, errorMessage, null);
    }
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
            Integer anchor = FailureSeqRules.anchorsAtFinished(reason) ? null
                    : failureSeqOverride != null ? Integer.valueOf(failureSeqOverride.intValue()) : resolveAnchor(runId, reason);
            String message = errorMessage == null ? null : TextUtils.sanitizeMessage(errorMessage, MAX_ERROR_MESSAGE);
            persistFinished(runId, run, now, new Outcome(RunStatus.FAILED, actor, reason, message, anchor, stopReasonOverride, null));
            stopSessionBestEffort(run);
            // 已在队列中被移除的任务不再经过执行器的 finally。
            if (run.getSessionId() == null) credentials.remove(runId);
            return true;
        }
    }
    // 本地事务回滚时不会取消执行器句柄或停止 M2 会话，afterCommit 回调仍运行在 ControlService 的 lockFor/stateLock 内，且其异常只告警不影响事务结果。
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
            Instant now = Instant.now();
            Integer anchor = eventRepo.findTopByRunIdAndTypeOrderBySeqDesc(runId, RunEventType.CONFIRM_RESOLVED.wire())
                    .map(AgentRunEventEntity::getSeq).orElse(null);
            persistFinished(runId, run, now, new Outcome(RunStatus.FAILED, Actor.HUMAN, RunFailReason.REJECTED_TWICE,
                    "用户连续驳回达到上限", anchor, null, null));
            runTerminalSideEffects(runId, run);
            return true;
        }
    }
    public boolean markWaitingConfig(String runId, String reason) { return markWaitingConfig(runId, null, reason); }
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
            updateRun(runId, e -> { e.setResumeAction("NEW_RUN"); });
            // 有 session 时尝试释放控制锁（失败吞掉 warn，不阻塞）
            String sessionId = run.getSessionId();
            if (sessionId != null && !sessionId.isBlank()) {
                Integer cv = run.getControlVersion();
                try {
                    String token = credentials.get(runId);
                    var info = sessionClient.transferControl(sessionId, run.getProjectId(), token, "HUMAN", "agent_handover", cv == null ? 0 : cv);
                    if (info != null && info.version() != null) updateRun(runId, e -> e.setControlVersion(info.version()));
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
            persistFinished(runId, fresh, now, new Outcome(RunStatus.STOPPED, Actor.SYSTEM, null, null, null, "config", null));
            stopSessionBestEffort(fresh);
            credentials.remove(runId);
            return true;
        }
    }

    private record Result(String json, boolean truncated, String summary, JsonNode node) {}
    private record Outcome(RunStatus status, Actor actor, RunFailReason reason, String message,
                           Integer anchor, String stopReason, Result result) {
        Integer failureSeq(Integer finishedSeq) {
            if (status == RunStatus.SUCCEEDED) return null;
            return anchor == null ? finishedSeq : anchor;
        }
    }
    // 调用者在状态锁内赢得 CAS 后写入。
    private void persistFinished(String runId, AgentRunEntity run, Instant now, Outcome outcome) {
        Long duration = durationOf(run, now);
        long input = nz(run.getInputTokens()), cached = nz(run.getCachedTokens()), output = nz(run.getOutputTokens());
        int steps = run.getStepsUsed() == null ? 0 : run.getStepsUsed();
        String code = outcome.reason == null ? null : outcome.reason.name();
        Result result = outcome.result;
        var finished = writer.appendEntityWithSeq(runId, RunEventType.RUN_FINISHED, outcome.actor, null, null,
                outcome.status, code, outcome.message, null, seq -> EventPayloads.runFinished(
                        outcome.status, outcome.reason, outcome.message, result == null ? null : result.node,
                        steps, duration, input, cached, output, outcome.failureSeq(seq)));
        Integer failureSeq = outcome.status == RunStatus.SUCCEEDED ? null : outcome.failureSeq(finished.getSeq());
        Instant retention = computeRetention(runId, now);
        updateRun(runId, e -> {
            e.setStatus(outcome.status.name());
            e.setErrorCode(code);
            e.setErrorMessage(outcome.message);
            e.setFailureSeq(failureSeq);
            e.setFinishedAt(now);
            e.setDurationMs(duration == null ? null : duration.intValue());
            e.setEvidenceRetentionUntil(retention);
            if (outcome.stopReason != null) e.setStopReason(outcome.stopReason);
            if (result != null) {
                e.setResult(result.json);
                e.setResultTruncated(result.truncated);
                e.setResultSummary(result.summary);
            }
        });
    }

    public Integer resolveAnchor(String runId, RunFailReason reason) {
        if (reason == null) return null;
        try {
            switch (reason) {
                case MODEL_ERROR, MODEL_THROTTLED, MODEL_OUTPUT_INVALID -> {
                    List<AgentRunEventEntity> events = eventRepo.findByRunIdOrderBySeqAsc(runId);
                    Integer lastFailedAction = null, pendingAction = null;
                    for (AgentRunEventEntity ev : events) {
                        String type = ev.getType();
                        if (RunEventType.AGENT_ACTION.wire().equals(type)) {
                            pendingAction = ev.getSeq();
                        } else if (RunEventType.AGENT_OBSERVE.wire().equals(type)) {
                            boolean failedObserve = ev.getErrorCode() != null && !ev.getErrorCode().isBlank();
                            if (failedObserve) lastFailedAction = pendingAction != null ? pendingAction : ev.getSeq();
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
                default -> { return null; }
            }
        } catch (RuntimeException e) {
            log.warn("m3 resolve failure anchor failed runId={} reason={}: {}", runId, reason, e.toString());
            return null;
        }
    }
    Instant computeRetention(String runId, Instant finishedAt) {
        int days = 30;
        try { if (properties != null) days = properties.getEvidenceRetentionDays(); } catch (RuntimeException ignored) {}
        Instant base = finishedAt.plus(Math.max(0, days), ChronoUnit.DAYS);
        Instant max = base;
        try {
            if (artifactRepo != null) {
                List<AgentRunArtifactEntity> artifacts = artifactRepo.findByRunIdAndIsEvidenceTrueOrderBySeqAsc(runId);
                if (artifacts != null) {
                    for (AgentRunArtifactEntity a : artifacts) {
                        if (a != null && a.getRetentionUntil() != null && a.getRetentionUntil().isAfter(max)) max = a.getRetentionUntil();
                    }
                }
            }
        } catch (RuntimeException e) {
            log.warn("m3 computeRetention artifacts lookup failed runId={}: {}", runId, e.toString());
        }
        return max;
    }
    // 更新 run 行（乐观锁冲突时重读重试 ≤3 次）。
    AgentRunEntity updateRun(String runId, java.util.function.Consumer<AgentRunEntity> mutator) {
        RuntimeException last = null;
        for (int attempt = 0; attempt < 4; attempt++) {
            AgentRunEntity e = runRepo.findById(runId).orElse(null);
            if (e == null) return null;
            mutator.accept(e);
            try { return runRepo.saveAndFlush(e); } catch (RuntimeException ex) {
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
                    || t instanceof org.hibernate.StaleStateException) { return true; }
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
    private static long nz(Integer v) { return v == null ? 0L : v; }
    private static String firstChars(String s, int n) {
        if (s == null) return null;
        return s.length() <= n ? s : s.substring(0, n);
    }
    private Object lockFor(String runId) { return registry.stateLock(runId); }
    private void runTerminalSideEffects(String runId, AgentRunEntity run) {
        AtomicBoolean executed = new AtomicBoolean(false);
        Runnable effects = () -> {
            if (!executed.compareAndSet(false, true)) return;
            try { registry.cancel(runId); } catch (RuntimeException ex) {
                log.warn("m3 terminal side effect cancel failed runId={}: {}", runId, ex.toString());
            }
            try { stopSessionBestEffort(run); } catch (RuntimeException ex) {
                log.warn("m3 terminal side effect stopSession failed runId={}: {}", runId, ex.toString());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    try { effects.run(); } catch (Throwable ex) {
                        // afterCommit 阶段事务已提交，任何异常都不能再外抛，避免调用方误判为事务失败而重试。
                        log.warn("m3 terminal side effects after commit failed runId={}: {}", runId, ex.toString());
                    }
                }
            });
        } else { effects.run(); }
    }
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
