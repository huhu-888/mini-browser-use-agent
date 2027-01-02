package com.minibrowser.server.m3.client;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

// profileVersion 是为方便调用方而提供的兼容别名：M6 响应不带该字段时回退为currentVersion；若上游确实返回了 profileVersion 则以它为准。
@JsonIgnoreProperties(ignoreUnknown = true) public record ProfileInfo(String profileId, String profileRef, String name,
        String site, String status, Integer currentVersion, Integer profileVersion, Integer keyVersion, Long lastVerifiedAt,
        Long lastUsedAt, Long createdAt, Long updatedAt, Long retentionUntil) {
    public ProfileInfo {
        if (profileVersion == null) profileVersion = currentVersion;
        if (currentVersion == null && profileVersion != null) currentVersion = profileVersion;
    }
}
