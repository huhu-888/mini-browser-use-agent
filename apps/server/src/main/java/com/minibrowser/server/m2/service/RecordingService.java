package com.minibrowser.server.m2.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.RecordingDtos;
import com.minibrowser.server.m2.api.SessionDtos;
import com.minibrowser.server.m2.domain.BrowserSessionEntity;
import com.minibrowser.server.m2.domain.BrowserSessionRepository;
import com.minibrowser.server.m2.recording.RecordingKeys;
import com.minibrowser.server.m2.recording.RecordingManifest;
import com.minibrowser.server.m2.recording.RecordingRecorder;
import com.minibrowser.server.m2.recording.RecordingRegistry;
import com.minibrowser.server.m2.storage.ObjectStore;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * C4 录像：开始录、收尾写清单、两个查询接口。
 *
 * <h2>一句话架构</h2>
 * <b>对象存储是时间轴的真源</b>，进程内存只记两个数（已录帧数、最后一帧偏移）。
 * 帧的 key 里写着它的 offsetMs（{@link RecordingKeys}），所以清单任何时候都能从
 * "列一遍目录"重算出来——包括进程重启之后。这是为了一件事：**录像不能因为一次发布而变哑**。
 *
 * <h2>为什么时间轴零点是 {@code readyAt}</h2>
 * 契约要求 {@code startedAt} 能被 M3 拿去对齐事件 ts（{@code offsetMs = eventTs - startedAt}）。
 * 这个值必须活得比进程长，而 {@code ready_at} 本来就落库；另开一列
 * {@code recording_started_at} 只会让 {@code schema.sql} 与那条"恰好 31 列"的断言一起改，
 * 换来的还是同一个值（一期录像就是从"会话可用"那一刻开始录）。
 * 真到了 VIDEO 模式需要不同零点的那天，再加列也不迟——那时它有别的语义。
 *
 * <h2>两个查询接口的共同前提</h2>
 * <b>不校验 session 是否存在，只看 recording 字段</b>（契约原文）。本实现里录像字段就长在
 * {@code browser_session} 行上，"recording 记录自带 projectId 冗余列"这条实现约束天然成立——
 * 归属和录像在同一行、同一个 {@code project_id}，不可能是两份能分叉的数据。
 * 代价是行不能被删；一期没有任何代码删会话行（契约里会话终止后长期保留，报告要按它统计）。
 * 所以"session 回收后录像仍可查"成立，而错误码永远是 {@code recording-not-found}，
 * 绝不会冒出 {@code session-not-found}——那会让 M4 以为"该去重建会话"，而录像本来是能读的。
 */
@Service
public class RecordingService {

    private static final Logger log = LoggerFactory.getLogger(RecordingService.class);

    private final BrowserSessionRepository repo;
    private final ObjectStore store;
    private final RecordingRegistry registry;
    private final ObjectMapper json;
    private final int retentionDays;
    private final int presignTtlSeconds;
    private final int defaultFps;

    public RecordingService(BrowserSessionRepository repo,
                            ObjectStore store,
                            RecordingRegistry registry,
                            ObjectMapper json,
                            @Value("${app.m2.recording.retention-days:30}") int retentionDays,
                            @Value("${app.m2.recording.presign-ttl-seconds:3600}") int presignTtlSeconds,
                            @Value("${app.m2.recording.fps:2}") int defaultFps) {
        this.repo = repo;
        this.store = store;
        this.registry = registry;
        this.json = json;
        this.retentionDays = Math.max(1, retentionDays);
        this.presignTtlSeconds = presignTtlSeconds;
        this.defaultFps = defaultFps;
    }

    // ------------------------------------------------------------------ 生命周期

    /**
     * 会话进入 READY 之后开始录。失败**不阻断建会话**：建不出来是能力缺失，
     * 录不了只是少了回放，而后者不该让一次评测跑不起来。
     */
    public void begin(BrowserSessionEntity e, Integer requestedFps) {
        if (!e.isRecordingEnabled() || e.getReadyAt() == null) {
            return;
        }
        int fps = requestedFps == null ? defaultFps : requestedFps;
        try {
            registry.begin(e.getProjectId(), e.getId(), e.getReadyAt(), fps);
            rememberFps(e.getId(), fps);
            log.info("M2 会话 {} 开始录像，fps={}，时间轴零点 {}", e.getId(), fps, e.getReadyAt());
        } catch (RuntimeException ex) {
            log.warn("M2 会话 {} 开始录像失败，本次会话将没有回放: {}", e.getId(), ex.toString());
        }
    }

    /**
     * 断流：之后不再接新帧。单独拆出来是给 {@code stop} 用的——它要在"关浏览器"**之前**
     * 就把泵掐掉，但清单要等到关完之后才写（那时才知道真正的 durationMs）。
     */
    public void freeze(String sessionId) {
        registry.close(sessionId);
    }

    /**
     * 收尾：冻结帧、把清单写出去、算出留存截止。**由 {@code SessionService.stop} 在
     * 关浏览器之前调用**——关掉之后就没有帧源了，顺序反了会丢掉"最后一张"。
     *
     * <p>清单里的 {@code startedAt / durationMs} 与接口返回的同名字段**在这一处一起算出来**，
     * 调用方只能原样落库（{@link #applyTo}），不许自己重算。契约要求两者同源，
     * 而"同源"在代码里的意思就是"只有一个地方算它"。
     */
    public Optional<Finished> finish(BrowserSessionEntity e, Instant stoppedAt) {
        if (!e.isRecordingEnabled() || !"RECORDING".equals(e.getRecordingStatus())) {
            // 空 Optional 而不是一个"ok=false 的 Finished"：后者会被 applyTo 落成 FAILED，
            // 于是一个从没开过录像的会话在 stop 之后会莫名其妙变成"录像失败"。
            return Optional.empty();
        }
        String sessionId = e.getId();
        // 先关泵再算清单：否则"算完清单、还没落库"的那一小段时间里还能冒出一帧，
        // 它既不在清单里、又会让 frameCount 与 frames.length 对不上。
        // closeAndList 在 registry 的同一临界区里完成 close + 列目录：
        // close 会同步等待在途那一帧的"落盘 + 记账"（commitIfActive）结束，
        // 因此这里列出的帧 = 所有已记账的帧，不多一帧（迟到帧会被 active=false 拒绝）也不少一帧。
        List<RecordingManifest.Frame> frames;
        try {
            frames = registry.closeAndList(sessionId);
        } catch (RuntimeException ex) {
            // 列目录失败（存储不可读）：绝不能按 0 帧写一份 READY 清单。标 FAILED 让状态如实反映
            // "这条录像收不了尾"；也不让异常冒出去把 SessionService.stop 的事务整个回滚。
            log.error("M2 会话 {} 录像收尾列帧失败，标 FAILED（不写 0 帧清单）", sessionId, ex);
            long startedAtMs = e.getReadyAt() == null ? stoppedAt.toEpochMilli() : e.getReadyAt().toEpochMilli();
            long durationMs = Math.max(0, stoppedAt.toEpochMilli() - startedAtMs);
            return Optional.of(new Finished(false, null, 0, durationMs, null));
        }
        long startedAtMs = e.getReadyAt() == null ? stoppedAt.toEpochMilli() : e.getReadyAt().toEpochMilli();
        long lastOffset = frames.isEmpty() ? 0 : frames.get(frames.size() - 1).offsetMs();
        // durationMs 不能小于最后一帧的 offsetMs（契约约束），所以取两者的较大值。
        // 两者不等只可能出现在"最后一帧拍完、stop 之前"这几百毫秒里，取大是对的。
        long durationMs = Math.max(Math.max(0, stoppedAt.toEpochMilli() - startedAtMs), lastOffset);

        String manifestKey = RecordingKeys.manifest(sessionId);
        try {
            byte[] body = json.writeValueAsBytes(RecordingManifest.of(startedAtMs, durationMs, frames));
            store.putAt(manifestKey, body, "application/json");
        } catch (IOException | RuntimeException ex) {
            // 清单写不出去 = 这条录像读不了了（帧还在，但没有时间轴）。如实标 FAILED，
            // 不要标 READY——READY 却没有清单，M4 会在渲染那一步拿到一个 404 的清单地址。
            log.error("M2 会话 {} 录像清单写入失败，标 FAILED", sessionId, ex);
            return Optional.of(new Finished(false, null, frames.size(), durationMs, null));
        }
        log.info("M2 会话 {} 录像收尾：{} 帧，时长 {}ms，留存至 {}",
                sessionId, frames.size(), durationMs, retentionUntil(e));
        return Optional.of(new Finished(true, manifestKey, frames.size(), durationMs, retentionUntil(e)));
    }

    /**
     * 把收尾结果落到实体上。**唯一的落库口径**，{@code stop} 与启动恢复都走它：
     * 两条路径各写一份赋值，早晚会出现"重启恢复的录像和正常停的录像字段不一样"。
     */
    public void applyTo(BrowserSessionEntity e, Finished finished) {
        if (!finished.ok()) {
            e.setRecordingStatus("FAILED");
            return;
        }
        e.setRecordingStatus("READY");
        e.setRecordingManifestKey(finished.manifestKey());
        e.setRecordingFrameCount(finished.frameCount());
        e.setRecordingDurationMs(finished.durationMs());
    }

    /**
     * 启动时收拾上一进程留下的摊子。
     *
     * <p>两种残留：
     * <ol>
     *   <li>会话还是 READY、录像还是 RECORDING —— 进程重启了但用户还在用。重新登记，
     *       时间轴从磁盘上已有的帧接着往下走（{@link RecordingRegistry#begin} 会列目录恢复计数）。</li>
     *   <li>会话已经终态、录像还挂在 RECORDING —— 进程在 stop 的中途被杀。补写清单，
     *       让这条录像能被读到，而不是永远停在"正在录"。</li>
     * </ol>
     *
     * <p>整体 try/catch：这段代码在容器启动时跑，**任何失败都不许把服务带不起来**。
     * 最坏结果是"重启前那一刻的录像没自动收尾"，靠一次手动 stop 也能补上。
     *
     * <p><b>前提是会话表持久</b>。默认 profile 用 H2 内存库，重启之后连会话行本身都没了，
     * 这条恢复路径自然什么都扫不到——那不是缺陷，是"内存库重启即全丢"的直接结果。
     * 真跑长任务（验收、评测）用的是 postgres profile，那时这段代码才有意义。
     */
    @PostConstruct
    public void recover() {
        List<BrowserSessionEntity> pending;
        try {
            pending = repo.findByStatusIn(List.of("READY", "STOPPED", "FAILED")).stream()
                    .filter(BrowserSessionEntity::isRecordingEnabled)
                    .filter(x -> "RECORDING".equals(x.getRecordingStatus()))
                    .toList();
        } catch (RuntimeException ex) {
            log.warn("M2 录像恢复扫描失败（不影响启动）: {}", ex.toString());
            return;
        }
        for (BrowserSessionEntity e : pending) {
            try {
                if ("READY".equals(e.getStatus())) {
                    int fps = recoverFps(e.getId());
                    registry.begin(e.getProjectId(), e.getId(), e.getReadyAt(), fps);
                    log.info("M2 会话 {} 重启后接着录像（恢复 fps={}）", e.getId(), fps);
                } else {
                    finish(e, e.getStoppedAt() == null ? Instant.now() : e.getStoppedAt())
                            .ifPresent(f -> applyTo(e, f));
                    repo.save(e);
                    log.info("M2 会话 {} 重启后补写录像清单，状态 {}", e.getId(), e.getRecordingStatus());
                }
            } catch (RuntimeException ex) {
                log.warn("M2 会话 {} 录像恢复失败: {}", e.getId(), ex.toString());
            }
        }
    }

    // ------------------------------------------------------------------ 查询

    /** {@code GET /sessions/{id}/recording}：状态 + 时间轴清单地址。 */
    @Transactional(readOnly = true)
    public SessionDtos.Recording get(String projectId, String sessionId) {
        return recordingOf(loadForRecording(projectId, sessionId));
    }

    /** {@code GET /sessions/{id}/recording/frames}：按 offsetMs 升序分页。 */
    @Transactional(readOnly = true)
    public RecordingDtos.FramesPage framesByPage(String projectId, String sessionId,
                                                  long afterOffsetMs, int limit) {
        // 参数校验放在查库之前：limit=800 是调用方写错了，不该先花一次查询再告诉他。
        // 而且"越界返 400 而不是静默截断"是契约写死的——静默截断会让调用方以为
        // 页大小就是 500，之后每一页的游标都按错误的值推进。
        if (afterOffsetMs < -1) {
            throw new ApiException(400, "invalid-argument",
                    "afterOffsetMs 不能小于 -1（-1 表示从头开始，第一帧的 offsetMs 就是 0）");
        }
        if (limit < 1 || limit > 500) {
            throw new ApiException(400, "invalid-argument",
                    "limit 必须在 1~500 之间，收到 " + limit + "。M2 不静默截断，否则你会按错误的页大小翻页");
        }

        BrowserSessionEntity e = loadForRecording(projectId, sessionId);
        List<RecordingManifest.Frame> all = timeline(e);

        int from = 0;
        while (from < all.size() && all.get(from).offsetMs() <= afterOffsetMs) {
            from++;
        }
        int to = Math.min(all.size(), from + limit);
        List<RecordingManifest.Frame> page = all.subList(from, to);
        boolean hasMore = to < all.size();

        List<RecordingDtos.Frame> items = page.stream()
                .map(f -> new RecordingDtos.Frame(f.offsetMs(), f.frameKey(), presign(f.frameKey())))
                .toList();
        // 游标是"本页最后一条的 offsetMs 原值"，不 +1：严格大于天然跳过末条。
        // 写成 +1 的话，某天有人把条件改成"大于等于"就会把末条重复返回，翻页永远翻不完。
        Long next = hasMore && !page.isEmpty() ? page.get(page.size() - 1).offsetMs() : null;
        return new RecordingDtos.FramesPage(items, next, hasMore);
    }

    /**
     * 会话上那个 {@code recording} 字段的完整版。
     *
     * <p>RECORDING 期间的 {@code frameCount} 取内存活值：契约要求它"实时递增"，
     * 而实体上那个数只在收尾时落一次。
     */
    public SessionDtos.Recording recordingOf(BrowserSessionEntity e) {
        if (!e.isRecordingEnabled()) {
            return null;
        }
        RecordingRecorder live = registry.get(e.getId());
        Integer frameCount = live != null ? live.frameCount() : e.getRecordingFrameCount();
        String manifestKey = e.getRecordingManifestKey();
        String manifestUrl = manifestKey == null ? null : presign(manifestKey);
        String errorMessage = "FAILED".equals(e.getRecordingStatus()) ? failedReason(e) : null;
        return SessionDtos.Recording.of(e, frameCount, retentionUntil(e), manifestUrl, errorMessage);
    }

    /** 留存截止。没有时间轴零点（还在 CREATING）时返回 null，谈不上"留到哪天"。 */
    public Instant retentionUntil(BrowserSessionEntity e) {
        if (!e.isRecordingEnabled()) {
            return null;
        }
        Instant base = e.getReadyAt() != null ? e.getReadyAt() : e.getStoppedAt();
        return base == null ? null : base.plus(Duration.ofDays(retentionDays));
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 记住本次录制的 fps，重启恢复时据此续录。否则恢复路径只能拿到 {@code defaultFps}，
     * 一条按 10fps 录的录像重启后会变成 2fps，时间轴的帧间隔突变。
     * 写失败不影响本次录制（最坏是重启后按默认值续录）。
     */
    private void rememberFps(String sessionId, int fps) {
        try {
            byte[] body = json.writeValueAsBytes(java.util.Map.of("fps", fps));
            store.putAt(RecordingKeys.meta(sessionId), body, "application/json");
        } catch (IOException | RuntimeException ex) {
            log.warn("M2 会话 {} 记录录像 fps 失败: {}", sessionId, ex.toString());
        }
    }

    /** 读回 begin 时记住的 fps；没有记录（旧数据）或读不出来时退回 defaultFps。 */
    private int recoverFps(String sessionId) {
        try {
            byte[] raw = store.read(RecordingKeys.meta(sessionId));
            if (raw == null) {
                return defaultFps;
            }
            JsonNode node = json.readTree(raw);
            int fps = node.path("fps").asInt(defaultFps);
            if (fps < 1 || fps > 10) {
                return defaultFps;
            }
            return fps;
        } catch (IOException | RuntimeException ex) {
            log.warn("M2 会话 {} 读取录像 fps 失败，按默认 {} 续录: {}", sessionId, defaultFps, ex.toString());
            return defaultFps;
        }
    }

    /**
     * 按 {@code /recording} 的口径取会话：**404 一律是 recording-not-found**。
     *
     * <p>先判归属再判有没有录像：契约 403 的定义是"录像不属于本次 X-Project-Id"，
     * 而"这个 id 存不存在"对调用方没有可执行的区别——猜对了也读不到。
     */
    private BrowserSessionEntity loadForRecording(String projectId, String sessionId) {
        BrowserSessionEntity e = repo.findById(sessionId).orElse(null);
        if (e == null) {
            throw notFound("这个 sessionId 下没有录像记录（会话不存在，或从未启用录像）");
        }
        if (!projectId.equals(e.getProjectId())) {
            throw new ApiException(403, "project-mismatch",
                    "该录像不属于项目 " + projectId + "。这是越权，不要重试");
        }
        if (!e.isRecordingEnabled() || e.getRecordingStatus() == null
                || "DISABLED".equals(e.getRecordingStatus())) {
            throw notFound("这个会话没有启用录像（recording.enabled=false），没有可回放的产物");
        }
        Instant until = retentionUntil(e);
        if (until != null && Instant.now().isAfter(until)) {
            throw notFound("录像已过 " + retentionDays + " 天留存期（截止 " + until + "），对象已被清理");
        }
        return e;
    }

    /**
     * 时间轴从哪来：有清单读清单，没清单（还在录）就列帧目录。
     *
     * <p>不缓存清单内容。它可能几百 KB，但读它的人一天也没几个；而缓存引入的失效逻辑
     * 会让"清单更新了、缓存还旧的"变成一个新的排查方向——这类 bug 的表现是
     * "回放少最后几秒"，最难归因。
     */
    private List<RecordingManifest.Frame> timeline(BrowserSessionEntity e) {
        String manifestKey = e.getRecordingManifestKey();
        if (manifestKey == null) {
            return registry.frames(e.getId());
        }
        byte[] raw = store.read(manifestKey);
        if (raw == null) {
            // 清单在、对象没了：只能是被清理器带走了，或者从没写成功过。
            // 按 404 recording-not-found 说，别返一个 500——这不是"服务坏了"。
            throw notFound("录像清单对象已不存在（可能已被清理），这条录像不可回放");
        }
        try {
            return json.readValue(raw, RecordingManifest.class).frames();
        } catch (IOException ex) {
            log.error("M2 会话 " + e.getId() + " 录像清单解析失败（" + raw.length + " 字节）", ex);
            throw new ApiException(500, "internal",
                    "录像清单损坏，无法解析。请记录 sessionId=" + e.getId() + " 报给 M2");
        }
    }

    /**
     * 一期录像失败的成因只有一个：会话本身没起来。原因就写在 {@code fail_code} 里，
     * 所以不新增列、也不另存一份文案——两份描述同一件事的字段，早晚会有一份是过期的。
     *
     * <p>帧写不进去（磁盘满、worker 中途没了）**不标 FAILED**：丢几格还能回放，
     * 标了 FAILED 等于让 M4 连时间轴都不去读。真一帧都没录到时清单是空数组，
     * 契约允许，而 {@code frameCount=0} 会如实说出来。
     */
    private static String failedReason(BrowserSessionEntity e) {
        String code = e.getFailCode() == null ? "会话未能启动" : e.getFailCode();
        return "录像不可用：会话未能启动（" + code + "），没有产生任何帧";
    }

    /** 签一个地址。签名失败不能让整个查询 500——降级成"没有地址"，状态字段仍然是对的。 */
    private String presign(String key) {
        try {
            return store.url(key, presignTtlSeconds);
        } catch (RuntimeException ex) {
            log.warn("M2 对象 {} 签发地址失败: {}", key, ex.toString());
            return null;
        }
    }

    private static ApiException notFound(String message) {
        // 契约点名要 recording-not-found，**不是** session-not-found：后者会让 M4 去重建会话，
        // 而它真正该做的是"这条录像没了，换一条或接受没有回放"。
        return new ApiException(404, "recording-not-found", message);
    }

    /**
     * 收尾结果。
     *
     * @param ok 清单是否写成功。false 时调用方要把 {@code recording_status} 落成 FAILED
     */
    public record Finished(boolean ok, String manifestKey, int frameCount, long durationMs,
                           Instant retentionUntil) {
    }
}
