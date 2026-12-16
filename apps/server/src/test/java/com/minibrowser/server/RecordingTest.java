package com.minibrowser.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.RecordingDtos;
import com.minibrowser.server.m2.api.SessionDtos;
import com.minibrowser.server.m2.domain.BrowserSessionEntity;
import com.minibrowser.server.m2.domain.BrowserSessionRepository;
import com.minibrowser.server.m2.recording.RecordingKeys;
import com.minibrowser.server.m2.recording.RecordingManifest;
import com.minibrowser.server.m2.recording.RecordingRegistry;
import com.minibrowser.server.m2.service.RecordingService;
import com.minibrowser.server.m2.storage.LocalFileObjectStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 守住 C4 录像的四条"写错了也照样能跑"的规则。
 *
 * <p>这四条的共同点：错了不会有任何异常，只会让回放**少东西或读不出来**，而少的东西
 * 恰好是"事后唯一能证明当时页面长什么样的东西"：
 * <ul>
 *   <li><b>offsetMs 编进 key</b>：不这么做，进程重启后帧就成了没有时间轴的孤儿文件；</li>
 *   <li><b>分页游标不 +1</b>：+1 会让某天改成"大于等于"时把末条重复返回，翻页永远翻不完；</li>
 *   <li><b>afterOffsetMs 默认 -1</b>：默认 0 又严格大于，会永久丢掉 offsetMs=0 的第一帧；</li>
 *   <li><b>404 是 recording-not-found</b>：返 session-not-found 会让 M4 去重建会话，
 *       而录像本来是能读的。</li>
 * </ul>
 *
 * <p>用真实的 {@link LocalFileObjectStore} + 临时目录，不 mock 存储：这一层的正确性
 * 有一半在"磁盘上到底有什么"上，mock 掉它等于只测了自己写的算术。
 */
class RecordingTest {

    private static final String PROJECT = "prj-1";
    private static final String SESSION = "s-1";
    private static final long READY_AT = 1_700_000_000_000L;

    @TempDir
    Path root;

    private final ObjectMapper json = new ObjectMapper();
    private LocalFileObjectStore store;
    private BrowserSessionRepository repo;
    private RecordingRegistry registry;
    private RecordingService service;

    @BeforeEach
    void setUp() {
        store = new LocalFileObjectStore(root.toString(), "http://localhost:8080/api", 300, "test-secret");
        repo = mock(BrowserSessionRepository.class);
        registry = new RecordingRegistry(store);
        // 留存 30 天、地址 1 小时、默认 2fps —— 和 application.yml 的默认值一致，
        // 用例里写死这几个数是有意的：它们和契约文案绑着，改了就该有用例红。
        service = new RecordingService(repo, store, registry, json, 30, 3600, 2);
    }

    // ------------------------------------------------------------------ key 形状

    @Test
    @DisplayName("帧 key 里编着 offsetMs，且只认自己会话的 key")
    void frameKeyCarriesOffset() {
        assertThat(RecordingKeys.frame(SESSION, 0)).isEqualTo("recf-s-1-000000000.jpg");
        assertThat(RecordingKeys.frame(SESSION, 12_345)).isEqualTo("recf-s-1-000012345.jpg");
        assertThat(RecordingKeys.manifest(SESSION)).isEqualTo("rec-s-1-manifest.json");

        assertThat(RecordingKeys.parseOffset(SESSION, "recf-s-1-000012345.jpg")).hasValue(12_345);
        // 别的会话的 key 一律不认：认了就会把两条录像的时间轴混在一起，
        // 症状是"回放时画面乱跳"，没人会想到是解析层。
        assertThat(RecordingKeys.parseOffset("s-2", "recf-s-1-000012345.jpg")).isEmpty();
        assertThat(RecordingKeys.parseOffset(SESSION, "rec-s-1-manifest.json")).isEmpty();
        assertThat(RecordingKeys.parseOffset(SESSION, "recf-s-1-abc.jpg")).isEmpty();
        // 位数不对也不认：否则 recf-s-1-1.jpg 会被解成 offsetMs=1，和补零的键撞在一起
        assertThat(RecordingKeys.parseOffset(SESSION, "recf-s-1-1.jpg")).isEmpty();
    }

    // ------------------------------------------------------------------ 收尾与清单

    @Test
    @DisplayName("清单里的 startedAt / durationMs 与接口字段同源，frames 就是磁盘上那些帧")
    void finishWritesManifestFromWhatIsOnDisk() throws Exception {
        putFrames(0, 500, 1000);
        BrowserSessionEntity e = session(READY_AT);
        e.setRecordingStatus("RECORDING");

        RecordingService.Finished done = service.finish(e, Instant.ofEpochMilli(READY_AT + 1500))
                .orElseThrow(() -> new AssertionError("RECORDING 状态必须收尾"));

        assertThat(done.ok()).isTrue();
        assertThat(done.frameCount()).isEqualTo(3);
        assertThat(done.durationMs()).isEqualTo(1500);

        RecordingManifest manifest = json.readValue(store.read(done.manifestKey()), RecordingManifest.class);
        assertThat(manifest.version()).isEqualTo(RecordingManifest.VERSION);
        assertThat(manifest.startedAt()).as("零点必须等于 readyAt").isEqualTo(READY_AT);
        assertThat(manifest.durationMs()).as("必须与 Recording.durationMs 同源").isEqualTo(done.durationMs());
        assertThat(manifest.frames()).extracting(RecordingManifest.Frame::offsetMs)
                .containsExactly(0L, 500L, 1000L);
        assertThat(manifest.frames().get(1).frameKey()).isEqualTo("recf-s-1-000000500.jpg");
    }

    @Test
    @DisplayName("durationMs 不小于最后一帧的 offsetMs（契约约束）")
    void durationCoversLastFrame() {
        putFrames(0, 4000);
        BrowserSessionEntity e = session(READY_AT);
        e.setRecordingStatus("RECORDING");

        // stop 的时刻比最后一帧还早 500ms——只可能出现在"拍完、stop 之前"的窗口里
        RecordingService.Finished done = service.finish(e, Instant.ofEpochMilli(READY_AT + 3500))
                .orElseThrow(() -> new AssertionError("RECORDING 状态必须收尾"));

        assertThat(done.durationMs()).isEqualTo(4000);
    }

    @Test
    @DisplayName("0 帧也能收尾成 READY：空清单合法，frameCount 如实为 0")
    void emptyRecordingIsStillReady() {
        BrowserSessionEntity e = session(READY_AT);
        e.setRecordingStatus("RECORDING");

        RecordingService.Finished done = service.finish(e, Instant.ofEpochMilli(READY_AT + 800))
                .orElseThrow(() -> new AssertionError("RECORDING 状态必须收尾"));
        service.applyTo(e, done);

        assertThat(done.ok()).isTrue();
        assertThat(e.getRecordingStatus()).isEqualTo("READY");
        assertThat(e.getRecordingFrameCount()).isZero();
        assertThat(e.getRecordingManifestKey()).isEqualTo("rec-s-1-manifest.json");
    }

    @Test
    @DisplayName("没在录的会话收尾时什么都不做，绝不把 DISABLED 改成 FAILED")
    void finishIsNoOpWhenNotRecording() {
        BrowserSessionEntity e = session(READY_AT);
        e.setRecordingStatus("DISABLED");

        assertThat(service.finish(e, Instant.now())).isEmpty();
        assertThat(e.getRecordingStatus()).isEqualTo("DISABLED");
    }

    // ------------------------------------------------------------------ 分页

    @Test
    @DisplayName("默认 afterOffsetMs=-1 时不丢第一帧（offsetMs=0）")
    void defaultCursorKeepsFirstFrame() {
        givenSessionWithFrames(0, 500, 1000, 1500);

        RecordingDtos.FramesPage page = service.framesByPage(PROJECT, SESSION, -1, 200);

        assertThat(page.items()).extracting(RecordingDtos.Frame::offsetMs)
                .containsExactly(0L, 500L, 1000L, 1500L);
        assertThat(page.hasMore()).isFalse();
        // hasMore=false 时游标字段必须整个消失：给 0 会让调用方以为还有下一页（第一帧就是 0），
        // 于是死循环翻页。序列化之后要能看出这一点，所以断言的是 JSON 而不是对象。
        assertThat(toJson(page)).doesNotContain("nextAfterOffsetMs");
    }

    @Test
    @DisplayName("游标是本页最后一条的 offsetMs 原值，不 +1")
    void cursorIsLastOffsetNotPlusOne() {
        givenSessionWithFrames(0, 500, 1000, 1500);

        RecordingDtos.FramesPage first = service.framesByPage(PROJECT, SESSION, -1, 2);
        assertThat(first.items()).extracting(RecordingDtos.Frame::offsetMs).containsExactly(0L, 500L);
        assertThat(first.nextAfterOffsetMs()).isEqualTo(500L);
        assertThat(first.hasMore()).isTrue();

        RecordingDtos.FramesPage second = service.framesByPage(PROJECT, SESSION, first.nextAfterOffsetMs(), 2);
        // 若实现写成"含边界 + 1"，这里会再次出现 500
        assertThat(second.items()).extracting(RecordingDtos.Frame::offsetMs).containsExactly(1000L, 1500L);
        assertThat(second.hasMore()).isFalse();
        assertThat(second.nextAfterOffsetMs()).isNull();
    }

    @Test
    @DisplayName("offsetMs 超过最后一帧时返回空数组，不是 404")
    void cursorPastEndIsEmptyPage() {
        givenSessionWithFrames(0, 500);

        RecordingDtos.FramesPage page = service.framesByPage(PROJECT, SESSION, 9999, 200);

        assertThat(page.items()).isEmpty();
        assertThat(page.hasMore()).isFalse();
    }

    @Test
    @DisplayName("limit 越界返 400，不静默截断")
    void limitOutOfRangeIsRejected() {
        givenSessionWithFrames(0);

        ApiException tooBig = catchThrowableOfType(
                () -> service.framesByPage(PROJECT, SESSION, -1, 501), ApiException.class);
        assertThat(tooBig.getStatus()).isEqualTo(400);
        assertThat(tooBig.getCode()).isEqualTo("invalid-argument");

        ApiException tooSmall = catchThrowableOfType(
                () -> service.framesByPage(PROJECT, SESSION, -1, 0), ApiException.class);
        assertThat(tooSmall.getCode()).isEqualTo("invalid-argument");

        ApiException badCursor = catchThrowableOfType(
                () -> service.framesByPage(PROJECT, SESSION, -2, 200), ApiException.class);
        assertThat(badCursor.getCode()).isEqualTo("invalid-argument");
    }

    // ------------------------------------------------------------------ 404 / 403 / 留存

    @Test
    @DisplayName("会话行不存在时是 recording-not-found，不是 session-not-found")
    void missingSessionIsRecordingNotFound() {
        when(repo.findById(SESSION)).thenReturn(Optional.empty());

        ApiException ex = catchThrowableOfType(() -> service.get(PROJECT, SESSION), ApiException.class);

        assertThat(ex.getStatus()).isEqualTo(404);
        assertThat(ex.getCode()).isEqualTo("recording-not-found");
    }

    @Test
    @DisplayName("没启用录像时也是 recording-not-found（而不是给一个 DISABLED 空壳）")
    void disabledRecordingIsNotFound() {
        BrowserSessionEntity e = session(READY_AT);
        e.setRecordingEnabled(false);
        e.setRecordingStatus("DISABLED");
        when(repo.findById(SESSION)).thenReturn(Optional.of(e));

        ApiException ex = catchThrowableOfType(() -> service.get(PROJECT, SESSION), ApiException.class);

        assertThat(ex.getCode()).isEqualTo("recording-not-found");
    }

    @Test
    @DisplayName("越权是 403 project-mismatch，不是 404")
    void otherProjectIsForbidden() {
        when(repo.findById(SESSION)).thenReturn(Optional.of(session(READY_AT)));

        ApiException ex = catchThrowableOfType(() -> service.get("prj-other", SESSION), ApiException.class);

        assertThat(ex.getStatus()).isEqualTo(403);
        assertThat(ex.getCode()).isEqualTo("project-mismatch");
    }

    @Test
    @DisplayName("过了 30 天留存期就 404，且**先判留存再签名**")
    void expiredRetentionIsNotFound() {
        long longAgo = Instant.now().minus(Duration.ofDays(31)).toEpochMilli();
        BrowserSessionEntity e = session(longAgo);
        e.setRecordingStatus("READY");
        e.setRecordingManifestKey(RecordingKeys.manifest(SESSION));
        when(repo.findById(SESSION)).thenReturn(Optional.of(e));

        ApiException ex = catchThrowableOfType(() -> service.get(PROJECT, SESSION), ApiException.class);

        assertThat(ex.getStatus()).isEqualTo(404);
        assertThat(ex.getCode()).isEqualTo("recording-not-found");
    }

    @Test
    @DisplayName("READY 时给 1 小时的清单地址，而不是截图那 5 分钟")
    void manifestUrlUsesOneHourTtl() {
        long readyAt = recentReadyAt();
        BrowserSessionEntity e = session(readyAt);
        e.setRecordingStatus("READY");
        e.setRecordingManifestKey(RecordingKeys.manifest(SESSION));
        when(repo.findById(SESSION)).thenReturn(Optional.of(e));

        SessionDtos.Recording r = service.get(PROJECT, SESSION);

        assertThat(r.status()).isEqualTo("READY");
        assertThat(r.startedAt()).isEqualTo(readyAt);
        assertThat(r.retentionUntil()).isEqualTo(readyAt + Duration.ofDays(30).toMillis());
        long exp = expOf(r.manifestUrl());
        assertThat(exp - Instant.now().getEpochSecond())
                .as("清单地址必须是 1 小时档")
                .isBetween(3590L, 3610L);
    }

    @Test
    @DisplayName("RECORDING 期间没有清单地址，但 frameCount 是内存活值")
    void recordingHasNoManifestUrlButLiveFrameCount() {
        long readyAt = recentReadyAt();
        BrowserSessionEntity e = session(readyAt);
        e.setRecordingStatus("RECORDING");
        e.setRecordingFrameCount(0);
        when(repo.findById(SESSION)).thenReturn(Optional.of(e));

        registry.begin(PROJECT, SESSION, Instant.ofEpochMilli(readyAt), 2);
        registry.get(SESSION).commit();
        registry.get(SESSION).commit();

        SessionDtos.Recording r = service.get(PROJECT, SESSION);

        assertThat(r.status()).isEqualTo("RECORDING");
        assertThat(r.manifestUrl()).isNull();
        assertThat(r.frameCount()).isEqualTo(2);
    }

    // ------------------------------------------------------------------ 重启恢复

    @Test
    @DisplayName("启动恢复：READY 的接着录（计数从磁盘接上），终态的补写清单")
    void recoverResumesOrFinalizes() throws Exception {
        String resumed = "s-resumed";
        String orphan = "s-orphan";
        putFrames(resumed, 0, 500, 1000);

        BrowserSessionEntity ready = session(READY_AT);
        ready.setId(resumed);
        ready.setStatus("READY");
        ready.setRecordingStatus("RECORDING");

        BrowserSessionEntity stopped = session(READY_AT);
        stopped.setId(orphan);
        stopped.setStatus("STOPPED");
        stopped.setRecordingStatus("RECORDING");
        stopped.setStoppedAt(Instant.ofEpochMilli(READY_AT + 1200));
        putFrames(orphan, 0, 1100);

        when(repo.findByStatusIn(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(ready, stopped));

        service.recover();

        // 1) 还活着的会话：重新登记，且计数与最后一帧偏移是从目录恢复的，不是从 0 开始
        assertThat(registry.get(resumed)).isNotNull();
        assertThat(registry.get(resumed).frameCount()).isEqualTo(3);
        // due() 用的 lastOffsetMs 也接上了：哪怕传进来的时刻比最后一帧还早（时钟回拨、
        // 或者恢复时少算了一点），也不会撞出重复的 offsetMs
        assertThat(registry.get(resumed).reserveOffset(READY_AT + 200)).isEqualTo(1001);

        // 2) 死在 stop 中途的：补出清单，状态变 READY，且能被接口读到
        assertThat(stopped.getRecordingStatus()).isEqualTo("READY");
        assertThat(stopped.getRecordingManifestKey()).isEqualTo(RecordingKeys.manifest(orphan));
        RecordingManifest manifest =
                json.readValue(store.read(stopped.getRecordingManifestKey()), RecordingManifest.class);
        assertThat(manifest.frames()).extracting(RecordingManifest.Frame::offsetMs)
                .containsExactly(0L, 1100L);
        org.mockito.Mockito.verify(repo).save(stopped);
    }

    // ------------------------------------------------------------------ 收尾与在途帧的原子性 / 存储故障 / fps 恢复

    @Test
    @DisplayName("commitIfActive：deactivate 之后的迟到帧不落盘也不记账；写入抛异常时不记账")
    void commitIfActiveRejectsLateFrameAndDoesNotCountFailedWrite() {
        com.minibrowser.server.m2.recording.RecordingRecorder recorder =
                new com.minibrowser.server.m2.recording.RecordingRecorder(SESSION, PROJECT, Instant.ofEpochMilli(READY_AT), 2);
        byte[] jpeg = "--jpeg--".getBytes(StandardCharsets.UTF_8);

        long off1 = recorder.reserveOffset(READY_AT + 500);
        assertThat(recorder.commitIfActive(
                () -> store.putAt(RecordingKeys.frame(SESSION, off1), jpeg, "image/jpeg"))).isTrue();
        assertThat(recorder.frameCount()).isEqualTo(1);

        long off2 = recorder.reserveOffset(READY_AT + 1000);
        assertThat(catchThrowableOfType(() -> recorder.commitIfActive(() -> {
            throw new IllegalStateException("disk full");
        }), IllegalStateException.class)).hasMessage("disk full");
        assertThat(recorder.frameCount()).as("写入失败不记账").isEqualTo(1);
        assertThat(store.read(RecordingKeys.frame(SESSION, off2))).as("失败的那一帧没有落盘").isNull();

        // 收尾冻结之后，还在截图途中的迟到帧：既不写盘也不记账
        recorder.deactivate();
        long off3 = recorder.reserveOffset(READY_AT + 1500);
        assertThat(recorder.commitIfActive(
                () -> store.putAt(RecordingKeys.frame(SESSION, off3), jpeg, "image/jpeg"))).isFalse();
        assertThat(recorder.frameCount()).isEqualTo(1);
        assertThat(store.read(RecordingKeys.frame(SESSION, off3))).as("收尾后的迟到帧必须被拒绝").isNull();
    }

    @Test
    @DisplayName("收尾与在途帧互斥：closeAndList 等在途帧写完并冻结后，磁盘帧数 = 记账帧数 = 清单帧数")
    void closeAndListWaitsForInFlightFrameAndRejectsLateWrites() throws Exception {
        service.begin(session(READY_AT), 10);
        com.minibrowser.server.m2.recording.RecordingRecorder recorder = registry.get(SESSION);
        assertThat(recorder).isNotNull();
        byte[] jpeg = "--jpeg--".getBytes(StandardCharsets.UTF_8);
        int total = 200;
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger committed = new java.util.concurrent.atomic.AtomicInteger();
        Thread pump = new Thread(() -> {
            started.countDown();
            for (int i = 0; i < total; i++) {
                long offset = recorder.reserveOffset(READY_AT + i);
                boolean ok = recorder.commitIfActive(
                        () -> store.putAt(RecordingKeys.frame(SESSION, offset), jpeg, "image/jpeg"));
                if (ok) {
                    committed.incrementAndGet();
                }
                if (i > 20) {
                    try {
                        Thread.sleep(1);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        });
        pump.start();
        started.await();
        Thread.sleep(10);

        // 模拟 finish：冻结 + 列目录。返回后不应再有任何新帧能写进存储
        List<RecordingManifest.Frame> snapshot = registry.closeAndList(SESSION);
        int countAtClose = snapshot.size();
        pump.join(5000);
        assertThat(pump.isAlive()).as("采帧线程应在 5 秒内结束").isFalse();

        assertThat(countAtClose).as("收尾前应已有帧落盘").isGreaterThan(0);
        assertThat(committed.get()).as("记账帧数必须等于收尾快照帧数（不多不少）").isEqualTo(countAtClose);
        assertThat(recorder.frameCount()).as("recorder.frameCount 与磁盘帧数一致").isEqualTo(countAtClose);
        assertThat(registry.frames(SESSION)).as("收尾之后不再冒出清单之外的迟到帧")
                .extracting(RecordingManifest.Frame::offsetMs)
                .containsExactlyElementsOf(snapshot.stream().map(RecordingManifest.Frame::offsetMs).toList());
    }

    @Test
    @DisplayName("存储不可读时收尾标 FAILED，不写 0 帧 READY 清单")
    void storageUnreadableMarksFailedInsteadOfZeroFrameManifest() throws Exception {
        BrowserSessionEntity e = session(READY_AT);
        e.setRecordingStatus("RECORDING");
        when(repo.findById(SESSION)).thenReturn(Optional.of(e));

        // 根目录被删（空目录可直接删）：list 必须抛运行时异常，而不是返回空列表冒充"0 帧"
        java.nio.file.Files.delete(root);

        RecordingService.Finished done = service.finish(e, Instant.ofEpochMilli(READY_AT + 900))
                .orElseThrow(() -> new AssertionError("RECORDING 状态必须返回收尾结果"));
        service.applyTo(e, done);

        assertThat(done.ok()).isFalse();
        assertThat(done.manifestKey()).isNull();
        assertThat(e.getRecordingStatus()).as("列不出帧只能标 FAILED，不能标 READY").isEqualTo("FAILED");
        assertThat(e.getRecordingManifestKey()).isNull();
    }

    @Test
    @DisplayName("重启恢复保留原 fps：请求 10fps 的会话恢复后仍是 10fps，不回落到默认 2fps")
    void recoverKeepsRequestedFps() {
        BrowserSessionEntity ready = session(READY_AT);
        ready.setStatus("READY");
        ready.setRecordingStatus("RECORDING");
        when(repo.findByStatusIn(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(ready));

        // 首进程：以 10fps 开始录（intervalMs=100），随后"进程重启"
        service.begin(ready, 10);
        assertThat(registry.get(SESSION).intervalMs()).isEqualTo(100L);
        registry.close(SESSION);

        // 新进程：新的 registry + 新的 service（默认 2fps），走启动恢复
        RecordingRegistry restarted = new RecordingRegistry(store);
        RecordingService boot = new RecordingService(repo, store, restarted, json, 30, 3600, 2);
        boot.recover();

        assertThat(restarted.get(SESSION)).as("READY 会话必须恢复登记").isNotNull();
        assertThat(restarted.get(SESSION).intervalMs())
                .as("恢复后必须沿用请求时的 10fps（intervalMs=100），不能回落到默认 2fps（500）")
                .isEqualTo(100L);
    }

    // ------------------------------------------------------------------ 助手

    /** 直接往对象存储里写帧：模拟采帧泵干的事，不启动泵（泵要真 worker）。 */
    private void putFrames(long... offsets) {
        putFrames(SESSION, offsets);
    }

    private void putFrames(String sessionId, long... offsets) {
        byte[] jpeg = "--jpeg--".getBytes(StandardCharsets.UTF_8);
        for (long offset : offsets) {
            store.putAt(RecordingKeys.frame(sessionId, offset), jpeg, "image/jpeg");
        }
    }

    private void givenSessionWithFrames(long... offsets) {
        putFrames(offsets);
        BrowserSessionEntity e = session(recentReadyAt());
        e.setRecordingStatus("RECORDING");
        when(repo.findById(SESSION)).thenReturn(Optional.of(e));
    }

    /**
     * 一小时前就绪。分页与地址这类用例要走完"留存期"那道闸，所以不能用固定时间戳——
     * 一个写死的时间戳在 30 天后会让所有用例一起变红，那种红是噪音，不是回归。
     */
    private static long recentReadyAt() {
        return Instant.now().minus(Duration.ofHours(1)).toEpochMilli();
    }

    private static BrowserSessionEntity session(long readyAtMs) {
        BrowserSessionEntity e = BrowserSessionEntity.newSession();
        e.setId(SESSION);
        e.setProjectId(PROJECT);
        e.setStatus("READY");
        e.setRecordingEnabled(true);
        e.setRecordingMode("KEYFRAMES");
        e.setRecordingStatus("RECORDING");
        e.setViewportWidth(1280);
        e.setViewportHeight(720);
        e.setIdleTimeoutSeconds(600);
        e.setCreatedAt(Instant.ofEpochMilli(readyAtMs));
        e.setReadyAt(Instant.ofEpochMilli(readyAtMs));
        return e;
    }

    private String toJson(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static long expOf(String url) {
        assertThat(url).contains("exp=").contains("&sig=");
        int from = url.indexOf("exp=") + 4;
        return Long.parseLong(url.substring(from, url.indexOf("&sig=")));
    }
}
