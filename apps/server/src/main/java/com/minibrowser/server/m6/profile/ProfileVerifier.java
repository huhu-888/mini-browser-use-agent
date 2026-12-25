package com.minibrowser.server.m6.profile;

import org.springframework.stereotype.Service;

/**
 * C5 POST /profiles/{profileId}/verify 的编排。
 *
 * <p>先读快照（短事务），再在事务外跑真实探测（可能起一次 M2 会话并等待页面加载），
 * 最后用带版本校验的写回更新 Profile 状态。这样探测的耗时不会占住数据库连接和行锁。
 */
@Service
public class ProfileVerifier {

    private final ProfileStorageService storage;
    private final ProfileProbe probe;

    public ProfileVerifier(ProfileStorageService storage, ProfileProbe probe) {
        this.storage = storage;
        this.probe = probe;
    }

    public ProfileDtos.VerifyProfileResult verify(String projectId, String profileId) {
        long started = System.nanoTime();
        ProfileStorageService.VerifySnapshot snap = storage.snapshotForVerify(projectId, profileId);

        String result;
        if (!snap.cipherPresent() || snap.site() == null || snap.site().isBlank()) {
            result = ProfileProbe.Outcome.UNKNOWN.name();
        } else if (snap.status() == ProfileStatus.EXPIRED
                || snap.status() == ProfileStatus.LOGGED_OUT) {
            result = ProfileProbe.Outcome.LOGIN_REQUIRED.name();
        } else {
            String purpose = snap.status() == ProfileStatus.UNVERIFIED ? "verify" : "run";
            result = probe.probe(
                    projectId, snap.profileId(), snap.profileRef(),
                    snap.version(), snap.site(), purpose).name();
        }

        long latencyMs = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
        return storage.applyVerifyResult(projectId, profileId, snap.version(), result, latencyMs);
    }
}
