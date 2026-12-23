package com.minibrowser.server.m6.profile;

import com.fasterxml.jackson.databind.JsonNode;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.storage.ObjectStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
    private final SecureRandom secureRandom = new SecureRandom();

    public ProfileStorageService(
            ProfileRepository repo,
            ObjectStore objectStore,
            ProfileRefBackend refBackend,
            ProfileKeyRegistry keyRegistry,
            ProfileLoadBindingRepository bindings) {
        this.repo = repo;
        this.objectStore = objectStore;
        this.refBackend = refBackend;
        this.keyRegistry = keyRegistry;
        this.bindings = bindings;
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
        String profileRef = "prf_" + p.getId() + "@v" + newVersion;
        // 先落对象。key 单段，和 M2 ProfileCipherStore#keyOf 同构。
        objectStore.putAt(objectKey(p.getId(), newVersion), cipher, OBJECT_CONTENT_TYPE);

        Instant now = Instant.now();
        int updated = repo.casUpdateStorage(
                p.getId(), p.getCurrentVersion(), req.keyVersion(),
                ProfileStatus.UNVERIFIED, profileRef, now);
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
     * 短期 storageRef；签发前必须确认当前版本的密文对象存在，避免把没有登录态的
     * Profile 签发给 worker 后到兑换阶段才失败。同一
     * (sessionId, profileRef, purpose) 复用仍然 active 的 ref。
     */
    @Transactional
    public ProfileDtos.StorageRefResponse load(String projectId, JsonNode body) {
        LoadReq req = parseLoad(body);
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
        // 密文存在性校验：没有对象不能签发 ref（否则 worker 兑换时才 503，失败点跑到别人模块）。
        if (objectStore.read(objectKey(p.getId(), p.getCurrentVersion())) == null) {
            throw conflict("profile-login-required",
                    "Profile 当前版本尚未上传登录态密文，需要先更新登录态", p, null);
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
            bindings.save(binding);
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
        bindings.save(created);
        return response(p, issued.ref(), issued.expiresAt());
    }

    /**
     * 验证前读一份 Profile 快照（不做长事务，探测本身会起 M2 会话、耗时较长）。
     * 返回当前版本、站点、状态与密文对象是否存在，供 {@code ProfileVerifier} 决策。
     */
    @Transactional(readOnly = true)
    public VerifySnapshot snapshotForVerify(String projectId, String profileId) {
        ProfileEntity p = repo.findById(profileId)
                .orElseThrow(() -> new ApiException(404, "profile-not-found", "Profile 不存在"));
        if (!projectId.equals(p.getProjectId())) {
            throw new ApiException(403, "project-mismatch", "Profile 不属于当前项目");
        }
        if (p.isDeleted()) {
            throw new ApiException(410, "profile-deleted", "Profile 已删除");
        }
        byte[] cipher = objectStore.read(objectKey(p.getId(), p.getCurrentVersion()));
        return new VerifySnapshot(
                p.getId(), p.getCurrentVersion(), p.getProfileRef(),
                p.getSite(), p.getStatus(), cipher != null);
    }

    /**
     * 把探测结果写回 Profile（契约 POST /profiles/{profileId}/verify）。
     *
     * <p>只在该 Profile 版本仍等于探测时的版本时才写回：探测耗时期间如果用户上传了
     * 新版本密文，旧探测结果不能代表新版本。UNKNOWN 不改变状态、不刷新
     * lastVerifiedAt；LOGGED_IN → VALID，LOGIN_REQUIRED → EXPIRED。
     */
    @Transactional
    public ProfileDtos.VerifyProfileResult applyVerifyResult(
            String projectId, String profileId, int probedVersion, String result, long latencyMs) {
        ProfileEntity p = requireOwnedLocked(projectId, profileId);
        Instant now = Instant.now();
        String effective = result;
        ProfileStatus newStatus = p.getStatus();
        if (p.getCurrentVersion() != probedVersion) {
            effective = "UNKNOWN";
        } else if ("LOGGED_IN".equals(result)) {
            newStatus = ProfileStatus.VALID;
        } else if ("LOGIN_REQUIRED".equals(result)) {
            newStatus = ProfileStatus.EXPIRED;
        } else {
            effective = "UNKNOWN";
        }
        if (!"UNKNOWN".equals(effective)) {
            p.setStatus(newStatus);
            p.setLastVerifiedAt(now);
            p.setUpdatedAt(now);
            repo.save(p);
        }
        return new ProfileDtos.VerifyProfileResult(
                p.getId(), p.getCurrentVersion(), effective, p.getStatus().name(),
                now.toEpochMilli(), latencyMs);
    }

    public record VerifySnapshot(
            String profileId,
            int version,
            String profileRef,
            String site,
            ProfileStatus status,
            boolean cipherPresent) {
    }

    private Issued issueRef(ProfileEntity p, Instant now) {
        Instant expiresAt = now.plusSeconds(ProfileRefBackend.TTL_SECONDS);
        byte[] random = new byte[16];
        secureRandom.nextBytes(random);
        String ref = "srf_" + HexFormat.of().formatHex(random);
        refBackend.putRef(ref, p.getId(), p.getCurrentVersion(), p.getKeyVersion(),
                expiresAt.toEpochMilli());
        return new Issued(ref, expiresAt);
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
