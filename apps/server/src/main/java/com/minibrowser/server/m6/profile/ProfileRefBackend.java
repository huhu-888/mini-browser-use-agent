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

    /**
     * 主动吊销一个 storageRef：标记已消费并删除 payload。
     *
     * <p>与 {@link #markRefUsed(String)} 的区别是这里用于"档案已删除/被新 ref 取代"等
     * 管理动作：必须先写 {@code :used} 标记再删 payload，这样即使 redeem 在删 payload
     * 之前已经读到了 payload，它随后的 claim（SETNX {@code :used}）也会失败并返回
     * 410 storage-ref-consumed，而不是继续兑换出密文。对不存在的 ref 调用是幂等的。
     */
    void revokeRef(String ref);
}
