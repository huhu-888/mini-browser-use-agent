package com.minibrowser.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m2.api.ActDtos;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.ControlDtos;
import com.minibrowser.server.m2.api.SnapshotDtos;
import com.minibrowser.server.m2.domain.BrowserSessionEntity;
import com.minibrowser.server.m2.domain.BrowserSessionRepository;
import com.minibrowser.server.m2.service.ObservationRegistry;
import com.minibrowser.server.m2.service.RecordingService;
import com.minibrowser.server.m2.service.SessionService;
import com.minibrowser.server.m2.storage.MediaOwnership;
import com.minibrowser.server.m2.storage.ObjectStore;
import com.minibrowser.server.m2.worker.WorkerGateway;
import com.minibrowser.server.m2.ws.WsConnectionRegistry;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 守住 C2 三件套（control / act / snapshots）里**最容易被"顺手优化"掉**的那几条规则。
 *
 * <p>这些规则有个共同点：写错了不会让任何一段正常流程失败。版本 CAS 放宽一点、
 * observationId 不校验、控制权不判、白名单少一个点，所有 demo 都能跑通，
 * 只有真出问题时（同一会话被两个人同时操作、agent 拿旧 ref 点进别的页面、
 * 导航被绕过访问到白名单外的站点）才会暴露，而那时已经查不清了。
 *
 * <p>**不用 {@code @SpringBootTest}**：这里验证的是状态机判断，不是数据库映射。
 * 起一个带 H2 的上下文要两秒，而且会把"哪条规则错了"淹在一堆启动日志里。
 */
class SessionActControlTest {

    private static final String PROJECT = "prj-1";
    private static final String SESSION = "s-1";

    private BrowserSessionRepository repo;
    private WorkerGateway worker;
    private com.minibrowser.server.m6.profile.ProfileStorageService profileStorage;
    private ObjectStore store;
    private ObservationRegistry observations;
    private SessionService service;

    @BeforeEach
    void setUp() {
        repo = mock(BrowserSessionRepository.class);
        worker = mock(WorkerGateway.class);
        // 绝大多数用例走匿名会话，不会碰它；只有"建会话时向 C5 取 ref"那几条会用。
        // 用 mock 而不是真实现：真实现要 Redis + 对象存储 + profile 表三件套，
        // 而这里要证的是"M2 有没有按契约去要、要到了有没有往下传"。
        profileStorage = mock(com.minibrowser.server.m6.profile.ProfileStorageService.class);
        store = mock(ObjectStore.class);
        // 这几个用例不关心录像，但 SessionService 的构造器要它。列目录给个空表：
        // Mockito 对 List 返回值默认给 null，而 RecordingRegistry 会直接遍历它。
        when(store.list(anyString())).thenReturn(java.util.List.of());
        observations = new ObservationRegistry();
        RecordingService recordings = new RecordingService(repo, store,
                new com.minibrowser.server.m2.recording.RecordingRegistry(store),
                new ObjectMapper(), 30, 3600, 2);
        service = new SessionService(repo, worker, store, new MediaOwnership(store), observations, recordings,
                new WsConnectionRegistry(new ObjectMapper(), 8), profileStorage, new ObjectMapper(),
                4, 70, 85, 300);
    }

    /** 一个 READY、AGENT 持有、version=3 的会话——大多数用例的起点。 */
    private BrowserSessionEntity readySession() {
        BrowserSessionEntity e = BrowserSessionEntity.newSession();
        e.setId(SESSION);
        e.setProjectId(PROJECT);
        e.setStatus("READY");
        e.setControlHolder("AGENT");
        e.setControlVersion(3);
        e.setControlChangedAt(Instant.now());
        e.setViewportWidth(1280);
        e.setViewportHeight(720);
        e.setAllowedDomains("[\"example.com\"]");
        e.setRecordingEnabled(false);
        e.setIdleTimeoutSeconds(600);
        e.setCreatedAt(Instant.now());
        when(repo.findById(SESSION)).thenReturn(Optional.of(e));
        return e;
    }

    private static ActDtos.ActRequest click(int expectedVersion, String observationId) {
        return new ActDtos.ActRequest("click", observationId, 0, null,
                null, null, null, null, null, null, null, expectedVersion);
    }

    private static String codeOf(Throwable t) {
        return t instanceof ApiException api ? api.getCode() : "不是 ApiException: " + t;
    }

    @Test
    @DisplayName("expectedVersion 不符 → 409，且一个字都不往页面上发")
    void actRejectsStaleVersion() {
        readySession();
        observations.put(SESSION, "obs-1", 1L);

        ApiException e = catchThrowableOfType(
                () -> service.act(PROJECT, SESSION, click(2, "obs-1")), ApiException.class);

        assertThat(e.getStatus()).isEqualTo(409);
        assertThat(e.getCode()).isEqualTo("session-version-conflict");
        // 这条断言才是重点：版本不对时 worker 一次都不该被调用，
        // 否则"被拒绝的请求"照样在页面上点了一下，调用方却以为什么都没发生
        verifyNoInteractions(worker);
    }

    @Test
    @DisplayName("observationId 不是最新一帧 → 409 observation-stale，同样不执行")
    void actRejectsStaleObservation() {
        readySession();
        observations.put(SESSION, "obs-1", 1L);

        ApiException e = catchThrowableOfType(
                () -> service.act(PROJECT, SESSION, click(3, "obs-0")), ApiException.class);

        assertThat(e.getCode()).isEqualTo("observation-stale");
        verifyNoInteractions(worker);
    }

    @Test
    @DisplayName("从没观察过就来 act → 409，不是 500 也不是\"当它是最新的\"")
    void actRejectsWhenNeverObserved() {
        readySession();

        ApiException e = catchThrowableOfType(
                () -> service.act(PROJECT, SESSION, click(3, "obs-x")), ApiException.class);

        assertThat(e.getCode()).isEqualTo("observation-stale");
        verifyNoInteractions(worker);
    }

    @Test
    @DisplayName("控制权在 HUMAN 手里时 agent 不能动页面 → 409")
    void actRejectsWhenHumanHoldsControl() {
        BrowserSessionEntity e = readySession();
        e.setControlHolder("HUMAN");
        observations.put(SESSION, "obs-1", 1L);

        ApiException ex = catchThrowableOfType(
                () -> service.act(PROJECT, SESSION, click(3, "obs-1")), ApiException.class);

        assertThat(ex.getStatus()).isEqualTo(409);
        assertThat(ex.getCode()).isEqualTo("session-state-conflict");
        verifyNoInteractions(worker);
    }

    @Test
    @DisplayName("会话非 READY 时 act / snapshots 都是 409，不是 503")
    void nonReadySessionIsStateConflict() {
        BrowserSessionEntity e = readySession();
        e.setStatus("STOPPING");
        observations.put(SESSION, "obs-1", 1L);

        assertThat(codeOf(catchThrowableOfType(
                () -> service.act(PROJECT, SESSION, click(3, "obs-1")), ApiException.class)))
                .isEqualTo("session-state-conflict");

        assertThat(codeOf(catchThrowableOfType(
                () -> service.createSnapshot(PROJECT, SESSION, new SnapshotDtos.SnapshotRequest("x", 1)),
                ApiException.class)))
                .isEqualTo("session-state-conflict");
        verifyNoInteractions(worker);
    }

    @Test
    @DisplayName("导航白名单按域名后缀匹配，且必须挡掉 evilexample.com 这种")
    void navigateWhitelistBlocksLookalikeDomain() {
        BrowserSessionEntity e = readySession();
        observations.put(SESSION, "obs-1", 1L);

        ActDtos.ActRequest req = new ActDtos.ActRequest("navigate", "obs-1", null, null,
                null, null, null, null, null, null, "https://evilexample.com/x", 3);
        ActDtos.ActResult blocked = service.act(PROJECT, SESSION, req);

        // 200 + ok=false：越界不是"你没权限"，是"这一步不行"，调用方该换地址
        assertThat(blocked.ok()).isFalse();
        assertThat(blocked.error().code()).isEqualTo(ActDtos.ActError.NAVIGATION_BLOCKED);
        verifyNoInteractions(worker);
        // 越界时页面没被碰过，所以 observation 必须还有效——否则调用方被迫重观察一次
        assertThat(observations.get(SESSION)).isPresent();

        // 同一白名单下合法的子域要放行
        when(worker.act(eq(SESSION), any())).thenReturn(
                new WorkerGateway.ActOutcome(true, true, false, "https://www.example.com/", null, null));
        ActDtos.ActResult ok = service.act(PROJECT, SESSION, new ActDtos.ActRequest(
                "navigate", "obs-1", null, null, null, null, null, null, null, null,
                "https://www.example.com/login", 3));
        assertThat(ok.ok()).isTrue();
        assertThat(e.getStatus()).isEqualTo("READY");
    }

    @Test
    @DisplayName("业务失败是 200 + ok=false，而且这一帧作废（同一个 observationId 不能再用）")
    void businessFailureIs200AndInvalidatesObservation() {
        readySession();
        observations.put(SESSION, "obs-1", 1L);
        when(worker.act(eq(SESSION), any())).thenReturn(
                new WorkerGateway.ActOutcome(false, false, true, "https://example.com/",
                        ActDtos.ActError.TARGET_NOT_FOUND, "元素已不存在"));

        ActDtos.ActResult r = service.act(PROJECT, SESSION, click(3, "obs-1"));

        assertThat(r.ok()).isFalse();
        assertThat(r.staleRef()).isTrue();
        assertThat(r.error().code()).isEqualTo("TARGET_NOT_FOUND");
        assertThat(r.control().version()).as("act 成功不递增版本").isEqualTo(3);
        assertThat(observations.get(SESSION))
                .as("act 执行后旧 observationId 必须失效，契约原文")
                .isEmpty();
    }

    @Test
    @DisplayName("worker 回来的错误码不在封闭枚举里时，归一成 EVALUATION_ERROR")
    void unknownWorkerErrorCodeIsNormalized() {
        readySession();
        observations.put(SESSION, "obs-1", 1L);
        when(worker.act(eq(SESSION), any())).thenReturn(
                new WorkerGateway.ActOutcome(false, false, false, null, "SOME_NEW_CODE", "x"));

        ActDtos.ActResult r = service.act(PROJECT, SESSION, click(3, "obs-1"));

        assertThat(r.error().code())
                .as("现编的码会让调用方的 switch 掉进 default，还会以为是新能力")
                .isEqualTo(ActDtos.ActError.EVALUATION_ERROR);
    }

    @Test
    @DisplayName("control 同一持有者重复请求是 no-op：不动 CAS、不推版本")
    void controlSameHolderIsNoop() {
        readySession();

        var state = service.transferControl(PROJECT, SESSION,
                new ControlDtos.ControlRequest("AGENT", 99, "agent_handover"));

        assertThat(state.version()).as("重试一次就把版本推走，会让所有在途 act 全部 409").isEqualTo(3);
        verify(repo, never()).casControl(anyString(), anyInt(), anyString(), any());
    }

    @Test
    @DisplayName("control 的 CAS 落空 → 409 session-version-conflict")
    void controlCasLost() {
        readySession();
        when(repo.casControl(eq(SESSION), eq(3), eq("HUMAN"), any())).thenReturn(0);

        ApiException e = catchThrowableOfType(
                () -> service.transferControl(PROJECT, SESSION,
                        new ControlDtos.ControlRequest("HUMAN", 3, "user_takeover")),
                ApiException.class);

        assertThat(e.getStatus()).isEqualTo(409);
        assertThat(e.getCode()).isEqualTo("session-version-conflict");
    }

    @Test
    @DisplayName("control 参数非法一律 400，不许把未知 holder / reason 写到库里去")
    void controlValidatesEnums() {
        readySession();

        assertThat(codeOf(catchThrowableOfType(
                () -> service.transferControl(PROJECT, SESSION,
                        new ControlDtos.ControlRequest("ROBOT", 3, null)), ApiException.class)))
                .isEqualTo("invalid-argument");
        assertThat(codeOf(catchThrowableOfType(
                () -> service.transferControl(PROJECT, SESSION,
                        new ControlDtos.ControlRequest("HUMAN", null, null)), ApiException.class)))
                .isEqualTo("invalid-argument");
        assertThat(codeOf(catchThrowableOfType(
                () -> service.transferControl(PROJECT, SESSION,
                        new ControlDtos.ControlRequest("HUMAN", 3, "because-i-say-so")), ApiException.class)))
                .isEqualTo("invalid-argument");
        verify(repo, never()).casControl(anyString(), anyInt(), anyString(), any());
    }

    @Test
    @DisplayName("snapshots 存的是永久 key：前缀带 snap-，且带上 label 与步骤号")
    void snapshotWritesPermanentKey() {
        BrowserSessionEntity e = readySession();
        // 先塞一个"五分钟前"的基准。原来的断言是 isNotNull()，而夹具初始就是 null，
        // 随便写一下都能过——它证明不了"刷成了当前时间"，更证明不了"真落了库"。
        Instant baseline = Instant.now().minusSeconds(300);
        e.setIdleSince(baseline);
        e.setLastActiveAt(baseline);
        when(worker.snapshot(eq(SESSION), anyInt())).thenReturn(new byte[]{1, 2, 3});
        when(store.put(anyString(), any(), eq("image/jpeg"))).thenReturn("snap-s-1-step-7-s7-uid.jpg");
        when(store.url(anyString())).thenReturn("http://localhost:8080/api/media/snap-s-1-step-7-s7-uid.jpg");

        SnapshotDtos.SnapshotRef ref = service.createSnapshot(PROJECT, SESSION,
                new SnapshotDtos.SnapshotRequest("step-7", 7));

        assertThat(ref.key()).startsWith("snap-");
        assertThat(ref.url()).contains("/media/");
        assertThat(ref.capturedAt()).isGreaterThan(0);
        // 前缀必须带 label：清理任务按 snap- 前缀豁免，而人按 label 找图
        verify(store).put("snap/s-1/step-7-s7", new byte[]{1, 2, 3}, "image/jpeg");

        // 契约 ws/v0.1.md §6 第 4 行：snapshots 是四个续期点之一。
        // 断言"传给库的那个时间比基准晚"，而不是"实体字段非空"——续期现在是定向 UPDATE，
        // 实体本来就不会被改，"非空"既证明不了刷新也证明不了落库。
        ArgumentCaptor<Instant> renewed = ArgumentCaptor.forClass(Instant.class);
        verify(repo).touchActivity(eq(SESSION), renewed.capture());
        assertThat(renewed.getValue())
                .as("存证要续期空闲计时，且用的是当前时间")
                .isAfter(baseline);

        // 这条才是防回归的重点：createSnapshot 没有 @Transactional，e 是游离实体。
        // 一旦有人图省事写回 repo.save(e)，就是 merge → 全字段 UPDATE，
        // 会把并发回收写下的 status=STOPPING 冲回 READY，造出一条浏览器已经没了的幽灵会话。
        verify(repo, never()).save(any());

        // 归属登记：换签接口靠它判断对象属于哪个项目。漏了这一步不会报错，
        // 只会在几天后有人点开回放、要换签时拿到 404。
        verify(store).putAt("snap-s-1-step-7-s7-uid.jpg.own",
                "s-1".getBytes(java.nio.charset.StandardCharsets.UTF_8), "text/plain");
    }

    @Test
    @DisplayName("control 真实转让成功 → 续期：idleSince / lastActiveAt 被推到当前时间")
    void controlTransferRenewsIdleClock() {
        BrowserSessionEntity e = readySession();
        Instant baseline = Instant.now().minusSeconds(300);
        e.setIdleSince(baseline);
        e.setLastActiveAt(baseline);
        when(repo.casControl(eq(SESSION), eq(3), eq("HUMAN"), any())).thenReturn(1);

        service.transferControl(PROJECT, SESSION,
                new ControlDtos.ControlRequest("HUMAN", 3, "user_takeover"));

        assertThat(e.getLastActiveAt()).as("真的转了控制权才算「控制方动了」").isAfter(baseline);
        assertThat(e.getIdleSince()).isAfter(baseline);
    }

    @Test
    @DisplayName("control 同一 holder 重复请求不续期：网络抖动重发不能给会话无限续命")
    void controlSameHolderDoesNotRenewIdleClock() {
        BrowserSessionEntity e = readySession();
        Instant baseline = Instant.now().minusSeconds(300);
        e.setIdleSince(baseline);
        e.setLastActiveAt(baseline);

        service.transferControl(PROJECT, SESSION,
                new ControlDtos.ControlRequest("AGENT", 3, "agent_handover"));

        // 这条锁的是 transferControl 里的同 holder 早退。一旦有人把续期提到早退之前，
        // 一个「请求超时 → 客户端重发 control」的循环就能把会话永久续命，
        // 正好绕过契约 §6 那句"WS 一直连着不是保活理由"。
        assertThat(e.getIdleSince()).isEqualTo(baseline);
        assertThat(e.getLastActiveAt()).isEqualTo(baseline);
        verify(repo, never()).save(any());
    }

    @Test
    @DisplayName("取不到帧时 snapshots 返 503，绝不返回一个指向空对象的 key")
    void snapshotWithoutFrameIsUnavailable() {
        readySession();
        when(worker.snapshot(eq(SESSION), anyInt())).thenReturn(new byte[0]);

        ApiException e = catchThrowableOfType(
                () -> service.createSnapshot(PROJECT, SESSION, new SnapshotDtos.SnapshotRequest(null, null)),
                ApiException.class);

        assertThat(e.getStatus()).isEqualTo(503);
        assertThat(e.getCode()).isEqualTo("worker-unavailable");
        verify(store, never()).put(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("worker 起不来时 create 抛 503 且 message 带会话 id，不再往库里塞一条 FAILED 幽灵行")
    void createFailureDoesNotPersistFailedRow() {
        when(worker.start(anyString(), anyInt(), anyInt(), any(), any()))
                .thenThrow(new WorkerGateway.WorkerUnavailableException("chromium 启动超时"));

        ApiException ex = catchThrowableOfType(
                () -> service.create(PROJECT,
                        new com.minibrowser.server.m2.api.SessionDtos.CreateRequest(
                                null, null, "run", null, null, null, null)),
                ApiException.class);

        assertThat(ex.getStatus()).isEqualTo(503);
        assertThat(ex.getCode()).isEqualTo("worker-unavailable");
        // message 必须带 id：create 是 @Transactional，抛 ApiException 会把整条会话行一起回滚，
        // 事后在库里查不到它。运维唯一能拿去的抓手就是这个 id。
        assertThat(ex.getMessage()).contains("会话 ").contains("未创建成功");
        // 只有进 try 之前那一次 save。catch 里若再 save 一次，等于"假装落库"：
        // 事务随后照旧回滚，而调用方没有 id，那条 FAILED 行只能靠翻库才发现。
        verify(repo, times(1)).save(any());
    }

    // ---------------------------------------------------------------------
    // 建会话时向 C5 取 storageRef：这是"登录态能不能真的进浏览器"的唯一入口。
    // 三条用例守住三件事：匿名路径不许被打扰、有 ref 时确实要了也传了、
    // 要不到时不许把会话建出来。
    // ---------------------------------------------------------------------

    private static com.minibrowser.server.m2.api.SessionDtos.CreateRequest createReq(String profileRef) {
        return new com.minibrowser.server.m2.api.SessionDtos.CreateRequest(
                profileRef, null, "run", null, null,
                // 关掉录像：这几条只关心 create 的编排，录像会去摸对象存储。
                new com.minibrowser.server.m2.api.SessionDtos.CreateRequest.RecordingOptions(false, null, null),
                null);
    }

    @Test
    @DisplayName("匿名会话不去找 C5 要 ref，worker 收到的 storageRef 为 null")
    void anonymousSessionDoesNotAskC5ForRef() {
        when(worker.start(anyString(), anyInt(), anyInt(), any(), any()))
                .thenReturn(new WorkerGateway.WorkerHandle("w-1", "http://worker:8081"));

        service.create(PROJECT, createReq(null));

        // 一次都不能调：匿名会话是本功能上线前就存在的合法用法，不能因为加了
        // Profile 支持就让它多一次跨模块调用（那会平白给 create 增加一个失败面）。
        verifyNoInteractions(profileStorage);

        ArgumentCaptor<String> ref = ArgumentCaptor.forClass(String.class);
        verify(worker).start(anyString(), anyInt(), anyInt(), ref.capture(), any());
        assertThat(ref.getValue()).isNull();
    }

    @Test
    @DisplayName("带 profileRef 时先向 C5 取 ref，并原样交给 worker")
    void profileRefTriggersLoadAndForwardsRef() {
        when(profileStorage.load(eq(PROJECT), any())).thenReturn(
                new com.minibrowser.server.m6.profile.ProfileDtos.StorageRefResponse(
                        "p1", 1L, "srf_0123456789abcdef0123456789abcdef", 0L, "VALID"));
        when(worker.start(anyString(), anyInt(), anyInt(), any(), any()))
                .thenReturn(new WorkerGateway.WorkerHandle("w-1", "http://worker:8081"));

        service.create(PROJECT, createReq("prf_p1@v1"));

        // 送给 C5 的三个字段都必须原样：profileRef 不许 M2 自己解析（契约写的是
        // "不透明引用"，解析等于在 M2 里复制一份 ref 格式），sessionId 是幂等键。
        ArgumentCaptor<com.fasterxml.jackson.databind.JsonNode> body =
                ArgumentCaptor.forClass(com.fasterxml.jackson.databind.JsonNode.class);
        verify(profileStorage).load(eq(PROJECT), body.capture());
        assertThat(body.getValue().get("profileRef").asText()).isEqualTo("prf_p1@v1");
        assertThat(body.getValue().get("purpose").asText()).isEqualTo("run");
        assertThat(body.getValue().get("sessionId").asText()).isNotBlank();

        ArgumentCaptor<String> ref = ArgumentCaptor.forClass(String.class);
        verify(worker).start(anyString(), anyInt(), anyInt(), ref.capture(), any());
        assertThat(ref.getValue()).isEqualTo("srf_0123456789abcdef0123456789abcdef");
    }

    @Test
    @DisplayName("C5 拒绝签发时 create 抛 409 且根本不启动 worker —— 会话对外不存在")
    void loadRejectionAbortsBeforeStartingWorker() {
        when(profileStorage.load(eq(PROJECT), any())).thenThrow(
                new ApiException(409, "profile-not-verified", "Profile 尚未通过登录态校验，不能用于 run"));

        ApiException ex = catchThrowableOfType(
                () -> service.create(PROJECT, createReq("prf_p1@v1")), ApiException.class);

        assertThat(ex.getStatus()).isEqualTo(409);
        assertThat(ex.getCode()).isEqualTo("profile-not-verified");
        // 契约的三条 4xx 都写着"会话未创建、不占并发额度"：只要开了浏览器，
        // 那台 Chromium 就没人回收（事务回滚不会杀掉进程）。
        verify(worker, never()).start(anyString(), anyInt(), anyInt(), any(), any());
    }

    // =====================================================================
    // 修复回归：stop/observe/act 并发、worker 孤儿回收、容量锁、字段长度校验
    // =====================================================================

    private static WorkerGateway.Capture captureOf(String url) {
        return new WorkerGateway.Capture(url, "title", 1280, 720, java.util.List.of(), 0, false,
                null, 0, 0);
    }

    private static com.minibrowser.server.m2.api.SessionDtos.CreateRequest noRecordingReq(
            String correlationId, java.util.List<String> allowedDomains) {
        return new com.minibrowser.server.m2.api.SessionDtos.CreateRequest(
                null, correlationId, "run", null, allowedDomains,
                new com.minibrowser.server.m2.api.SessionDtos.CreateRequest.RecordingOptions(false, null, null),
                null);
    }

    @Test
    @DisplayName("observe 遇到并发 stop：条件 UPDATE 落空 → 409，且不会把 observation 放进注册表、不 save 整实体")
    void observeDoesNotResurrectStoppedSession() {
        readySession();
        when(worker.capture(eq(SESSION), anyString(), anyInt(), anyInt()))
                .thenReturn(captureOf("https://example.com/next"));
        // 模拟 capture 期间 stop 已把会话写成 STOPPING/STOPPED：updateCurrentUrl 带 status='READY' 条件 → 0 行
        when(repo.updateCurrentUrl(eq(SESSION), anyString())).thenReturn(0);

        ApiException ex = catchThrowableOfType(
                () -> service.observe(PROJECT, SESSION), ApiException.class);

        assertThat(ex.getStatus()).isEqualTo(409);
        assertThat(ex.getCode()).isEqualTo("session-state-conflict");
        verify(repo, never()).save(any());
        assertThat(observations.get(SESSION)).isEmpty();
    }

    @Test
    @DisplayName("observe 期间会话被全局作废（stop invalidate）→ 新 observation 不得落进注册表")
    void observeDuringStopInvalidateDoesNotLeaveObservationBehind() {
        readySession();
        when(repo.updateCurrentUrl(eq(SESSION), anyString())).thenReturn(1);
        when(worker.capture(eq(SESSION), anyString(), anyInt(), anyInt()))
                .thenAnswer(inv -> {
                    // 模拟 capture 返回前，stop 的收尾已经把会话级凭据作废
                    observations.invalidate(SESSION);
                    return captureOf("https://example.com/next");
                });

        ApiException ex = catchThrowableOfType(
                () -> service.observe(PROJECT, SESSION), ApiException.class);

        assertThat(ex.getStatus()).isEqualTo(409);
        assertThat(ex.getCode()).isEqualTo("session-state-conflict");
        assertThat(observations.get(SESSION)).isEmpty();
        verify(repo, never()).save(any());
    }

    @Test
    @DisplayName("observe 返回写后重读的最新 control 快照，而不是 capture 之前的旧快照")
    void observeReturnsFreshControlSnapshot() {
        readySession();
        when(repo.updateCurrentUrl(eq(SESSION), anyString())).thenReturn(1);
        when(worker.capture(eq(SESSION), anyString(), anyInt(), anyInt()))
                .thenReturn(captureOf("https://example.com/next"));
        // capture 期间并发 transferControl 把控制权推给了 HUMAN，version 3 → 4
        BrowserSessionEntity after = readySession();
        after.setControlHolder("HUMAN");
        after.setControlVersion(4);
        when(repo.findById(SESSION)).thenReturn(Optional.of(after));

        com.minibrowser.server.m2.api.ObservationDtos.Observation obs =
                service.observe(PROJECT, SESSION);

        assertThat(obs.control().holder()).isEqualTo("HUMAN");
        assertThat(obs.control().version()).isEqualTo(4);
        assertThat(obs.status()).isEqualTo("READY");
        verify(repo, never()).save(any());
        assertThat(observations.get(SESSION).orElseThrow().observationId()).isEqualTo(obs.observationId());
    }

    @Test
    @DisplayName("applyInput 用条件 UPDATE 续期，不 repo.save 把并发 stop 的 STOPPING 冲回 READY")
    void applyInputNeverSavesWholeEntity() {
        BrowserSessionEntity e = readySession();
        e.setControlHolder("HUMAN");
        when(repo.touchActivity(eq(SESSION), any(Instant.class))).thenReturn(0);
        WorkerGateway.InputCommand cmd = new WorkerGateway.InputCommand(
                "mouse", "click", 10, 20, "left", 1, null, null, null, null, null);

        service.applyInput(PROJECT, SESSION, 3, cmd);

        verify(worker).input(eq(SESSION), any(WorkerGateway.InputCommand.class));
        verify(repo).touchActivity(eq(SESSION), any(Instant.class));
        verify(repo, never()).save(any());
        assertThat(e.getIdleSince()).as("游离实体不应被改成续期后的值").isNull();
    }

    @Test
    @DisplayName("并发 act：同一 observationId 已被别的 act 抢先作废 → 后返回者 409 observation-stale，且不误删新帧")
    void actLosingObservationCasIsStaleAndKeepsNewerFrame() {
        readySession();
        observations.put(SESSION, "obs-1", 1L);
        when(worker.act(eq(SESSION), any())).thenAnswer(inv -> {
            // 在 worker 执行期间，另一个 act 已凭 obs-1 抢到执行权；随后又有一次新观察写入 obs-2
            observations.invalidate(SESSION, "obs-1");
            observations.put(SESSION, "obs-2", 2L);
            return new WorkerGateway.ActOutcome(true, true, false, "https://example.com", null, null);
        });

        ApiException ex = catchThrowableOfType(
                () -> service.act(PROJECT, SESSION, click(3, "obs-1")), ApiException.class);

        assertThat(ex.getStatus()).isEqualTo(409);
        assertThat(ex.getCode()).isEqualTo("observation-stale");
        // 新帧 obs-2 不能被这次 act 的条件作废误删
        assertThat(observations.get(SESSION).orElseThrow().observationId()).isEqualTo("obs-2");
        verify(repo, never()).touchActivity(anyString(), any());
    }

    @Test
    @DisplayName("act 成功返回写后重读的最新 control 快照")
    void actReturnsFreshControlSnapshot() {
        BrowserSessionEntity before = readySession();
        observations.put(SESSION, "obs-1", 1L);
        when(worker.act(eq(SESSION), any()))
                .thenReturn(new WorkerGateway.ActOutcome(true, true, false, "https://example.com/next", null, null));
        when(repo.touchActivity(eq(SESSION), any(Instant.class))).thenReturn(1);
        when(repo.updateCurrentUrl(eq(SESSION), anyString())).thenReturn(1);
        // 动作执行期间控制权被并发转给 HUMAN，version 3 → 4
        BrowserSessionEntity after = readySession();
        after.setControlHolder("HUMAN");
        after.setControlVersion(4);
        // 第一次 findById 是 act 入口的 load()，此时控制权还在 AGENT；写后重读才是转移后的快照。
        when(repo.findById(SESSION)).thenReturn(Optional.of(before), Optional.of(after));

        ActDtos.ActResult result = service.act(PROJECT, SESSION, click(3, "obs-1"));

        assertThat(result.ok()).isTrue();
        assertThat(result.control().holder()).isEqualTo("HUMAN");
        assertThat(result.control().version()).isEqualTo(4);
        assertThat(observations.get(SESSION)).isEmpty();
    }

    @Test
    @DisplayName("ObservationRegistry 条件作废：只移除匹配的当前帧，旧 id 不影响新帧")
    void registryConditionalInvalidateOnlyMatchesCurrent() {
        ObservationRegistry reg = new ObservationRegistry();
        reg.put("s-x", "obs-old", 1L);
        reg.put("s-x", "obs-new", 2L);

        assertThat(reg.invalidate("s-x", "obs-old")).isFalse();
        assertThat(reg.get("s-x").orElseThrow().observationId()).isEqualTo("obs-new");
        assertThat(reg.invalidate("s-x", "obs-new")).isTrue();
        assertThat(reg.get("s-x")).isEmpty();
        assertThat(reg.invalidate("s-x", "obs-new")).as("已不在的帧不算移除成功").isFalse();
        assertThat(reg.invalidate("never-seen", "obs-x")).isFalse();
    }

    @Test
    @DisplayName("并发同帧双 act：条件作废只有一个返回 true，另一个按 stale 处理")
    void registryOnlyOneConcurrentActWins() throws Exception {
        ObservationRegistry reg = new ObservationRegistry();
        reg.put("s-y", "obs-1", 1L);
        java.util.concurrent.atomic.AtomicInteger winners = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (reg.invalidate("s-y", "obs-1")) {
                        winners.incrementAndGet();
                    }
                }));
            }
            start.countDown();
            for (java.util.concurrent.Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(winners.get()).as("同一 observationId 只能有一个 act 抢到执行权").isEqualTo(1);
        assertThat(reg.get("s-y")).isEmpty();
    }

    @Test
    @DisplayName("ObservationRegistry 全局作废推进代数：在途 observe 的 putIfEpoch 被拒，新 observe 重新取代数后可以写入")
    void registryGlobalInvalidateRejectsInflightPut() {
        ObservationRegistry reg = new ObservationRegistry();
        long inflightEpoch = reg.epoch("s-z");
        reg.invalidate("s-z");
        assertThat(reg.putIfEpoch("s-z", "obs-inflight", 1L, inflightEpoch)).isFalse();
        assertThat(reg.get("s-z")).isEmpty();

        long freshEpoch = reg.epoch("s-z");
        assertThat(reg.putIfEpoch("s-z", "obs-fresh", 2L, freshEpoch)).isTrue();
        assertThat(reg.get("s-z").orElseThrow().observationId()).isEqualTo("obs-fresh");
    }

    @Test
    @DisplayName("create 的 worker.start 之后任何 RuntimeException 都 best-effort 回收 worker（避免孤儿 Chromium）")
    void createCleansUpWorkerWhenPostStartPersistenceFails() {
        when(worker.start(anyString(), anyInt(), anyInt(), any(), any()))
                .thenReturn(new WorkerGateway.WorkerHandle("w-1", "http://worker:8081"));
        java.util.concurrent.atomic.AtomicInteger saves = new java.util.concurrent.atomic.AtomicInteger();
        when(repo.save(any())).thenAnswer(inv -> {
            // 第一次 save（CREATING）成功；worker 起来后的第二次 save（READY）失败
            if (saves.incrementAndGet() == 2) {
                throw new RuntimeException("db down after worker started");
            }
            return inv.getArgument(0);
        });

        RuntimeException ex = catchThrowableOfType(
                () -> service.create(PROJECT, noRecordingReq(null, java.util.List.of("example.com"))),
                RuntimeException.class);

        assertThat(ex).hasMessage("db down after worker started");
        ArgumentCaptor<String> sid = ArgumentCaptor.forClass(String.class);
        verify(worker).stop(sid.capture());
        assertThat(sid.getValue()).isNotBlank();
        verify(repo, times(2)).save(any());
    }

    @Test
    @DisplayName("create 失败后的 worker.stop 再抛异常只记日志，不顶掉原始异常")
    void createCleanupFailureDoesNotMaskOriginalError() {
        when(worker.start(anyString(), anyInt(), anyInt(), any(), any()))
                .thenReturn(new WorkerGateway.WorkerHandle("w-1", "http://worker:8081"));
        java.util.concurrent.atomic.AtomicInteger saves = new java.util.concurrent.atomic.AtomicInteger();
        when(repo.save(any())).thenAnswer(inv -> {
            if (saves.incrementAndGet() == 2) {
                throw new IllegalStateException("original failure");
            }
            return inv.getArgument(0);
        });
        org.mockito.Mockito.doThrow(new WorkerGateway.WorkerUnavailableException("worker 也关了"))
                .when(worker).stop(anyString());

        IllegalStateException ex = catchThrowableOfType(
                () -> service.create(PROJECT, noRecordingReq(null, null)),
                IllegalStateException.class);

        assertThat(ex).hasMessage("original failure");
        verify(worker).stop(anyString());
    }

    @Test
    @DisplayName("worker.start 自己失败时不调用多余的 worker.stop，503 语义不变")
    void createStartFailureDoesNotCallStop() {
        when(worker.start(anyString(), anyInt(), anyInt(), any(), any()))
                .thenThrow(new WorkerGateway.WorkerUnavailableException("worker 起不来"));

        ApiException ex = catchThrowableOfType(
                () -> service.create(PROJECT, noRecordingReq(null, null)), ApiException.class);

        assertThat(ex.getStatus()).isEqualTo(503);
        assertThat(ex.getCode()).isEqualTo("worker-unavailable");
        verify(worker, never()).stop(anyString());
    }

    @Test
    @DisplayName("容量已满：429 worker-capacity-exhausted，且先锁项目行再计数、不落库不启 worker")
    void capacityExhaustedLocksProjectFirst() {
        when(repo.countByStatusIn(any())).thenReturn(4L);

        ApiException ex = catchThrowableOfType(
                () -> service.create(PROJECT, noRecordingReq(null, null)), ApiException.class);

        assertThat(ex.getStatus()).isEqualTo(429);
        assertThat(ex.getCode()).isEqualTo("worker-capacity-exhausted");
        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(repo);
        inOrder.verify(repo).lockProjectForCapacity(PROJECT);
        inOrder.verify(repo).countByStatusIn(any());
        verify(repo, never()).save(any());
        verify(worker, never()).start(anyString(), anyInt(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("profileRef 超过契约 maxLength 96 → 400 invalid-argument，在落库和启动 worker 之前拒绝")
    void profileRefTooLongIsRejectedBeforePersist() {
        String longRef = "prf_" + "a".repeat(93);
        assertThat(longRef).hasSize(97);

        ApiException ex = catchThrowableOfType(
                () -> service.create(PROJECT, new com.minibrowser.server.m2.api.SessionDtos.CreateRequest(
                        longRef, null, "run", null, null,
                        new com.minibrowser.server.m2.api.SessionDtos.CreateRequest.RecordingOptions(false, null, null),
                        null)),
                ApiException.class);

        assertThat(ex.getStatus()).isEqualTo(400);
        assertThat(ex.getCode()).isEqualTo("invalid-argument");
        verify(repo, never()).save(any());
        verifyNoInteractions(profileStorage);
        verify(worker, never()).start(anyString(), anyInt(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("correlationId 超过契约 maxLength 64 → 400 invalid-argument，不落库")
    void correlationIdTooLongIsRejectedBeforePersist() {
        String longCorrelation = "c".repeat(65);

        ApiException ex = catchThrowableOfType(
                () -> service.create(PROJECT, noRecordingReq(longCorrelation, null)),
                ApiException.class);

        assertThat(ex.getStatus()).isEqualTo(400);
        assertThat(ex.getCode()).isEqualTo("invalid-argument");
        verify(repo, never()).save(any());
        verify(worker, never()).start(anyString(), anyInt(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("create 把会话的 allowedDomains 解析后随 worker.start 下发")
    void createForwardsAllowedDomainsToWorker() {
        when(worker.start(anyString(), anyInt(), anyInt(), any(), any()))
                .thenReturn(new WorkerGateway.WorkerHandle("w-1", "http://worker:8081"));
        java.util.List<String> domains = java.util.List.of("example.com", "sub.example.org");

        service.create(PROJECT, noRecordingReq(null, domains));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.List<String>> cap = ArgumentCaptor.forClass(java.util.List.class);
        verify(worker).start(anyString(), anyInt(), anyInt(), any(), cap.capture());
        assertThat(cap.getValue()).containsExactly("example.com", "sub.example.org");
    }
}
