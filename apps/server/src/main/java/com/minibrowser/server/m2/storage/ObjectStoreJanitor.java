package com.minibrowser.server.m2.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Set;

/**
 * 定时把过期的截图对象删掉。
 *
 * <p>**为什么这件事必须有人做**：契约里 {@code Screenshot.key} 写「24h 生命周期」、
 * {@code /media/{key}} 的 404 写「已过 24h 生命周期被清理」。如果代码里没人删，
 * 这两句话就是假的——M3 会按「24 小时后查不到」设计回查逻辑，等 Week2 真去查历史
 * 才发现文件还在（或者反过来，我们某天补上删除、他们的历史全断）。
 * 契约承诺了回收，就得有回收的代码，光写文档不算。
 *
 * <p>**为什么是 1 小时跑一次、而不是 24 小时跑一次**：真正要保证的是「不会无限增长」，
 * 不是「第 24 小时那一刻必须精确消失」。跑得比生命周期密，单次要删的量就小，
 * 不会出现"每天某一刻磁盘抖动一下"；而且某一次跑失败（磁盘忙、文件被占），
 * 一小时内还会再试，不用等到明天。
 *
 * <p>**不在启动时立刻跑**：{@code initialDelay} 给 5 分钟，避开启动高峰——
 * 启动那几秒是容器最容易被人盯着的时刻，没必要跟它抢磁盘 IO。
 *
 * <p>**异常必须自己吞掉**：{@code @Scheduled} 的方法抛异常，Spring 会记日志并继续
 * 下一次调度，但异常一路冒到默认处理器会打一大堆堆栈。清理失败不是故障，
 * 下一轮再来就是——所以这里 catch 住、只记一行 warn。
 *
 * <p><b>三档留存</b>：临时截图 24h、录像产物 30 天、存证帧（{@code snap-}）永久。
 * 三档不是三个配置项堆在一起，而是"删两次、每次带不同的豁免前缀"（见 {@link #purgeExpired}）。
 */
@Component
public class ObjectStoreJanitor {

    private static final Logger log = LoggerFactory.getLogger(ObjectStoreJanitor.class);

    /**
     * 永不清理的 key 前缀。
     *
     * <p>{@code snap-}：存证帧（C4 {@code /snapshots}）的 key 形如
     * {@code snap-<sessionId>-<label>-<uuid>.jpg}，按契约要「永久保留」。
     *
     * <p>{@code profile-}：C5 登录态密文，形如 {@code profile-<profileId>-v<version>.enc}。
     * **这一条漏了会静默删掉用户的登录态**——它和临时截图落在同一个目录里，
     * 本清理器默认按 24 小时删，而密文的生命周期由 {@code profile.retention_until} 决定，
     * 跟对象年龄毫无关系。表现是：今天建好的档案，明天 worker 兑换时报 410
     * {@code storage-ref-invalid}，而人只会去查 ref 是不是过期了。
     *
     * <p>写成常量而不是配置，是因为它对应的是契约语义，不是运维口味：
     * 把它配成可关的开关，等于给了"某天有人改个环境变量就把全组证据 / 全部登录态删光"的机会。
     */
    private static final Set<String> PERMANENT_PREFIXES = Set.of("snap-", ProfileCipherStore.KEY_PREFIX);

    /**
     * 录像产物的 key 前缀：帧 {@code recf-<sid>-<offset>.jpg}、清单 {@code rec-<sid>-manifest.json}。
     *
     * <p>为什么必须在这里显式列出来：契约给录像承诺的是"30 天留存"，而本清理器默认按
     * {@code retention-hours}(24h) 删。少了这一条，录像会在第 24 小时被静默删掉——
     * 不报错、不报警，等到有人点开一份昨天的录像回放才发现全是裂图。
     */
    private static final Set<String> RECORDING_PREFIXES = Set.of("rec-", "recf-");

    private final ObjectStore store;
    private final long retentionHours;
    private final long recordingRetentionDays;

    public ObjectStoreJanitor(ObjectStore store,
                              @Value("${app.m2.objectstore.retention-hours:24}") long retentionHours,
                              @Value("${app.m2.recording.retention-days:30}") long recordingRetentionDays) {
        this.store = store;
        this.retentionHours = retentionHours;
        this.recordingRetentionDays = recordingRetentionDays;
    }

    /**
     * 两档留存，跑两遍。
     *
     * <p><b>为什么不给 {@code ObjectStore} 加一个"按前缀指定不同保留时长"的接口</b>：
     * 那会为了两个配置值去改一层已经被 MinIO/本地两套实现依赖的形状。留存策略是配置，
     * 不是接口——同一个 {@code cleanupOlderThan(maxAge, keepPrefixes)} 调两次就能表达
     * "临时 24h、录像 30 天、存证永久"这三档，而且切到 MinIO 时（lifecycle rule）
     * 那边本来也是按前缀配规则，语义一一对应。
     *
     * <p>第二遍的年龄取 {@code max(录像天数, 临时小时数)}：万一有人把录像留存配得比
     * 临时对象还短（30 天 vs 40 天），第二遍也不会提前删掉那些"本来该按更长时长保留"的对象。
     * 宁可多留，也不要让一个配置矛盾变成一次静默的数据丢失。
     */
    @Scheduled(
            initialDelayString = "${app.m2.objectstore.cleanup-initial-delay-ms:300000}",
            fixedDelayString = "${app.m2.objectstore.cleanup-interval-ms:3600000}")
    public void purgeExpired() {
        Duration tempAge = Duration.ofHours(retentionHours);
        Duration recordingAge = Duration.ofDays(Math.max(1, recordingRetentionDays));
        Duration secondAge = recordingAge.compareTo(tempAge) >= 0 ? recordingAge : tempAge;

        Set<String> keepWhenPurgingTemp = new java.util.HashSet<>(PERMANENT_PREFIXES);
        keepWhenPurgingTemp.addAll(RECORDING_PREFIXES);

        try {
            int temp = store.cleanupOlderThan(tempAge, keepWhenPurgingTemp);
            int recordings = store.cleanupOlderThan(secondAge, PERMANENT_PREFIXES);
            int deleted = temp + recordings;
            if (deleted > 0) {
                // 只在真的删了东西时打 INFO：一小时一条「删了 0 个」会把有用的日志淹掉
                log.info("M2 对象存储清理完成：临时对象 {} 个（>{}h），录像对象 {} 个（>{}d）",
                        temp, retentionHours, recordings, secondAge.toDays());
            }
        } catch (RuntimeException e) {
            log.warn("M2 对象存储清理失败，下一轮重试: {}", e.toString());
        }
    }
}
