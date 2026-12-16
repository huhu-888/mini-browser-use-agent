package com.minibrowser.server.m6.profile;

import com.fasterxml.jackson.databind.JsonNode;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.storage.ObjectStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * C5 的 storage-ref / load / verify 写入面。
 *
 * <p>对象 key 采用单段 {@code profile-<profileId>-v<version>.enc}，与 M2 的
 * ProfileCipherStore/StorageRefService 兼容；profile.profile_ref 始终保留契约形态
 * {@code prf_<profileId>@v<version>}，不能把对象 key 塞进去（否则 /profiles 响应违约）。
 */
@Service
public class ProfileStorageService {

    private static final Logger log = LoggerFactory.getLogger(ProfileStorageService.class);

    /** profileRef 的固定前缀：{@code prf_<profileId>@v<version>}。 */
    static final String PROFILE_REF_PREFIX = "prf_";
    private static final String OBJECT_CONTENT_TYPE = "application/octet-stream";
    private static final Pattern PROFILE_REF =
            Pattern.compile("^prf_(prof_[A-Za-z0-9_]+)@v([1-9][0-9]*)$");
    private static final Pattern SHA256 =
            Pattern.compile("^[a-f0-9]{64}$");
    private static final Set<String> UPDATE_FIELDS =
            Set.of("storageStateCipher", "keyVersion", "expectedVersion", "sha256");
    private static final Set<String> LOAD_FIELDS =
            Set.of("profileRef", "sessionId", "purpose");

    private final ProfileRepository repo;
    private final ObjectStore objectStore;
    private final ProfileRefBackend refBackend;
    private final ProfileKeyRegistry keyRegistry;
    private final ProfileLoadBindingRepository bindings;
    private final TransactionTemplate transactions;
    private final SecureRandom secureRandom = new SecureRandom();

    public ProfileStorageService(
            ProfileRepository repo,
            ObjectStore objectStore,
            ProfileRefBackend refBackend,
            ProfileKeyRegistry keyRegistry,
            ProfileLoadBindingRepository bindings,
            PlatformTransactionManager transactionManager) {
        this.repo = repo;
        this.objectStore = objectStore;
        this.refBackend = refBackend;
        this.keyRegistry = keyRegistry;
        this.bindings = bindings;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * PUT /profiles/{profileId}/storage-ref。顺序固定：校验 -> 锁行 -> 写对象 ->
     * CAS 更新 profile 行，失败时不会留下指向不存在对象的新版本行。
     */
    @Transactional
    public ProfileDtos.ProfileMeta updateStorage(String projectId, String profileId, JsonNode body) {
        UpdateReq req = parseUpdate(body);
        ProfileEntity p = requireOwnedLocked(projectId, profileId);
        if (p.getCurrentVersion() != req.expectedVersion()) {
            throw conflict("profile-version-conflict",
                    "Profile 版本冲突：请求 v" + req.expectedVersion()
                            + "，当前 v" + p.getCurrentVersion(),
                    p, req.expectedVersion());
        }
        if (!keyRegistry.isRegistered(req.keyVersion())) {
            throw storageInvalid("keyVersion 未登记: " + req.keyVersion());
        }

        byte[] cipher;
        try {
            cipher = Base64.getDecoder().decode(req.cipherText());
        } catch (IllegalArgumentException e) {
            throw storageInvalid("storageStateCipher 不是合法的 base64");
        }
        if (cipher.length == 0) {
            throw storageInvalid("storageStateCipher 解码后为空");
        }
        String actualSha = sha256Hex(cipher);
        if (!MessageDigest.isEqual(
                actualSha.getBytes(StandardCharsets.US_ASCII),
                req.sha256().getBytes(StandardCharsets.US_ASCII))) {
            throw storageInvalid("sha256 与 base64 解码后的密文不一致");
        }

        int newVersion = p.getCurrentVersion() + 1;
        String profileRef = PROFILE_REF_PREFIX + p.getId() + "@v" + newVersion;
        // 先落对象。key 单段，和 M2 ProfileCipherStore#keyOf 同构。
        objectStore.putAt(objectKey(p.getId(), newVersion), cipher, OBJECT_CONTENT_TYPE);

        Instant now = Instant.now();
        // 新版本取代了旧版本对象：旧版本密文从此刻起再保留 30 天供审计/回滚核对，
        // 到期后由 janitor 回收；retentionUntil 只允许延后，不允许缩短。
        Instant retentionUntil = now.plus(ProfileService.RETENTION_AFTER_DELETE);
        if (p.getRetentionUntil() != null && p.getRetentionUntil().isAfter(retentionUntil)) {
            retentionUntil = p.getRetentionUntil();
        }
        int updated = repo.casUpdateStorage(
                p.getId(), p.getCurrentVersion(), req.keyVersion(),
                ProfileStatus.UNVERIFIED, profileRef, now, retentionUntil);
        if (updated == 0) {
            // 正常情况下行锁已经排除了并发；仍保留兜底，区分墓碑与版本竞争。
            ProfileEntity latest = repo.findById(p.getId())
                    .orElseThrow(() -> new ApiException(404, "profile-not-found", "Profile 不存在"));
            if (latest.isDeleted()) {
                throw new ApiException(410, "profile-deleted", "Profile 已删除");
            }
            throw conflict("profile-version-conflict",
                    "Profile 版本已被并发修改", latest, req.expectedVersion());
        }
        ProfileEntity after = repo.findById(p.getId())
                .orElseThrow(() -> new ApiException(404, "profile-not-found", "Profile 不存在"));
        return ProfileService.toMeta(after);
    }

    /**
     * POST /profiles/load。只对 VALID（run）/ UNVERIFIED（verify）等允许态签发
     * 短期 storageRef；同一 (sessionId, profileRef, purpose) 复用仍然 active 的 ref。
     *
     * <p>并发安全由两层保证：
     * <ol>
     *   <li>每次尝试都在独立事务里先对 profile 行加悲观写锁（{@code findWithLockById}），
     *       同一档案的 load / update / delete / observe 由此串行；</li>
     *   <li>若数据库仍因并发插入同一 (sessionId, profileRef, purpose) 绑定而报唯一约束冲突，
     *       本事务已回滚（在途 ref 由回滚同步钩子吊销），这里用全新事务重试一次：
     *       重试会读到胜出事务已提交的绑定，从而幂等返回同一个 active ref，而不是 500。
     *       重试仍冲突时转成契约内的 409 problem+json。</li>
     * </ol>
     * 签发 ref 后任何一步失败（含事务提交失败/回滚）都会调用 {@link #revokeRefQuietly}
     * 吊销刚签发的 ref，不会在 Redis/内存后端留下无人引用的孤儿 ref。
     */
    public ProfileDtos.StorageRefResponse load(String projectId, JsonNode body) {
        LoadReq req = parseLoad(body);
        try {
            return transactions.execute(status -> loadOnce(projectId, req));
        } catch (DataIntegrityViolationException concurrentInsert) {
            try {
                // 新事务：此时胜出者已提交，loadOnce 会命中已有绑定并复用其 active ref。
                return transactions.execute(status -> loadOnce(projectId, req));
            } catch (DataIntegrityViolationException stillConflicting) {
                ProfileEntity latest = repo.findById(req.profileId()).orElse(null);
                if (latest == null) {
                    throw stillConflicting;
                }
                if (latest.isDeleted()) {
                    throw new ApiException(410, "profile-deleted", "Profile 已删除");
                }
                if (!projectId.equals(latest.getProjectId())) {
                    throw new ApiException(403, "project-mismatch", "Profile 不属于当前项目");
                }
                throw conflict("profile-version-conflict",
                        "并发签发 storageRef 冲突，请重试", latest, req.version());
            }
        }
    }

    /** 在已开启的事务中执行一次 load 尝试；失败时抛出异常让事务回滚。 */
    private ProfileDtos.StorageRefResponse loadOnce(String projectId, LoadReq req) {
        ProfileEntity p = requireOwnedLocked(projectId, req.profileId());
        if (p.getCurrentVersion() != req.version()) {
            throw conflict("profile-version-conflict",
                    "Profile 版本冲突：请求 v" + req.version()
                            + "，当前 v" + p.getCurrentVersion(),
                    p, req.version());
        }
        if (p.getStatus() == ProfileStatus.EXPIRED || p.getStatus() == ProfileStatus.LOGGED_OUT) {
            throw conflict("profile-login-required",
                    "Profile 登录态已失效，需要重新登录", p, null);
        }
        if ("verify".equals(req.purpose()) && p.getStatus() != ProfileStatus.UNVERIFIED) {
            // 契约：purpose=verify 只对 UNVERIFIED 放行；VALID 的重新验证走
            // verifyProfile + 正常 load，不借 verify 绕过状态。
            throw conflict("profile-not-verified",
                    "purpose=verify 仅对 UNVERIFIED 放行", p, null);
        }
        if ("run".equals(req.purpose()) && p.getStatus() != ProfileStatus.VALID) {
            throw conflict("profile-not-verified",
                    "Profile 尚未通过登录态校验，不能用于 run", p, null);
        }

        Instant now = Instant.now();
        ProfileLoadBindingEntity binding = bindings
                .findBySessionIdAndProfileRefAndPurpose(req.sessionId(), req.profileRef(), req.purpose())
                .orElse(null);
        if (binding != null) {
            boolean active = binding.getExpiresAt().isAfter(now)
                    && refBackend.isRefUsable(binding.getStorageRef());
            if (active) {
                return response(p, binding.getStorageRef(), binding.getExpiresAt());
            }
            if ("verify".equals(req.purpose())) {
                // 验证会话的 ref 已被兑换或已过期：不再给同一个 session 第二次机会。
                throw conflict("profile-not-verified",
                        "同一验证会话的 storageRef 已领取或已过期，不能重复签发",
                        p, null);
            }
            Issued issued = issueRef(p, now);
            binding.setStorageRef(issued.ref());
            binding.setExpiresAt(issued.expiresAt());
            binding.setUpdatedAt(now);
            try {
                bindings.saveAndFlush(binding);
            } catch (RuntimeException e) {
                revokeRefQuietly(issued.ref());
                throw e;
            }
            return response(p, issued.ref(), issued.expiresAt());
        }

        Issued issued = issueRef(p, now);
        ProfileLoadBindingEntity created = new ProfileLoadBindingEntity();
        created.setSessionId(req.sessionId());
        created.setProfileRef(req.profileRef());
        created.setPurpose(req.purpose());
        created.setStorageRef(issued.ref());
        created.setExpiresAt(issued.expiresAt());
        created.setCreatedAt(now);
        created.setUpdatedAt(now);
        try {
            // 立即 flush，把唯一约束冲突暴露在本事务回调内（外层才能在新事务里重试）。
            bindings.saveAndFlush(created);
        } catch (RuntimeException e) {
            revokeRefQuietly(issued.ref());
            throw e;
        }
        return response(p, issued.ref(), issued.expiresAt());
    }

    /**
     * POST /profiles/{profileId}/verify（契约无请求体）。
     *
     * <p>诚实性约定：server 侧目前没有任何真实的登录态探测通道——密文对象存在只说明
     * 客户端上传过密文，不能证明该档案在目标站点仍处于登录态。因此这里<b>不再</b>
     * 把"密文可读"当作 LOGGED_IN 证据，也不改写 status / lastVerifiedAt / lastUsedAt，
     * 统一返回契约枚举里的 {@code UNKNOWN} 加当前真实 status。
     *
     * <p>状态迁移只接受真实验证会话回报的当前版本观测：M3 通过
     * {@code POST /profiles/{profileId}/observations}（X-Service-Token）上报
     * LOGGED_IN / LOGIN_REQUIRED，由 ProfileObservationService 推进 VALID / EXPIRED。
     * 在验证通道接入本方法之前，调用 verify 不会让 UNVERIFIED 变成 VALID。
     */
    @Transactional
    public ProfileDtos.VerifyProfileResult verify(String projectId, String profileId) {
        long started = System.nanoTime();
        ProfileEntity p = requireOwnedLocked(projectId, profileId);
        Instant now = Instant.now();
        long latencyMs = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
        return new ProfileDtos.VerifyProfileResult(
                p.getId(), p.getCurrentVersion(), "UNKNOWN", p.getStatus().name(),
                now.toEpochMilli(), latencyMs);
    }

    private Issued issueRef(ProfileEntity p, Instant now) {
        Instant expiresAt = now.plusSeconds(ProfileRefBackend.TTL_SECONDS);
        byte[] random = new byte[16];
        secureRandom.nextBytes(random);
        String ref = "srf_" + HexFormat.of().formatHex(random);
        refBackend.putRef(ref, p.getId(), p.getCurrentVersion(), p.getKeyVersion(),
                expiresAt.toEpochMilli());
        // 事务回滚（含提交阶段失败）时吊销刚签发的 ref：ref 存在 Redis/内存里，
        // 不随数据库回滚消失，必须显式清理，否则留下无绑定可查的孤儿 ref。
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status != TransactionSynchronization.STATUS_COMMITTED) {
                        revokeRefQuietly(ref);
                    }
                }
            });
        }
        return new Issued(ref, expiresAt);
    }

    /** 尽力吊销 ref：清理失败只记日志，不覆盖原始异常。 */
    private void revokeRefQuietly(String ref) {
        try {
            refBackend.revokeRef(ref);
        } catch (RuntimeException e) {
            log.warn("吊销 storageRef {} 失败（将由 TTL 兜底过期）: {}", ref, e.toString());
        }
    }

    private ProfileDtos.StorageRefResponse response(
            ProfileEntity p, String ref, Instant expiresAt) {
        return new ProfileDtos.StorageRefResponse(
                p.getId(), p.getCurrentVersion(), ref,
                expiresAt.toEpochMilli(), p.getStatus().name());
    }

    private ProfileEntity requireOwnedLocked(String projectId, String profileId) {
        ProfileEntity p = repo.findWithLockById(profileId)
                .orElseThrow(() -> new ApiException(404, "profile-not-found", "Profile 不存在"));
        if (!projectId.equals(p.getProjectId())) {
            throw new ApiException(403, "project-mismatch", "Profile 不属于当前项目");
        }
        if (p.isDeleted()) {
            throw new ApiException(410, "profile-deleted", "Profile 已删除");
        }
        return p;
    }

    private static String objectKey(String profileId, int version) {
        return "profile-" + profileId + "-v" + version + ".enc";
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 缺少 SHA-256", e);
        }
    }

    private UpdateReq parseUpdate(JsonNode body) {
        requireObject(body);
        ensureOnlyFields(body, UPDATE_FIELDS);
        String cipherText = requiredText(body, "storageStateCipher");
        int keyVersion = requiredInt(body, "keyVersion");
        long expectedVersion = requiredLong(body, "expectedVersion");
        String sha256 = requiredText(body, "sha256");
        if (expectedVersion < 1) {
            throw invalid("expectedVersion 必须 >= 1");
        }
        if (!SHA256.matcher(sha256).matches()) {
            throw invalid("sha256 必须是 64 位小写十六进制");
        }
        return new UpdateReq(cipherText, keyVersion, expectedVersion, sha256);
    }

    private LoadReq parseLoad(JsonNode body) {
        requireObject(body);
        ensureOnlyFields(body, LOAD_FIELDS);
        String profileRef = requiredText(body, "profileRef");
        String sessionId = requiredText(body, "sessionId");
        if (sessionId.isBlank()) {
            throw invalid("sessionId 不能为空");
        }
        String purpose = "run";
        if (body.has("purpose")) {
            JsonNode node = body.get("purpose");
            if (node == null || node.isNull() || !node.isTextual()) {
                throw invalid("purpose 必须是 run 或 verify");
            }
            purpose = node.textValue();
            if (!"run".equals(purpose) && !"verify".equals(purpose)) {
                throw invalid("purpose 只能是 run 或 verify");
            }
        }
        if (profileRef.length() > 96) {
            throw new ApiException(400, "profile-ref-invalid", "profileRef 格式非法");
        }
        Matcher matcher = PROFILE_REF.matcher(profileRef);
        if (!matcher.matches()) {
            throw new ApiException(400, "profile-ref-invalid", "profileRef 格式非法");
        }
        long version;
        try {
            version = Long.parseLong(matcher.group(2));
        } catch (NumberFormatException e) {
            throw new ApiException(400, "profile-ref-invalid", "profileRef 版本号非法");
        }
        return new LoadReq(profileRef, matcher.group(1), version, sessionId, purpose);
    }

    private static void requireObject(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体必须是 JSON 对象");
        }
    }

    private static void ensureOnlyFields(JsonNode body, Set<String> allowed) {
        Iterator<String> fields = body.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!allowed.contains(field)) {
                throw invalid("不支持的字段: " + field);
            }
        }
    }

    private static String requiredText(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull() || !node.isTextual()) {
            throw invalid(field + " 必须是字符串");
        }
        return node.textValue();
    }

    private static int requiredInt(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull() || !node.isIntegralNumber() || !node.canConvertToInt()) {
            throw invalid(field + " 必须是整数");
        }
        return node.intValue();
    }

    private static long requiredLong(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull() || !node.isIntegralNumber() || !node.canConvertToLong()) {
            throw invalid(field + " 必须是整数");
        }
        return node.longValue();
    }

    private static ApiException invalid(String detail) {
        return new ApiException(400, "invalid-argument", detail);
    }

    private static ApiException storageInvalid(String detail) {
        return new ApiException(422, "profile-storage-invalid", detail);
    }

    private static ApiException conflict(
            String code, String detail, ProfileEntity p, Long requestedVersion) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("profileId", p.getId());
        if (requestedVersion != null) {
            extra.put("requestedVersion", requestedVersion);
        }
        extra.put("currentVersion", p.getCurrentVersion());
        extra.put("profileStatus", p.getStatus().name());
        return new ApiException(409, code, detail, extra);
    }

    private record UpdateReq(String cipherText, int keyVersion, long expectedVersion, String sha256) {
    }

    private record LoadReq(
            String profileRef, String profileId, long version, String sessionId, String purpose) {
    }

    private record Issued(String ref, Instant expiresAt) {
    }
}
