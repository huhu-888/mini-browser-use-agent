package com.minibrowser.server.m6.profile;

import com.minibrowser.server.m2.api.ApiException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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

    private final ProfileRepository repo;

    public ProfileService(ProfileRepository repo) {
        this.repo = repo;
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
        ProfileEntity p = requireOwned(projectId, profileId);
        if (p.isDeleted()) {
            return p.getDeletedAt();
        }
        Instant now = Instant.now();
        p.setDeletedAt(now);
        p.setUpdatedAt(now);
        repo.save(p);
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
