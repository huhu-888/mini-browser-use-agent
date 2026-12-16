package com.minibrowser.server.m2.storage;

/**
 * 一次性 {@code storageRef} 的短期存放。
 *
 * <p><b>为什么用 Redis 而不建表</b>：{@code storageRef} 的寿命是 600 秒，且只用一次。
 * 为它建一张表，意味着这张表里 99% 的时间都是过期数据，还要配一个清理任务把过期行删掉——
 * 而 Redis 的 TTL 天生就是干这个的。更关键的是"一次性"要原子：并发两次兑换只能有一个成功，
 * 建表就得靠 {@code UPDATE ... WHERE consumed=0} 去抢，还得处理抢输的那一方返什么。
 * {@code SETNX} 一行就能表达同一件事。
 *
 * <p><b>为什么把 payload 和"已消费"标记分成两个 key</b>：{@code SETNX} 只能回答
 * "这次是我赢了还是别人赢了"，它不能同时把内容取走。要在一个 key 上既抢占又取值，
 * 得用 Redis 6.2 的 {@code GETDEL}。用两个 key（{@code m2:ref:<ref>} 存内容、
 * {@code m2:ref:<ref>:used} 存标记）的好处是两种命令都能用、任何 Redis 版本都跑得通，
 * 代价是多一次往返——对一条 600 秒寿命、量级是每会话一次的接口不值得优化。
 *
 * <p>两个 key 都挂 600 秒 TTL：过期后自然消失，不需要任何清理任务。标记 key 存在的意义
 * 不只是"防重放"，也是一条可查的痕迹——日志里同时看到 ref 与 claim 时间，就能判断
 * 是 worker 重试了，还是有人在猜 ref。
 */
public interface StorageRefStore {

    /** ref 的有效期。契约 {@code StorageRefResponse.expiresAt} 写的是 TTL 600s，改这里必须同步契约。 */
    long TTL_SECONDS = 600;

    /**
     * ref 指向的内容。
     *
     * <p>只放三个字段，**不放 key**：key 由 {@code profileId + version} 推导出来
     * （见 {@link ProfileCipherStore#keyOf}），存进来就会有两个来源，某天其中一个没改就悄悄错了。
     *
     * @param profileId       {@code prof_} 开头的档案 id
     * @param profileVersion  签发时的版本号；worker 拿到密文后要按这个版本对回去
     * @param keyVersion      加密用的密钥版本，worker 解密前要按它选密钥
     */
    record Payload(String profileId, long profileVersion, int keyVersion) {
    }

    /** 写入一份内容，覆盖同 ref 的旧值。TTL 从现在起算 600 秒。 */
    void put(String ref, Payload payload);

    /**
     * 抢占这个 ref。**并发安全**：同一 ref 无论多少次并发调用，只有一次返回 {@code true}。
     *
     * <p>返回 {@code false} 表示"已经被消费过"——调用方应返 410 {@code storage-ref-consumed}，
     * 且**不能**回传任何密文。这是 fail-closed：抢占成功但后续读内容失败的那次，
     * ref 也被烧掉了，不会出现"重试一次就绕过一次性"的缝。
     */
    boolean claim(String ref);

    /** 取内容。key 不存在、已过期、内容解不出来，一律返回 {@code null}。 */
    Payload get(String ref);
}
