package com.minibrowser.server.m6.profile;

/**
 * C5 storageRef 的短期存储后端。
 *
 * <p>M2 的 redeem 实现直接读 {@code m2:ref:<ref>}（payload JSON）并检查
 * {@code m2:ref:<ref>:used}，所以 C5 写出的 ref 必须与它完全同构；不能只在
 * 进程内记一个 map 就当成对接完成。实现可带有无 Redis 时的本地降级，便于
 * 单测/本地起服务，但 Redis 可用时必须写入同一格式。
 */
public interface ProfileRefBackend {

    long TTL_SECONDS = 600L;

    void putRef(String ref, String profileId, long profileVersion, int keyVersion, long expiresAt);

    boolean isRefUsable(String ref);

    void markRefUsed(String ref);
}
