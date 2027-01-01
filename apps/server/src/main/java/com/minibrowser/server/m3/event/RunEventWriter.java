package com.minibrowser.server.m3.event;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m3.client.SnapshotRefInfo;
import com.minibrowser.server.m3.entity.AgentRunArtifactEntity;
import com.minibrowser.server.m3.entity.AgentRunEventEntity;
import com.minibrowser.server.m3.model.*;
import com.minibrowser.server.m3.repo.AgentRunArtifactRepository;
import com.minibrowser.server.m3.repo.AgentRunEventRepository;
import com.minibrowser.server.m3.support.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.SQLException;
import java.util.Map;
import java.util.function.IntFunction;

// 同一 run 的事件按 seq 串行写入。引用自身的 failureSeq 在分配序号后生成。
@Component @lombok.extern.slf4j.Slf4j
public class RunEventWriter {
    public static final int MAX_PAYLOAD_CHARS = 4000, MAX_ACTION_CHARS = 4000, MAX_ERROR_MESSAGE_CHARS = 512;
    public static final int MAX_SCREENSHOT_KEY_CHARS = 512, MAX_ERROR_CODE_CHARS = 32;
    private static final int MAX_SEQ_RETRIES = 3;
    private final AgentRunEventRepository repo;
    private final AgentRunArtifactRepository artifacts;
    private final TransactionTemplate transaction;
    private final ObjectMapper mapper;
    // runId -> 锁对象（单写者/并发保护）。
    private final RunLocks locks = new RunLocks();
    public RunEventWriter(AgentRunEventRepository repo, ObjectMapper mapper,
                          AgentRunArtifactRepository artifacts, PlatformTransactionManager transactions) {
        this.repo = repo;
        this.mapper = mapper;
        this.artifacts = artifacts;
        this.transaction = new TransactionTemplate(transactions);
    }
    // M2 的临时观测帧和短期签名地址都不能当作回放证据。
    public void appendScreenshot(String runId, int step, SnapshotRefInfo snapshot, boolean duringDecision) {
        String key = snapshot.key();
        if (key == null || !key.startsWith("snap-") || key.length() > MAX_SCREENSHOT_KEY_CHARS
                || key.contains("/") || key.contains("\\") || snapshot.capturedAt() <= 0) {
            throw new IllegalArgumentException("invalid permanent snapshot");
        }
        synchronized (locks.forRun(runId)) {
            transaction.executeWithoutResult(tx -> {
                int seq = append(runId, RunEventType.ARTIFACT_SCREENSHOT, Actor.AGENT, step,
                        null, null, null, null, key, duringDecision ? Map.of("captureReason", "decision") : Map.of());
                AgentRunArtifactEntity frame = new AgentRunArtifactEntity();
                frame.setRunId(runId);
                frame.setSeq(seq);
                frame.setStep(step);
                frame.setArtifactKey(key);
                frame.setKind(ArtifactKind.SCREENSHOT.name());
                frame.setFileName("step-" + step + "-" + seq + ".jpg");
                frame.setMimeType("image/jpeg");
                // 2026-12-29 起 M2 的 SnapshotRef 带可空增量字段（sizeBytes/width/height）。
                frame.setSizeBytes(snapshot.sizeBytes() == null ? 0L : snapshot.sizeBytes());
                frame.setWidth(snapshot.width());
                frame.setHeight(snapshot.height());
                frame.setContentPath("/api/runs/" + runId + "/artifacts/content?seq=" + seq);
                frame.setTsUtcMs(snapshot.capturedAt());
                frame.setIsEvidence(true);
                frame.setRetentionUntil(null);
                artifacts.saveAndFlush(frame);
            });
        }
    }
    public int append(String runId, RunEventType type, Actor actor, Integer step, String action, RunStatus status,
                      String errorCode, String errorMessage, String screenshotKey, Map<String, Object> payload) {
        return appendEntity(runId, type, actor, step, action, status, errorCode, errorMessage, screenshotKey, payload).getSeq();
    }
    public AgentRunEventEntity appendEntity(String runId, RunEventType type, Actor actor, Integer step, String action,
                                            RunStatus status, String errorCode, String errorMessage, String screenshotKey,
                                            Map<String, Object> payload) {
        return appendInternal(runId, type, actor, step, action, status, errorCode, errorMessage, screenshotKey,
                payload == null ? null : seq -> payload);
    }
    public AgentRunEventEntity appendEntityWithSeq(String runId, RunEventType type, Actor actor, Integer step,
                                                   String action, RunStatus status, String errorCode, String errorMessage,
                                                   String screenshotKey, IntFunction<Map<String, Object>> payloadFactory) {
        return appendInternal(runId, type, actor, step, action, status, errorCode, errorMessage, screenshotKey, payloadFactory);
    }
    public int appendWithSeq(String runId, RunEventType type, Actor actor, Integer step, String action, RunStatus status,
                             String errorCode, String errorMessage, String screenshotKey,
                             IntFunction<Map<String, Object>> payloadFactory) {
        return appendInternal(runId, type, actor, step, action, status, errorCode, errorMessage, screenshotKey, payloadFactory).getSeq();
    }
    private AgentRunEventEntity appendInternal(String runId, RunEventType type, Actor actor, Integer step, String action,
                                               RunStatus status, String errorCode, String errorMessage, String screenshotKey,
                                               IntFunction<Map<String, Object>> payloadFactory) {
        if (runId == null || runId.isBlank()) throw new IllegalArgumentException("runId is required");
        if (type == null) throw new IllegalArgumentException("event type is required");
        Object lock = locks.forRun(runId);
        synchronized (lock) {
            int seq = repo.maxSeq(runId) + 1;
            RuntimeException last = null;
            for (int attempt = 0; attempt < MAX_SEQ_RETRIES; attempt++) {
                try {
                    AgentRunEventEntity e = new AgentRunEventEntity();
                    e.setRunId(runId);
                    e.setSeq(seq);
                    e.setTsUtcMs(System.currentTimeMillis());
                    e.setType(type.wire());
                    e.setActor((actor == null ? Actor.SYSTEM : actor).name());
                    e.setStep(step);
                    e.setAction(TextUtils.truncate(action, MAX_ACTION_CHARS));
                    e.setStatus(status == null ? null : status.name());
                    e.setErrorCode(TextUtils.truncate(errorCode, MAX_ERROR_CODE_CHARS));
                    e.setErrorMessage(TextUtils.sanitizeMessage(errorMessage, MAX_ERROR_MESSAGE_CHARS));
                    e.setScreenshotKey(TextUtils.truncate(screenshotKey, MAX_SCREENSHOT_KEY_CHARS));
                    e.setPayload(serializePayload(runId, type, payloadFactory == null ? null : payloadFactory.apply(seq)));
                    AgentRunEventEntity saved = repo.saveAndFlush(e);
                    if (saved != null) e = saved;
                    return e;
                } catch (RuntimeException ex) {
                    if (!isUniqueViolation(ex)) throw ex;
                    last = ex;
                    log.warn("event seq conflict runId={} type={} attemptedSeq={} attempt={} -> reallocate",
                            runId, type.wire(), seq, attempt + 1);
                    seq = repo.maxSeq(runId) + 1;
                }
            }
            throw new IllegalStateException("failed to allocate event seq for run " + runId + " after "
                    + MAX_SEQ_RETRIES + " attempts", last);
        }
    }

    private String serializePayload(String runId, RunEventType type, Map<String, Object> payload) {
        if (payload == null) return null;
        String json;
        try { json = mapper.writeValueAsString(CredentialRedactor.fields(payload)); } catch (Exception ex) {
            log.warn("payload serialize failed runId={} type={}: {}", runId, type.wire(), ex.getClass().getSimpleName());
            json = "{\"serializeError\":true}";
        }
        if (json.length() > MAX_PAYLOAD_CHARS) {
            log.warn("event payload too large runId={} type={} length={} -> truncated to {}", runId, type.wire(), json.length(), MAX_PAYLOAD_CHARS);
            json = TextUtils.truncateJson(mapper, json, MAX_PAYLOAD_CHARS);
        }
        return json;
    }
    static boolean isUniqueViolation(Throwable ex) {
        Throwable cur = ex;
        int depth = 0;
        while (cur != null && depth++ < 12) {
            if (cur instanceof DataIntegrityViolationException) return true;
            if (cur instanceof org.hibernate.exception.ConstraintViolationException) return true;
            if (cur instanceof java.sql.SQLIntegrityConstraintViolationException) return true;
            if (cur instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null && (state.equals("23505") || state.startsWith("23"))) return true;
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase();
                if (lower.contains("duplicate key") || lower.contains("unique constraint") || lower.contains("uq_agent_run_event")) return true;
            }
            cur = cur.getCause();
        }
        return false;
    }
}
