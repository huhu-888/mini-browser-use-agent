package com.minibrowser.server.m2.storage;

import com.minibrowser.server.m6.profile.ProfileEntity;
import com.minibrowser.server.m6.profile.ProfileRepository;
import com.minibrowser.server.m6.profile.ProfileService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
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
 * <p><b>留存策略</b>：临时截图 24h、录像产物 30 天、存证帧（{@code snap-}）永久；
 * 档案登录态密文（{@code profile-<profileId>-v<version>.enc}）<b>不是永久对象</b>：
 * 当前版本在档案存活期间必须保留；被新版本取代的旧版本、以及已软删档案的全部版本，
 * 保留到 {@code profile.retention_until}（删除/被取代后 30 天）到期即删；没有对应档案行的
 * 孤儿 profile 对象按年龄回收（至少保留 30 天）。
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
     * <p>注意 {@code profile-}（C5 登录态密文）<b>不在</b>永久前缀里：它的生命周期由
     * {@code profile.retention_until} 决定，不能按临时对象的 24h 删，也不能永不过期。
     * 旧实现把它当永久前缀，导致 retention_until 到期后密文仍永不回收（保留策略形同虚设）。
     * 写成常量而不是配置，是因为它对应的是契约语义，不是运维口味。
     */
    private static final Set<String> PERMANENT_PREFIXES = Set.of("snap-");

    /** 档案密文对象前缀，与 {@link ProfileCipherStore#KEY_PREFIX} 同源。 */
    private static final String PROFILE_PREFIX = ProfileCipherStore.KEY_PREFIX;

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
    private final ProfileRepository profiles;

    /**
     * 生产构造器：注入 {@link ProfileRepository}，让 profile 密文按 retention_until 精确清理。
     */
    @Autowired
    public ObjectStoreJanitor(ObjectStore store,
                              @Value("${app.m2.objectstore.retention-hours:24}") long retentionHours,
                              @Value("${app.m2.recording.retention-days:30}") long recordingRetentionDays,
                              ProfileRepository profiles) {
        this.store = store;
        this.retentionHours = retentionHours;
        this.recordingRetentionDays = recordingRetentionDays;
        this.profiles = profiles;
    }

    /**
     * 兼容构造器（纯对象存储单测直接用）：没有档案元数据时只能按年龄兜底回收 profile 对象，
     * 不做基于 retention_until 的精确清理。
     */
    public ObjectStoreJanitor(ObjectStore store,
                              @Value("${app.m2.objectstore.retention-hours:24}") long retentionHours,
                              @Value("${app.m2.recording.retention-days:30}") long recordingRetentionDays) {
        this.store = store;
        this.retentionHours = retentionHours;
        this.recordingRetentionDays = recordingRetentionDays;
        this.profiles = null;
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
        // 孤儿 profile 对象（无档案行可查）至少保留 30 天，与软删/被取代后的 retention 对齐。
        Duration longAge = secondAge.compareTo(ProfileService.RETENTION_AFTER_DELETE) >= 0
                ? secondAge : ProfileService.RETENTION_AFTER_DELETE;

        Set<String> keepWhenPurgingTemp = new HashSet<>(PERMANENT_PREFIXES);
        keepWhenPurgingTemp.addAll(RECORDING_PREFIXES);
        // 24h 临时清理绝不碰 profile 密文：它们的去留只由下面的档案留存计划决定。
        keepWhenPurgingTemp.add(PROFILE_PREFIX);

        try {
            int temp = store.cleanupOlderThan(tempAge, keepWhenPurgingTemp);

            // 档案留存计划：保留所有“仍应保留”的 profile key；到期的 key 显式按 key 删除。
            ProfileSweepPlan plan = buildProfilePlan(Instant.now());
            Set<String> keepInLongPass = new HashSet<>(PERMANENT_PREFIXES);
            keepInLongPass.addAll(plan.retainedKeys());

            // 长留存 pass：清理录像产物 + 无主/已到期的 profile 对象（到达 longAge 的孤儿对象）。
            // 仍在保留期内的 profile key 全部列入豁免，绝不会因为“对象年龄大”被误删。
            int recordings = store.cleanupOlderThan(longAge, keepInLongPass);

            int profileDeleted = 0;
            for (String key : plan.expiredKeys()) {
                try {
                    if (store.delete(key)) {
                        profileDeleted++;
                    }
                } catch (RuntimeException e) {
                    // 单个对象删除失败不中断整轮清理，下一轮重试。
                    log.warn("删除过期 profile 密文对象 {} 失败，下一轮重试: {}", key, e.toString());
                }
            }

            int deleted = temp + recordings + profileDeleted;
            if (deleted > 0) {
                // 只在真的删了东西时打 INFO：一小时一条「删了 0 个」会把有用的日志淹掉
                log.info("M2 对象存储清理完成：临时对象 {} 个（>{}h），录像/孤儿对象 {} 个（>{}d），"
                                + "到期 profile 密文 {} 个",
                        temp, retentionHours, recordings, longAge.toDays(), profileDeleted);
            }
        } catch (RuntimeException e) {
            log.warn("M2 对象存储清理失败，下一轮重试: {}", e.toString());
        }
    }

    /**
     * 计算每个 profile 版本对象的去留：
     * <ul>
     *   <li>存活档案（未软删）：currentVersion 的对象永远保留（档案还在用，与年龄无关）；
     *       旧版本 v &lt; currentVersion 保留到 retentionUntil；retentionUntil 为空（历史数据）时
     *       按 updatedAt + 30d 兜底。</li>
     *   <li>已软删档案：全部版本保留到 retentionUntil；retentionUntil 为空时按 deletedAt + 30d 兜底。
     *       到期后全部进入删除集合（软删后密文不可再兑换，剩下一段保留期只供审计/延迟回收）。</li>
     * </ul>
     * 没有档案行对应的 profile-* 对象不列入任何集合：由长留存 pass 按对象年龄（≥30d）回收。
     */
    private ProfileSweepPlan buildProfilePlan(Instant now) {
        Set<String> retained = new HashSet<>();
        List<String> expired = new ArrayList<>();
        if (profiles == null) {
            return new ProfileSweepPlan(retained, expired);
        }
        for (ProfileEntity p : profiles.findAllByOrderByIdAsc()) {
            int current = p.getCurrentVersion();
            if (p.isDeleted()) {
                Instant until = p.getRetentionUntil();
                if (until == null && p.getDeletedAt() != null) {
                    until = p.getDeletedAt().plus(ProfileService.RETENTION_AFTER_DELETE);
                }
                boolean expiredNow = until == null || !until.isAfter(now);
                for (int v = 1; v <= current; v++) {
                    String key = objectKey(p.getId(), v);
                    if (expiredNow) {
                        expired.add(key);
                    } else {
                        retained.add(key);
                    }
                }
                continue;
            }
            // 存活档案：当前版本对象必须保留。
            retained.add(objectKey(p.getId(), current));
            if (current <= 1) {
                continue;
            }
            Instant until = p.getRetentionUntil();
            if (until == null) {
                until = p.getUpdatedAt() == null
                        ? null : p.getUpdatedAt().plus(ProfileService.RETENTION_AFTER_DELETE);
            }
            boolean expiredNow = until == null || !until.isAfter(now);
            for (int v = 1; v < current; v++) {
                String key = objectKey(p.getId(), v);
                if (expiredNow) {
                    expired.add(key);
                } else {
                    retained.add(key);
                }
            }
        }
        return new ProfileSweepPlan(retained, expired);
    }

    private static String objectKey(String profileId, int version) {
        // 与 ProfileCipherStore#keyOf / ProfileStorageService#objectKey 同构。
        return PROFILE_PREFIX + profileId + "-v" + version + ".enc";
    }

    private record ProfileSweepPlan(Set<String> retainedKeys, List<String> expiredKeys) {
    }
}
