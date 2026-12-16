package com.minibrowser.server.m6.profile;

import com.minibrowser.server.m2.api.ApiException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * C5 Profile 的业务层：项目隔离、状态机入口、元信息读写。
 *
 * <p>本阶段只做 CRUD；storage/加密/worker 在后续 ProfileStorageService 接入。
 * 所有按 id 的查询都必须同时校验 projectId，避免跨项目读别人的档案。
 */
@Service
public class ProfileService {

    /**
     * 软删后元数据/密文对象的保留期：契约 ProfileMeta.retentionUntil 写明
     * 「被取代/删除后 30d」。到期后由 M2 ObjectStoreJanitor 回收对象。
     */
    public static final Duration RETENTION_AFTER_DELETE = Duration.ofDays(30);

    private final ProfileRepository repo;
    private final ProfileLoadBindingRepository bindings;
    private final ProfileRefBackend refBackend;

    public ProfileService(
            ProfileRepository repo,
            ProfileLoadBindingRepository bindings,
            ProfileRefBackend refBackend) {
        this.repo = repo;
        this.bindings = bindings;
        this.refBackend = refBackend;
    }

    @Transactional
    public ProfileDtos.ProfileMeta create(String projectId, ProfileDtos.CreateProfileRequest req) {
        if (req == null || req.name() == null || req.name().isBlank()) {
            throw new ApiException(400, "invalid-argument", "name 不能为空");
        }
        String name = req.name().trim();
        if (name.length() > 128) {
            throw new ApiException(400, "invalid-argument", "name 最长 128 个字符");
        }
        if (repo.existsByProjectIdAndNameAndDeletedAtIsNull(projectId, name)) {
            throw new ApiException(400, "invalid-argument", "同项目下已有同名 Profile");
        }

        ProfileEntity p = new ProfileEntity();
        String id = "prof_" + UUID.randomUUID().toString().replace("-", "");
        p.setId(id);
        p.setProjectId(projectId);
        p.setName(name);
        p.setSite(req.site());
        p.setStatus(ProfileStatus.UNVERIFIED);
        p.setCurrentVersion(1);
        p.setKeyVersion(1);
        p.setProfileRef("prf_" + id + "@v1");
        p.setCreatedAt(Instant.now());
        p.setUpdatedAt(Instant.now());
        return toMeta(repo.save(p));
    }

    @Transactional(readOnly = true)
    public ProfileDtos.ProfileList list(String projectId) {
        List<ProfileEntity> rows =
                repo.findByProjectIdAndDeletedAtIsNullOrderByUpdatedAtDesc(projectId);
        return new ProfileDtos.ProfileList(rows.stream().map(ProfileService::toMeta).toList(), rows.size());
    }

    @Transactional(readOnly = true)
    public ProfileDtos.ProfileMeta get(String projectId, String profileId) {
        ProfileEntity p = requireOwned(projectId, profileId);
        if (p.isDeleted()) {
            throw new ApiException(410, "profile-deleted", "Profile 已删除");
        }
        return toMeta(p);
    }

    /**
     * 软删：写 deletedAt，profileId 永不复用。
     *
     * <p>DELETE 是幂等的：成功删除与重复删除均返回 204；重复删除直接返回原
     * deletedAt，不抛 410。调用方刷新列表即可，不需要把“已删”当异常。
     */
    @Transactional
    public Instant delete(String projectId, String profileId) {
        // 与 load/updateStorage/observe 一样先拿行锁：避免删除与并发 load 签发新 ref 交错。
        // 如果 load 先拿到锁，它签发的 ref 已写入 binding 行，这里能一起吊销；如果删除先拿锁，
        // load 随后看到 deletedAt 直接 410，不会再签发。
        ProfileEntity p = repo.findWithLockById(profileId)
                .orElseThrow(() -> new ApiException(404, "profile-not-found", "Profile 不存在"));
        if (!projectId.equals(p.getProjectId())) {
            throw new ApiException(403, "project-mismatch", "Profile 不属于当前项目");
        }
        if (p.isDeleted()) {
            return p.getDeletedAt();
        }
        Instant now = Instant.now();
        p.setDeletedAt(now);
        p.setUpdatedAt(now);
        Instant keepUntil = now.plus(RETENTION_AFTER_DELETE);
        if (p.getRetentionUntil() != null && p.getRetentionUntil().isAfter(keepUntil)) {
            keepUntil = p.getRetentionUntil();
        }
        p.setRetentionUntil(keepUntil);
        repo.save(p);

        // 吊销该档案所有版本、所有会话已签发的 storageRef，并删除绑定行：
        //  1) load 复用判断里 refBackend.isRefUsable 变为 false；
        //  2) M2 redeem 读不到 payload（或 claim 失败）→ 契约 410，密文不可再兑换；
        //  3) 清掉绑定行后，即使同名档案 ID 不存在复用，也不会把旧 ref 当“仍活跃”返回。
        // 密文对象本身不在这里同步删除（ObjectStore 没有按 key 删除的接口），
        // 由 retentionUntil 到期后的 janitor 回收；在此之前 ref 已全部吊销。
        List<ProfileLoadBindingEntity> rows =
                bindings.findByProfileRefStartingWith(ProfileStorageService.PROFILE_REF_PREFIX + profileId + "@v");
        for (ProfileLoadBindingEntity row : rows) {
            if (row.getStorageRef() != null && !row.getStorageRef().isBlank()) {
                refBackend.revokeRef(row.getStorageRef());
            }
        }
        bindings.deleteAll(rows);
        return now;
    }

    private ProfileEntity requireOwned(String projectId, String profileId) {
        ProfileEntity p = repo.findById(profileId)
                .orElseThrow(() -> new ApiException(404, "profile-not-found", "Profile 不存在"));
        if (!projectId.equals(p.getProjectId())) {
            // 全组锁定：跨项目统一 403 project-mismatch，不返 404。
            // 404 会让调用方误以为“Profile 被删了”，而不是“不属于你”。
            throw new ApiException(403, "project-mismatch", "Profile 不属于当前项目");
        }
        return p;
    }

    static ProfileDtos.ProfileMeta toMeta(ProfileEntity p) {
        return new ProfileDtos.ProfileMeta(
                p.getId(),
                p.getProfileRef(),
                p.getName(),
                p.getSite(),
                p.getStatus().name(),
                p.getCurrentVersion(),
                p.getKeyVersion(),
                toMillis(p.getLastVerifiedAt()),
                toMillis(p.getLastUsedAt()),
                toMillis(p.getCreatedAt()),
                toMillis(p.getUpdatedAt()),
                toMillis(p.getRetentionUntil())
        );
    }

    private static Long toMillis(Instant value) {
        return value == null ? null : value.toEpochMilli();
    }
}
