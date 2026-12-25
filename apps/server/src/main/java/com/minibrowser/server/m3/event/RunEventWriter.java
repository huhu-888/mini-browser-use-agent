package com.minibrowser.server.m3.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m3.client.SnapshotRefInfo;
import com.minibrowser.server.m3.entity.AgentRunArtifactEntity;
import com.minibrowser.server.m3.entity.AgentRunEventEntity;
import com.minibrowser.server.m3.model.Actor;
import com.minibrowser.server.m3.model.ArtifactKind;
import com.minibrowser.server.m3.model.RunEventType;
import com.minibrowser.server.m3.model.RunStatus;
import com.minibrowser.server.m3.repo.AgentRunArtifactRepository;
import com.minibrowser.server.m3.repo.AgentRunEventRepository;
import com.minibrowser.server.m3.support.TextUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntFunction;

/**
 * 运行事件唯一写入口（详细设计 §3.4 / T3-08）。
 *
 * <p>同一 run 的 seq 从 1 开始严格递增。每个 run 一把锁，按数据库 maxSeq 分配序号，
 * 唯一键冲突时重读 maxSeq 重试至多 3 次。回滚的事件不占用序号。
 * tsUtcMs = 服务器当前时间（毫秒）。所有字段按 DB 列宽截断；payload 序列化为 JSON 且 ≤4000，
 * 超出时折叠为合法 JSON 的 {"truncated":true,...} 占位（避免破坏列宽/JSON 解析）。
 *
 * <p>普通事件加入调用方事务。证据帧的事件和产物必须在同一个事务中提交。
 */
@Component
public class RunEventWriter {

    private static final Logger log = LoggerFactory.getLogger(RunEventWriter.class);

    public static final int MAX_PAYLOAD_CHARS = 4000;
    public static final int MAX_ACTION_CHARS = 4000;
    public static final int MAX_ERROR_MESSAGE_CHARS = 512;
    public static final int MAX_SCREENSHOT_KEY_CHARS = 512;
    public static final int MAX_ERROR_CODE_CHARS = 32;
    private static final int MAX_SEQ_RETRIES = 3;

    private final AgentRunEventRepository repo;
    private final AgentRunArtifactRepository artifacts;
    private final TransactionTemplate transaction;
    private final ObjectMapper mapper;

    /** runId -> 锁对象（单写者/并发保护）。 */
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

    public RunEventWriter(AgentRunEventRepository repo, ObjectMapper mapper,
                          AgentRunArtifactRepository artifacts, PlatformTransactionManager transactions) {
        this.repo = repo;
        this.mapper = mapper;
        this.artifacts = artifacts;
        this.transaction = new TransactionTemplate(transactions);
    }

    /** M2 的临时观测帧和短期签名地址都不能当作回放证据。 */
    public void appendScreenshot(String runId, int step, SnapshotRefInfo snapshot) {
        String key = snapshot.key();
        if (key == null || !key.startsWith("snap-") || key.length() > MAX_SCREENSHOT_KEY_CHARS
                || key.contains("/") || key.contains("\\") || snapshot.capturedAt() <= 0) {
            throw new IllegalArgumentException("invalid permanent snapshot");
        }
        synchronized (locks.computeIfAbsent(runId, k -> new Object())) {
            transaction.executeWithoutResult(tx -> {
                int seq = append(runId, RunEventType.ARTIFACT_SCREENSHOT, Actor.AGENT, step,
                        null, null, null, null, key, Map.of());
                AgentRunArtifactEntity frame = new AgentRunArtifactEntity();
                frame.setRunId(runId);
                frame.setSeq(seq);
                frame.setStep(step);
                frame.setArtifactKey(key);
                frame.setKind(ArtifactKind.SCREENSHOT.name());
                frame.setFileName("step-" + step + "-" + seq + ".jpg");
                frame.setMimeType("image/jpeg");
                // v0.1 SnapshotRef 只有 key、url、capturedAt，无法得知字节数和尺寸。
                frame.setSizeBytes(0L);
                frame.setContentPath("/api/runs/" + runId + "/artifacts/content?seq=" + seq);
                frame.setTsUtcMs(snapshot.capturedAt());
                frame.setIsEvidence(true);
                frame.setRetentionUntil(null);
                artifacts.saveAndFlush(frame);
            });
        }
    }

    /**
     * 追加事件并返回分配的 seq。
     *
     * @param runId         run 主键
     * @param type          事件类型
     * @param actor         触发者（null 视为 SYSTEM）
     * @param step          步序号（run.created、human.*、run.finished、run.waiting_config 为 null）
     * @param action        agent.action 的动作名（其余 null）
     * @param status        run.finished 的 RunStatus（其余 null）
     * @param errorCode     顶层错误码（值域由 type 决定）
     * @param errorMessage  顶层错误说明（自动脱敏 + ≤512）
     * @param screenshotKey C4 证据帧 key（仅证据帧，绝不传 obs- 临时帧）
     * @param payload       payload（可 null；序列化后 ≤4000）
     * @return 分配的 seq
     */
    public int append(String runId, RunEventType type, Actor actor, Integer step, String action, RunStatus status,
                      String errorCode, String errorMessage, String screenshotKey, Map<String, Object> payload) {
        return appendEntity(runId, type, actor, step, action, status, errorCode, errorMessage, screenshotKey, payload).getSeq();
    }

    /** 同 {@link #append}，但返回已保存的实体（含 id / seq / tsUtcMs）。 */
    public AgentRunEventEntity appendEntity(String runId, RunEventType type, Actor actor, Integer step, String action,
                                            RunStatus status, String errorCode, String errorMessage, String screenshotKey,
                                            Map<String, Object> payload) {
        return appendInternal(runId, type, actor, step, action, status, errorCode, errorMessage, screenshotKey,
                payload == null ? null : seq -> payload);
    }

    /**
     * 追加 payload 依赖 seq 的事件（run.finished 的 failureSeq = 自身 seq 时需要）：
     * payloadFactory 在锁内、知道 seq 后调用，其返回值序列化写入 payload。
     */
    public AgentRunEventEntity appendEntityWithSeq(String runId, RunEventType type, Actor actor, Integer step,
                                                   String action, RunStatus status, String errorCode, String errorMessage,
                                                   String screenshotKey, IntFunction<Map<String, Object>> payloadFactory) {
        return appendInternal(runId, type, actor, step, action, status, errorCode, errorMessage, screenshotKey, payloadFactory);
    }

    /** 同 appendEntityWithSeq，返回 seq。 */
    public int appendWithSeq(String runId, RunEventType type, Actor actor, Integer step, String action, RunStatus status,
                             String errorCode, String errorMessage, String screenshotKey,
                             IntFunction<Map<String, Object>> payloadFactory) {
        return appendInternal(runId, type, actor, step, action, status, errorCode, errorMessage, screenshotKey, payloadFactory)
                .getSeq();
    }

    private AgentRunEventEntity appendInternal(String runId, RunEventType type, Actor actor, Integer step, String action,
                                               RunStatus status, String errorCode, String errorMessage, String screenshotKey,
                                               IntFunction<Map<String, Object>> payloadFactory) {
        if (runId == null || runId.isBlank()) throw new IllegalArgumentException("runId is required");
        if (type == null) throw new IllegalArgumentException("event type is required");
        Object lock = locks.computeIfAbsent(runId, k -> new Object());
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
                    if (!isUniqueViolation(ex)) {
                        throw ex;
                    }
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
        try {
            json = mapper.writeValueAsString(payload);
        } catch (Exception ex) {
            log.warn("payload serialize failed runId={} type={}: {}", runId, type.wire(), ex.toString());
            json = "{\"serializeError\":true}";
        }
        if (json.length() > MAX_PAYLOAD_CHARS) {
            log.warn("event payload too large runId={} type={} length={} -> truncated to {}", runId, type.wire(), json.length(), MAX_PAYLOAD_CHARS);
            json = TextUtils.truncateJson(mapper, json, MAX_PAYLOAD_CHARS);
        }
        return json;
    }

    /** 是否为唯一键冲突（Spring 翻译后的 DataIntegrityViolationException 或底层 SQLState 23505 / 23505 类唯一约束）。 */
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
                if (lower.contains("duplicate key") || lower.contains("unique constraint") || lower.contains("uq_agent_run_event")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }
}
