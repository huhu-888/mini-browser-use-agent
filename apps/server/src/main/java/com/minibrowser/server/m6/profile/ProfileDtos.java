package com.minibrowser.server.m6.profile;

import java.time.Instant;
import java.util.List;

/**
 * C5 Profile 的 HTTP 请求/响应模型。
 *
 * <p>字段与 `C5-Profile-v0.2` 的 CreateProfileRequest / ProfileMeta / ProfileList
 * 一一对应；不要在这里加 projectId，项目只从 X-Project-Id 取。
 */
public final class ProfileDtos {

    private ProfileDtos() {
    }

    public record CreateProfileRequest(String name, String site) {
    }

    public record ProfileMeta(
            String profileId,
            String profileRef,
            String name,
            String site,
            String status,
            int currentVersion,
            int keyVersion,
            Instant lastVerifiedAt,
            Instant lastUsedAt,
            Instant createdAt,
            Instant updatedAt,
            Instant retentionUntil
    ) {
    }

    public record ProfileList(List<ProfileMeta> items, long total) {
    }

    public record DeleteProfileResponse(String profileId, Instant deletedAt) {
    }
}
