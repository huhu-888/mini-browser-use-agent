package com.minibrowser.server.m6.profile;

import com.fasterxml.jackson.databind.JsonNode;
import com.minibrowser.server.m2.api.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Iterator;
import java.util.Set;

/**
 * C5 reportProfileObservation：记录登录态观测并按当前版本回写 profile.status。
 */
@Service
public class ProfileObservationService {

    private static final Set<String> FIELDS =
            Set.of("profileVersion", "result", "runId", "stepIndex", "observedAt");
    private static final Set<String> RESULTS =
            Set.of("LOGGED_IN", "LOGIN_REQUIRED", "UNKNOWN");
    /** run_id 列是 VARCHAR(255)：超长在落库时才会炸成 500，必须在解析阶段转成 400 invalid-argument。 */
    private static final int MAX_RUN_ID_LENGTH = 255;
    /**
     * observed_at 落库为 TIMESTAMP，且要经 Instant.ofEpochMilli / toEpochMilli 往返。
     * 允许范围限定在 1970-01-01T00:00:00Z ~ 9999-12-31T23:59:59.999Z：
     * 负值或超出 TIMESTAMP/Instant 可表示范围的极值（如 Long.MAX_VALUE）一律 400，
     * 不能等到 Instant.ofEpochMilli 抛 DateTimeException 或数据库溢出变成 500。
     */
    private static final long MIN_OBSERVED_AT_MILLIS = 0L;
    private static final long MAX_OBSERVED_AT_MILLIS = 253402300799999L;

    private final ProfileRepository profiles;
    private final ProfileObservationRepository observations;
    private final String serviceProjectId;
    private final TransactionTemplate transactions;

    public ProfileObservationService(
            ProfileRepository profiles,
            ProfileObservationRepository observations,
            @Value("${app.security.service-token-project-id:}") String serviceProjectId,
            PlatformTransactionManager transactionManager) {
        this.profiles = profiles;
        this.observations = observations;
        this.serviceProjectId = serviceProjectId;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    public Outcome observe(String profileId, JsonNode body) {
        ParsedObservation req = parse(body);
        try {
            return transactions.execute(status -> storeOnce(profileId, req));
        } catch (DataIntegrityViolationException duplicateKey) {
            // 幂等查询与插入之间仍可能有并发窗口；唯一约束冲突时不能在
            // 同一事务里吞异常（事务已 rollback-only），回滚后重新读一次：
            // 事件确由并发请求写入就按幂等重放返回 202（stored=false）。
            Outcome replay = transactions.execute(status -> replayIfPresent(profileId, req));
            if (replay != null) {
                return replay;
            }
            throw duplicateKey;
        }
    }

    private Outcome storeOnce(String profileId, ParsedObservation req) {
        ProfileEntity p = lockAndCheck(profileId);
        String ownProfileId = p.getId();
        Instant observedAt = Instant.ofEpochMilli(req.observedAt());
        var existing = observations.findByProfileIdAndRunIdAndProfileVersionAndStepIndex(
                ownProfileId, req.runId(), req.profileVersion(), req.stepIndex());
        if (existing.isPresent()) {
            return replay(p, existing.get(), req, observedAt);
        }

        // 单调性：同一档案同一版本已记录的观测里，observedAt 最大值代表“最新已知状态”。
        // 乱序迟到的旧观测（observedAt 更小）只作为事件落库，绝不回写 status；
        // UNKNOWN 同样参与单调时钟（它也是更新的观测，只是不给出状态迁移）。
        boolean newestForVersion = observations
                .findTopByProfileIdAndProfileVersionOrderByObservedAtDesc(ownProfileId, req.profileVersion())
                .map(latest -> !latest.getObservedAt().isAfter(observedAt))
                .orElse(true);

        Instant now = Instant.now();
        ProfileObservationEntity event = new ProfileObservationEntity();
        event.setProfileId(ownProfileId);
        event.setProfileVersion(req.profileVersion());
        event.setRunId(req.runId());
        event.setStepIndex(req.stepIndex());
        event.setResult(req.result());
        event.setObservedAt(observedAt);
        event.setCreatedAt(now);
        // 立即 flush 把唯一约束冲突留在当前事务内；不等到 commit 才报。
        observations.saveAndFlush(event);

        boolean stored = false;
        // 只有“当前版本 + 不早于该版本已记录的最新观测”才允许改状态：
        // 旧版本观测（profileVersion < currentVersion）不许把已刷新新登录态打成 EXPIRED。
        if (p.getCurrentVersion() == req.profileVersion() && newestForVersion) {
            ProfileStatus next = null;
            if ("LOGGED_IN".equals(req.result())) {
                next = ProfileStatus.VALID;
            } else if ("LOGIN_REQUIRED".equals(req.result())) {
                next = ProfileStatus.EXPIRED;
            }
            if (next != null) {
                p.setStatus(next);
                p.setLastUsedAt(now);
                if (next == ProfileStatus.VALID) {
                    p.setLastVerifiedAt(now);
                }
                p.setUpdatedAt(now);
                profiles.save(p);
                stored = true;
            }
        }
        return new Outcome(stored, p.getStatus().name(), false);
    }

    private Outcome replayIfPresent(String profileId, ParsedObservation req) {
        ProfileEntity p = lockAndCheck(profileId);
        var existing = observations.findByProfileIdAndRunIdAndProfileVersionAndStepIndex(
                p.getId(), req.runId(), req.profileVersion(), req.stepIndex());
        if (existing.isPresent()) {
            return replay(p, existing.get(), req, Instant.ofEpochMilli(req.observedAt()));
        }
        return null;
    }

    /**
     * 幂等重放校验：同一幂等键 (profileId, runId, profileVersion, stepIndex) 已落库的事件
     * 必须与本次请求的 result、observedAt 完全一致才按重放返回 202（stored=false）。
     *
     * <p>归属校验已由 {@link #lockAndCheck}（服务令牌项目 == Profile 所属项目）与按
     * profileId 限定的查询共同保证；内容不一致说明调用方复用了幂等键却给了不同结果，
     * 契约对 observations 没有 409 语义，按 400 invalid-argument 拒绝，不静默返回旧状态。
     */
    private Outcome replay(
            ProfileEntity p, ProfileObservationEntity existing, ParsedObservation req, Instant observedAt) {
        boolean sameContent = p.getId().equals(existing.getProfileId())
                && req.runId().equals(existing.getRunId())
                && req.profileVersion() == existing.getProfileVersion()
                && req.stepIndex() == existing.getStepIndex()
                && req.result().equals(existing.getResult())
                && observedAt.equals(existing.getObservedAt());
        if (!sameContent) {
            throw invalid("同一幂等键已记录不同的观测内容（result/observedAt 不一致），拒绝重放");
        }
        return new Outcome(false, p.getStatus().name(), true);
    }

    private ProfileEntity lockAndCheck(String profileId) {
        ProfileEntity p = profiles.findWithLockById(profileId)
                .orElseThrow(() -> new ApiException(404, "profile-not-found", "Profile 不存在"));
        if (serviceProjectId == null || serviceProjectId.isBlank()
                || !serviceProjectId.equals(p.getProjectId())) {
            throw new ApiException(403, "project-mismatch",
                    "服务令牌未绑定到 Profile 所属项目");
        }
        if (p.isDeleted()) {
            throw new ApiException(410, "profile-deleted", "Profile 已删除");
        }
        return p;
    }

    private static ParsedObservation parse(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体必须是 JSON 对象");
        }
        Iterator<String> fields = body.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!FIELDS.contains(field)) {
                throw invalid("不支持的字段: " + field);
            }
        }

        JsonNode versionNode = body.get("profileVersion");
        if (versionNode == null || versionNode.isNull()
                || !versionNode.isIntegralNumber() || !versionNode.canConvertToLong()) {
            throw invalid("profileVersion 必须是整数");
        }
        long profileVersion = versionNode.longValue();
        if (profileVersion < 1) {
            throw invalid("profileVersion 必须 >= 1");
        }

        JsonNode resultNode = body.get("result");
        if (resultNode == null || resultNode.isNull() || !resultNode.isTextual()) {
            throw invalid("result 必须是字符串");
        }
        String result = resultNode.textValue();
        if (!RESULTS.contains(result)) {
            throw invalid("result 只能是 LOGGED_IN、LOGIN_REQUIRED 或 UNKNOWN");
        }

        JsonNode runNode = body.get("runId");
        if (runNode == null || runNode.isNull() || !runNode.isTextual()) {
            throw invalid("runId 必须是字符串");
        }
        String runId = runNode.textValue();
        if (runId.isBlank()) {
            throw invalid("runId 不能为空");
        }
        if (runId.length() > MAX_RUN_ID_LENGTH) {
            throw invalid("runId 长度不能超过 " + MAX_RUN_ID_LENGTH);
        }

        JsonNode stepNode = body.get("stepIndex");
        if (stepNode == null || stepNode.isNull()
                || !stepNode.isIntegralNumber() || !stepNode.canConvertToInt()) {
            throw invalid("stepIndex 必须是整数");
        }
        int stepIndex = stepNode.intValue();
        if (stepIndex < 0) {
            throw invalid("stepIndex 必须 >= 0");
        }

        JsonNode observedNode = body.get("observedAt");
        if (observedNode == null || observedNode.isNull()
                || !observedNode.isIntegralNumber() || !observedNode.canConvertToLong()) {
            throw invalid("observedAt 必须是整数");
        }
        long observedAt = observedNode.longValue();
        if (observedAt < MIN_OBSERVED_AT_MILLIS || observedAt > MAX_OBSERVED_AT_MILLIS) {
            throw invalid("observedAt 超出允许范围（毫秒时间戳需在 1970-01-01 至 9999-12-31 之间）");
        }

        return new ParsedObservation(profileVersion, result, runId, stepIndex, observedAt);
    }

    private static ApiException invalid(String detail) {
        return new ApiException(400, "invalid-argument", detail);
    }

    public record Outcome(boolean stored, String profileStatus, boolean replay) {
    }

    private record ParsedObservation(
            long profileVersion, String result, String runId, int stepIndex, long observedAt) {
    }
}
