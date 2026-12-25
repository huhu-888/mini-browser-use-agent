package com.minibrowser.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.SessionDtos;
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

/**
 * 守住 {@code GET /api/sessions/{id}/storage-state} 的三道门。
 *
 * <p>这条接口和 M2 其它接口不一样的地方在于：它的返回值能解出真实的 cookie。
 * 别的接口写错了最坏是"页面点歪了"，这条写错了是"把别人的登录态装进了一个 profile"，
 * 而且装进去之后**下次用它加载会成功地登成另一个人**——从任何日志上都看不出异常。
 *
 * <p>所以这里的断言全部是"不该发生的事一次都没发生"：不该调的 worker 一次都没调、
 * 不该成功的那条路径一个字段都没返回。只断言"正常路径能返回三个字段"是没有意义的，
 * 那条路径本来就最不容易错。
 */
class SessionStorageStateExportTest {

    private static final String PROJECT = "prj-1";
    private static final String SESSION = "s-1";

    private BrowserSessionRepository repo;
    private WorkerGateway worker;
    private SessionService service;

    @BeforeEach
    void setUp() {
        repo = mock(BrowserSessionRepository.class);
        worker = mock(WorkerGateway.class);
        var profileStorage = mock(com.minibrowser.server.m6.profile.ProfileStorageService.class);
        ObjectStore store = mock(ObjectStore.class);
        when(store.list(anyString())).thenReturn(java.util.List.of());
        RecordingService recordings = new RecordingService(repo, store,
                new com.minibrowser.server.m2.recording.RecordingRegistry(store),
                new ObjectMapper(), 30, 3600, 2);
        service = new SessionService(repo, worker, store, new MediaOwnership(store),
                new ObservationRegistry(), recordings,
                new WsConnectionRegistry(new ObjectMapper(), 8), profileStorage, new ObjectMapper(),
                4, 70, 85, 300);
    }

    /**
     * 默认起点：READY、**HUMAN 持有**、属于本项目。
     *
     * <p>holder 默认给 HUMAN 而不是 AGENT，因为这条接口的正常用户就是"人登录完要存档"，
     * 而 AGENT 那条是被拦的异常路径——异常路径的用例自己会在下面显式改。
     */
    private BrowserSessionEntity session(String holder) {
        BrowserSessionEntity e = BrowserSessionEntity.newSession();
        e.setId(SESSION);
        e.setProjectId(PROJECT);
        e.setStatus("READY");
        e.setControlHolder(holder);
        e.setControlVersion(3);
        e.setControlChangedAt(Instant.now());
        e.setViewportWidth(1280);
        e.setViewportHeight(720);
        e.setRecordingEnabled(false);
        e.setIdleTimeoutSeconds(600);
        e.setCreatedAt(Instant.now());
        when(repo.findById(SESSION)).thenReturn(Optional.of(e));
        return e;
    }

    private static String codeOf(Throwable t) {
        return t instanceof ApiException api ? api.getCode() : "不是 ApiException: " + t;
    }

    /** 所有"应该被拒"的用例都走这一个入口，省得每处都写一遍 lambda 参数顺序。 */
    private ApiException exportFails(String projectId, String sessionId) {
        return catchThrowableOfType(() -> service.exportStorageState(projectId, sessionId),
                ApiException.class);
    }

    private static int statusOf(Throwable t) {
        return t instanceof ApiException api ? api.getStatus() : -1;
    }

    @Test
    @DisplayName("HUMAN 持有 + READY → 原样返回 worker 的三个字段，且只导一次")
    void exportsWhenHumanHoldsControl() {
        session("HUMAN");
        when(worker.exportStorageState(SESSION))
                .thenReturn(new WorkerGateway.StorageState("Y2lwaGVy", 1, "abc123"));

        SessionDtos.StorageStateResponse res = service.exportStorageState(PROJECT, SESSION);

        // 三个字段必须原样透传：C5 的 PUT 少一个就 400，而"空字符串"比 null 更坏——
        // 它会让 C5 存下一条"有档案但解不出登录态"的记录，下次加载成功但页面是未登录的。
        assertThat(res.storageStateCipher()).isEqualTo("Y2lwaGVy");
        assertThat(res.keyVersion()).isEqualTo(1);
        assertThat(res.sha256()).isEqualTo("abc123");
        verify(worker, times(1)).exportStorageState(SESSION);
    }

    @Test
    @DisplayName("控制权在 AGENT 手上 → 409，且一次都不去读那个浏览器")
    void refusesWhenAgentHoldsControl() {
        session("AGENT");

        ApiException ex = exportFails(PROJECT, SESSION);

        assertThat(statusOf(ex)).isEqualTo(409);
        assertThat(codeOf(ex)).isEqualTo("session-state-conflict");
        // 这条断言是本类的核心：即便上层没拦住，这里也不能把 AGENT 跑过的会话里的
        // cookie 抽走——那等于把"agent 认为的登录态"当成"人建立的登录态"存下去。
        verifyNoInteractions(worker);
    }

    @Test
    @DisplayName("会话不属于本项目 → 403，且一次都不去读那个浏览器")
    void refusesOtherProjectsSession() {
        session("HUMAN");

        ApiException ex = exportFails("prj-other", SESSION);

        // 403 而不是 404：调用方拿 404 会去重建会话，重建出来还是别人的。
        assertThat(statusOf(ex)).isEqualTo(403);
        assertThat(codeOf(ex)).isEqualTo("project-mismatch");
        verifyNoInteractions(worker);
    }

    @Test
    @DisplayName("会话不在 READY（CREATING）→ 409，且一次都不去读那个浏览器")
    void refusesWhenNotReady() {
        BrowserSessionEntity e = session("HUMAN");
        e.setStatus("CREATING");

        ApiException ex = exportFails(PROJECT, SESSION);

        assertThat(statusOf(ex)).isEqualTo(409);
        assertThat(codeOf(ex)).isEqualTo("session-state-conflict");
        verifyNoInteractions(worker);
    }

    @Test
    @DisplayName("会话不存在 → 404，不碰 worker")
    void refusesUnknownSession() {
        when(repo.findById(SESSION)).thenReturn(Optional.empty());

        ApiException ex = exportFails(PROJECT, SESSION);

        assertThat(statusOf(ex)).isEqualTo(404);
        assertThat(codeOf(ex)).isEqualTo("session-not-found");
        verifyNoInteractions(worker);
    }

    @Test
    @DisplayName("同一个会话第二次导出 → 409，worker 只被调过一次")
    void refusesSecondExport() {
        session("HUMAN");
        when(worker.exportStorageState(SESSION))
                .thenReturn(new WorkerGateway.StorageState("Y2lwaGVy", 1, "abc123"));

        service.exportStorageState(PROJECT, SESSION);
        ApiException ex = exportFails(PROJECT, SESSION);

        assertThat(statusOf(ex)).isEqualTo(409);
        assertThat(codeOf(ex)).isEqualTo("session-state-conflict");
        // "只查一次表"不够，要说清"只往浏览器里读过一次"。
        verify(worker, times(1)).exportStorageState(SESSION);
    }

    @Test
    @DisplayName("worker 取不到登录态 → 503，且不占那唯一一次名额")
    void failureDoesNotConsumeTheOnlyShot() {
        session("HUMAN");
        when(worker.exportStorageState(SESSION))
                .thenThrow(new WorkerGateway.WorkerUnavailableException("worker 上没有这个会话"))
                .thenReturn(new WorkerGateway.StorageState("c2Vjb25k", 2, "def456"));

        ApiException ex = exportFails(PROJECT, SESSION);
        assertThat(statusOf(ex)).isEqualTo(503);
        assertThat(codeOf(ex)).isEqualTo("worker-unavailable");

        // 失败那次不许占名额。否则一次 worker 抖动就会让用户"必须重新登录一遍"，
        // 而用户刚输完密码、二验也过了——这种代价比多试一次大得多。
        SessionDtos.StorageStateResponse res = service.exportStorageState(PROJECT, SESSION);
        assertThat(res.storageStateCipher()).isEqualTo("c2Vjb25k");
        assertThat(res.keyVersion()).isEqualTo(2);
        verify(worker, times(2)).exportStorageState(SESSION);
    }

    @Test
    @DisplayName("名额按会话隔离：A 导过不影响 B，两个会话各能导一次")
    void quotaIsPerSession() {
        BrowserSessionEntity a = session("HUMAN");
        BrowserSessionEntity b = entity("s-2", "HUMAN");
        when(repo.findById("s-2")).thenReturn(Optional.of(b));
        when(worker.exportStorageState(SESSION))
                .thenReturn(new WorkerGateway.StorageState("aaa", 1, "s1"));
        when(worker.exportStorageState("s-2"))
                .thenReturn(new WorkerGateway.StorageState("bbb", 1, "s2"));

        service.exportStorageState(PROJECT, SESSION);
        SessionDtos.StorageStateResponse second = service.exportStorageState(PROJECT, "s-2");

        // 一旦这里写成"全局只准导一次"，第一个人存完档案、第二个人就永远存不了——
        // 而这种 bug 只在多人同时用工位时才会出现，很难在联调里撞见。
        assertThat(second.storageStateCipher()).isEqualTo("bbb");
        verify(worker, times(1)).exportStorageState(SESSION);
        verify(worker, times(1)).exportStorageState("s-2");
    }

    @Test
    @DisplayName("会话停掉之后再来一次 → 409（状态门先挡住），不会走到读浏览器那一步")
    void refusesAfterStop() {
        session("HUMAN");
        when(worker.exportStorageState(SESSION))
                .thenReturn(new WorkerGateway.StorageState("Y2lwaGVy", 1, "abc123"));
        service.exportStorageState(PROJECT, SESSION);

        // 走一遍真实的 stop：把会话标 STOPPED 并触发 completeStop（清理名额标记那一步）。
        service.stop(PROJECT, SESSION);
        assertThat(repo.findById(SESSION).orElseThrow().getStatus()).isEqualTo("STOPPED");

        ApiException after = exportFails(PROJECT, SESSION);
        assertThat(statusOf(after)).isEqualTo(409);
        assertThat(codeOf(after)).isEqualTo("session-state-conflict");
        // worker 总共只被读过一次（就是上面那次成功的）：停掉的会话不许再去读。
        verify(worker, times(1)).exportStorageState(SESSION);
    }

    /** 造一个实体但不往 repo 上挂，方便一个用例里出现两个会话。 */
    private static BrowserSessionEntity entity(String id, String holder) {
        BrowserSessionEntity e = BrowserSessionEntity.newSession();
        e.setId(id);
        e.setProjectId(PROJECT);
        e.setStatus("READY");
        e.setControlHolder(holder);
        e.setControlVersion(0);
        e.setControlChangedAt(Instant.now());
        e.setViewportWidth(1280);
        e.setViewportHeight(720);
        e.setRecordingEnabled(false);
        e.setIdleTimeoutSeconds(600);
        e.setCreatedAt(Instant.now());
        return e;
    }
}
