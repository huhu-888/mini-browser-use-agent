package com.minibrowser.server.m6.profile;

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
            Long lastVerifiedAt,
            Long lastUsedAt,
            Long createdAt,
            Long updatedAt,
            Long retentionUntil
    ) {
    }

    public record ProfileList(List<ProfileMeta> items, long total) {
    }

    /** C5 loadProfile 的响应；时间戳为 UTC epoch milliseconds。 */
    public record StorageRefResponse(
            String profileId,
            long profileVersion,
            String storageRef,
            long expiresAt,
            String status
    ) {
    }

    /** C5 verifyProfile 的响应；result 是探测结果，profileStatus 是写回后的状态。 */
    public record VerifyProfileResult(
            String profileId,
            long profileVersion,
            String result,
            String profileStatus,
            long checkedAt,
            long latencyMs
    ) {
    }

    /** C5 reportProfileObservation 的响应。 */
    public record ProfileObservationAck(boolean stored, String profileStatus) {
    }
}
