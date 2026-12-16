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
        var existing = observations.findByRunIdAndProfileVersionAndStepIndex(
                req.runId(), req.profileVersion(), req.stepIndex());
        if (existing.isPresent()) {
            return new Outcome(false, p.getStatus().name(), true);
        }

        Instant now = Instant.now();
        ProfileObservationEntity event = new ProfileObservationEntity();
        event.setProfileId(p.getId());
        event.setProfileVersion(req.profileVersion());
        event.setRunId(req.runId());
        event.setStepIndex(req.stepIndex());
        event.setResult(req.result());
        event.setObservedAt(Instant.ofEpochMilli(req.observedAt()));
        event.setCreatedAt(now);
        // 立即 flush 把唯一约束冲突留在当前事务内；不等到 commit 才报。
        observations.saveAndFlush(event);

        boolean stored = false;
        if (p.getCurrentVersion() == req.profileVersion()) {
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
        var existing = observations.findByRunIdAndProfileVersionAndStepIndex(
                req.runId(), req.profileVersion(), req.stepIndex());
        if (existing.isPresent()) {
            return new Outcome(false, p.getStatus().name(), true);
        }
        return null;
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
