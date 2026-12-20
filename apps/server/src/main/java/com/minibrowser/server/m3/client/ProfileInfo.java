package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Profile 元数据，对应 M6 {@code GET /api/profiles/{profileId}} 返回的 {@code ProfileMeta}。
 *
 * <p>M6 实际响应字段：profileId, profileRef, name, site, status, currentVersion, keyVersion,
 * lastVerifiedAt, lastUsedAt, createdAt, updatedAt, retentionUntil（没有 projectId）。
 *
 * <p>{@code profileVersion} 是为方便调用方而提供的兼容别名：M6 响应不带该字段时回退为
 * {@code currentVersion}；若上游确实返回了 {@code profileVersion} 则以它为准。
 *
 * <p>{@code status} 取值：UNVERIFIED / VALID / EXPIRED / LOGGED_OUT。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ProfileInfo(
        String profileId,
        String profileRef,
        String name,
        String site,
        String status,
        Integer currentVersion,
        Integer profileVersion,
        Integer keyVersion,
        Long lastVerifiedAt,
        Long lastUsedAt,
        Long createdAt,
        Long updatedAt,
        Long retentionUntil
) {

    public ProfileInfo {
        if (profileVersion == null) {
            profileVersion = currentVersion;
        }
        if (currentVersion == null && profileVersion != null) {
            currentVersion = profileVersion;
        }
    }
}
