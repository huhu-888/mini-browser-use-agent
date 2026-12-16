package com.minibrowser.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m2.domain.BrowserSessionEntity;
import com.minibrowser.server.m2.domain.BrowserSessionRepository;
import com.minibrowser.server.m2.recording.RecordingRegistry;
import com.minibrowser.server.m2.service.ObservationRegistry;
import com.minibrowser.server.m2.service.RecordingService;
import com.minibrowser.server.m2.service.SessionReaper;
import com.minibrowser.server.m2.service.SessionService;
import com.minibrowser.server.m2.storage.MediaOwnership;
import com.minibrowser.server.m2.storage.ObjectStore;
import com.minibrowser.server.m2.worker.WorkerGateway;
import com.minibrowser.server.m2.ws.WsConnectionRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 守住空闲回收的几条边界。
 *
 * <p>这些边界有个共同点：写错了**不会让任何一段正常流程失败**。阈值放宽一格、
 * 抢占写成先查后改、某一条失败时整批中断——所有 demo 都跑得通，只有真出问题时才暴露：
 * 演示到一半浏览器被收走（阈值算错）、用户点停止时前端收到两次"已结束"（没抢 CAS）、
 * 一个脏会话让其余 3 个再也没被回收过（异常冒到整批）。
 *
 * <p>**不用 {@code @SpringBootTest}**，理由同 {@code SessionActControlTest}：
 * 这里验证的是"到期没到期、抢没抢到"，不是 JPA 映射；起上下文只会把断言淹在启动日志里。
 * 真实 SQL（JPQL 能不能解析）由 {@code SchemaContractTest} / 启动即validate 兜住。
 */
class SessionReaperTest {

    private static final String PROJECT = "prj-1";

    private BrowserSessionRepository repo;
    private WorkerGateway worker;
    private SessionService sessions;
    private SessionReaper reaper;

    @BeforeEach
    void setUp() {
        repo = mock(BrowserSessionRepository.class);
        worker = mock(WorkerGateway.class);
        ObjectStore store = mock(ObjectStore.class);
        // 这条用例不关心录像，但收尾路径会列目录，Mockito 对 List 默认返回 null。
        when(store.list(anyString())).thenReturn(List.of());

        RecordingService recordings = new RecordingService(repo, store,
                new RecordingRegistry(store), new ObjectMapper(), 30, 3600, 2);
        sessions = new SessionService(repo, worker, store, new MediaOwnership(store),
                new ObservationRegistry(), recordings,
                new WsConnectionRegistry(new ObjectMapper(), 8), 
                // 回收用例不碰 Profile，C5 的 load 不会被调到。
                mock(com.minibrowser.server.m6.profile.ProfileStorageService.class),
                new ObjectMapper(),
                4, 70, 85, 300);
        reaper = new SessionReaper(repo, sessions);
    }

    /** 一个 READY、空闲计时器已经走了 {@code idleSeconds} 秒的会话。 */
    private BrowserSessionEntity readyIdle(String id, int idleTimeoutSeconds, long idleSeconds) {
        BrowserSessionEntity e = BrowserSessionEntity.newSession();
        e.setId(id);
        e.setProjectId(PROJECT);
        e.setStatus("READY");
        e.setControlHolder("AGENT");
        e.setViewportWidth(1280);
        e.setViewportHeight(720);
        e.setIdleTimeoutSeconds(idleTimeoutSeconds);
        e.setIdleSince(Instant.now().minusSeconds(idleSeconds));
        e.setLastActiveAt(e.getIdleSince());
        return e;
    }

    @Test
    @DisplayName("到期会话被回收成 STOPPED，stop_reason 是 IDLE_TIMEOUT，浏览器真的被关了")
    void reapsExpiredSession() {
        BrowserSessionEntity e = readyIdle("s-1", 600, 601);
        // 抢占是 DB 侧的一条 update，stop_reason 由它落下。这里手工补上，
        // 模拟"CAS 成功之后被 findById 读回来的那一行"——真实环境由 clearAutomatically 保证。
        BrowserSessionEntity claimed = readyIdle("s-1", 600, 601);
        claimed.setStopReason(SessionService.STOP_REASON_IDLE);
        when(repo.findIdleCandidates(any())).thenReturn(List.of(e));
        when(repo.casClaimStop("s-1", SessionService.STOP_REASON_IDLE)).thenReturn(1);
        when(repo.findById("s-1")).thenReturn(Optional.of(claimed));

        reaper.reapIdleSessions();

        assertThat(claimed.getStatus()).isEqualTo("STOPPED");
        assertThat(claimed.getStoppedAt()).isNotNull();
        // stop_reason 是运维唯一能区分"用户关的"和"系统收的"的字段，写错等于没写
        assertThat(claimed.getStopReason()).isEqualTo("IDLE_TIMEOUT");
        verify(worker).stop("s-1");
        verify(repo).save(claimed);
        // 没抢到的那份候选对象不该被当成"已回收"
        assertThat(e.getStatus()).isEqualTo("READY");
    }

    @Test
    @DisplayName("差一秒到期时不回收：边界用严格小于")
    void doesNotReapBeforeDeadline() {
        BrowserSessionEntity e = readyIdle("s-1", 600, 599);
        when(repo.findIdleCandidates(any())).thenReturn(List.of(e));

        reaper.reapIdleSessions();

        assertThat(e.getStatus()).isEqualTo("READY");
        // 连抢占都不该发生：抢占成功会先把状态改成 STOPPING
        verify(repo, never()).casClaimStop(anyString(), anyString());
        verify(worker, never()).stop(anyString());
    }

    @Test
    @DisplayName("阈值各按各行算：配 60 秒的到期、配 3600 秒的还没到")
    void honoursPerRowTimeout() {
        BrowserSessionEntity fast = readyIdle("s-fast", 60, 61);
        BrowserSessionEntity slow = readyIdle("s-slow", 3600, 61);
        when(repo.findIdleCandidates(any())).thenReturn(List.of(fast, slow));
        when(repo.casClaimStop(eq("s-fast"), anyString())).thenReturn(1);
        when(repo.findById("s-fast")).thenReturn(Optional.of(fast));

        reaper.reapIdleSessions();

        assertThat(fast.getStatus()).isEqualTo("STOPPED");
        assertThat(slow.getStatus()).isEqualTo("READY");
        verify(repo, never()).casClaimStop(eq("s-slow"), anyString());
    }

    @Test
    @DisplayName("抢占失败就跳过：用户同时点了停止，不重复关浏览器")
    void skipsWhenSomeoneElseClaimed() {
        BrowserSessionEntity e = readyIdle("s-1", 600, 900);
        when(repo.findIdleCandidates(any())).thenReturn(List.of(e));
        // 0 = 状态已经不是 READY 了（用户先 stop / 另一个实例先扫到）
        when(repo.casClaimStop("s-1", SessionService.STOP_REASON_IDLE)).thenReturn(0);

        reaper.reapIdleSessions();

        // 关键：不能再关一次浏览器，也不能再广播一次终态
        verify(worker, never()).stop(anyString());
        assertThat(e.getStatus()).isEqualTo("READY");
    }

    @Test
    @DisplayName("一条回收失败不影响同轮其他会话")
    void oneFailureDoesNotBlockOthers() {
        BrowserSessionEntity broken = readyIdle("s-broken", 600, 900);
        BrowserSessionEntity good = readyIdle("s-good", 600, 900);
        when(repo.findIdleCandidates(any())).thenReturn(List.of(broken, good));
        when(repo.casClaimStop("s-broken", SessionService.STOP_REASON_IDLE))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db 抖了一下"));
        when(repo.casClaimStop("s-good", SessionService.STOP_REASON_IDLE)).thenReturn(1);
        when(repo.findById("s-good")).thenReturn(Optional.of(good));

        reaper.reapIdleSessions();

        assertThat(good.getStatus()).isEqualTo("STOPPED");
        verify(worker).stop("s-good");
        verify(worker, never()).stop("s-broken");
    }

    @Test
    @DisplayName("idle_since 为空时不回收，也不抛异常")
    void ignoresSessionWithoutIdleAnchor() {
        BrowserSessionEntity e = readyIdle("s-1", 600, 900);
        e.setIdleSince(null);
        when(repo.findIdleCandidates(any())).thenReturn(List.of(e));

        reaper.reapIdleSessions();

        assertThat(e.getStatus()).isEqualTo("READY");
        verify(repo, never()).casClaimStop(anyString(), anyString());
    }

    @Test
    @DisplayName("扫描本身失败只记日志，不把异常冒给调度器")
    void scanFailureIsSwallowed() {
        when(repo.findIdleCandidates(any()))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db 挂了"));

        // 不抛异常 = 成功；抛了就说明没被接住
        reaper.reapIdleSessions();

        verify(worker, never()).stop(anyString());
    }

    // =====================================================================
    // 修复回归：stop 单胜者、worker 未确认时不得写假终态、STOPPING 重试收尾
    // =====================================================================

    @Test
    @DisplayName("worker 未确认关闭（连接失败/5xx）时回收不得写 STOPPED、不写库、不广播，状态保持 STOPPING 等重试")
    void reapKeepsStoppingWhenWorkerUnconfirmed() {
        BrowserSessionEntity e = readyIdle("s-1", 600, 900);
        BrowserSessionEntity claimed = readyIdle("s-1", 600, 900);
        claimed.setStatus("STOPPING");
        claimed.setStopReason(SessionService.STOP_REASON_IDLE);
        when(repo.findIdleCandidates(any())).thenReturn(List.of(e));
        when(repo.casClaimStop("s-1", SessionService.STOP_REASON_IDLE)).thenReturn(1);
        when(repo.findById("s-1")).thenReturn(Optional.of(claimed));
        org.mockito.Mockito.doThrow(new WorkerGateway.WorkerUnavailableException("worker 暂时连不上"))
                .when(worker).stop("s-1");

        reaper.reapIdleSessions();

        assertThat(claimed.getStatus()).as("Chromium 可能还在，绝不能先写 STOPPED").isEqualTo("STOPPING");
        assertThat(claimed.getStoppedAt()).isNull();
        verify(repo, never()).save(any());
        verify(worker).stop("s-1");
    }

    @Test
    @DisplayName("人工 stop 遇到 worker 未确认：同样保持 STOPPING，不写假终态，后续可由 reaper 补收")
    void manualStopKeepsStoppingWhenWorkerUnconfirmed() {
        BrowserSessionEntity claimed = readyIdle("s-1", 600, 900);
        claimed.setStatus("STOPPING");
        claimed.setStopReason("API");
        when(repo.findById("s-1")).thenReturn(Optional.of(claimed));
        when(repo.casClaimStop("s-1", "api")).thenReturn(1);
        org.mockito.Mockito.doThrow(new WorkerGateway.WorkerUnavailableException("HTTP 503"))
                .when(worker).stop("s-1");

        sessions.stop(PROJECT, "s-1");

        assertThat(claimed.getStatus()).isEqualTo("STOPPING");
        assertThat(claimed.getStoppedAt()).isNull();
        verify(repo, never()).save(any());
        verify(worker).stop("s-1");
    }

    @Test
    @DisplayName("并发 stop 输家（CAS=0）且对方已在 STOPPING：不重复调 worker.stop、不广播、不写库")
    void stopLoserDoesNotDoubleCloseWorker() {
        BrowserSessionEntity e = readyIdle("s-1", 600, 900);
        e.setStatus("STOPPING");
        when(repo.findById("s-1")).thenReturn(Optional.of(e));
        when(repo.casClaimStop("s-1", "api")).thenReturn(0);

        sessions.stop(PROJECT, "s-1");

        verify(worker, never()).stop(anyString());
        verify(repo, never()).save(any());
        assertThat(e.getStatus()).isEqualTo("STOPPING");
    }

    @Test
    @DisplayName("stop 幂等：已是 STOPPED 时不再碰 worker，也不重写终态")
    void stopOnTerminalSessionDoesNotTouchWorker() {
        BrowserSessionEntity e = readyIdle("s-1", 600, 900);
        e.setStatus("STOPPED");
        e.setStoppedAt(Instant.now());
        when(repo.findById("s-1")).thenReturn(Optional.of(e));
        when(repo.casClaimStop("s-1", "api")).thenReturn(0);

        sessions.stop(PROJECT, "s-1");

        verify(worker, never()).stop(anyString());
        verify(repo, never()).save(any());
        assertThat(e.getStatus()).isEqualTo("STOPPED");
    }

    @Test
    @DisplayName("越权 stop：别的项目的会话在碰 CAS 之前就被 403 拒掉")
    void stopRejectsForeignProjectBeforeCas() {
        BrowserSessionEntity e = readyIdle("s-1", 600, 900);
        when(repo.findById("s-1")).thenReturn(Optional.of(e));

        com.minibrowser.server.m2.api.ApiException ex = org.assertj.core.api.Assertions.catchThrowableOfType(
                () -> sessions.stop("prj-other", "s-1"),
                com.minibrowser.server.m2.api.ApiException.class);

        assertThat(ex.getStatus()).isEqualTo(403);
        assertThat(ex.getCode()).isEqualTo("project-mismatch");
        verify(repo, never()).casClaimStop(anyString(), anyString());
        verify(worker, never()).stop(anyString());
    }

    @Test
    @DisplayName("第二轮重试：停留在 STOPPING 的会话在 worker 恢复后被推进到 STOPPED（即便本轮没有空闲候选）")
    void retryPhaseCompletesStoppingSessionEvenWithoutIdleCandidates() {
        BrowserSessionEntity stopping = readyIdle("s-2", 600, 10);
        stopping.setStatus("STOPPING");
        stopping.setStopReason("API");
        when(repo.findIdleCandidates(any())).thenReturn(List.of());
        when(repo.findByStatusIn(List.of("STOPPING"))).thenReturn(List.of(stopping));
        when(repo.findById("s-2")).thenReturn(Optional.of(stopping));

        reaper.reapIdleSessions();

        assertThat(stopping.getStatus()).isEqualTo("STOPPED");
        assertThat(stopping.getStoppedAt()).isNotNull();
        verify(worker).stop("s-2");
        verify(repo).save(stopping);
        // 重试路径不是空闲回收：不得再次抢 CAS 改 stop_reason
        verify(repo, never()).casClaimStop(anyString(), anyString());
    }

    @Test
    @DisplayName("第二轮重试：worker 仍不可用时保持 STOPPING、不写库，下一轮继续")
    void retryPhaseKeepsStoppingWhenStillUnconfirmed() {
        BrowserSessionEntity stopping = readyIdle("s-2", 600, 10);
        stopping.setStatus("STOPPING");
        stopping.setStopReason("API");
        when(repo.findIdleCandidates(any())).thenReturn(List.of());
        when(repo.findByStatusIn(List.of("STOPPING"))).thenReturn(List.of(stopping));
        when(repo.findById("s-2")).thenReturn(Optional.of(stopping));
        org.mockito.Mockito.doThrow(new WorkerGateway.WorkerUnavailableException("worker 还没恢复"))
                .when(worker).stop("s-2");

        reaper.reapIdleSessions();

        assertThat(stopping.getStatus()).isEqualTo("STOPPING");
        assertThat(stopping.getStoppedAt()).isNull();
        verify(repo, never()).save(any());
        verify(worker).stop("s-2");
    }

    @Test
    @DisplayName("第二轮重试：一条出错不影响同轮其他 STOPPING 会话")
    void retryPhaseOneFailureDoesNotBlockOthers() {
        BrowserSessionEntity broken = readyIdle("s-a", 600, 10);
        broken.setStatus("STOPPING");
        BrowserSessionEntity good = readyIdle("s-b", 600, 10);
        good.setStatus("STOPPING");
        when(repo.findIdleCandidates(any())).thenReturn(List.of());
        when(repo.findByStatusIn(List.of("STOPPING"))).thenReturn(List.of(broken, good));
        when(repo.findById("s-a"))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db 抖了一下"));
        when(repo.findById("s-b")).thenReturn(Optional.of(good));

        reaper.reapIdleSessions();

        assertThat(good.getStatus()).isEqualTo("STOPPED");
        verify(worker).stop("s-b");
        verify(worker, never()).stop("s-a");
    }

    @Test
    @DisplayName("第二轮扫描失败只记日志，不把异常冒给调度器")
    void retryPhaseScanFailureIsSwallowed() {
        when(repo.findIdleCandidates(any())).thenReturn(List.of());
        when(repo.findByStatusIn(List.of("STOPPING")))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db 挂了"));

        reaper.reapIdleSessions();

        verify(worker, never()).stop(anyString());
    }

    @Test
    @DisplayName("retryStop 只处理 STOPPING：READY 行直接跳过，不碰 worker")
    void retryStopIgnoresNonStoppingSession() {
        BrowserSessionEntity ready = readyIdle("s-3", 600, 10);
        when(repo.findById("s-3")).thenReturn(Optional.of(ready));

        assertThat(sessions.retryStop("s-3")).isFalse();
        verify(worker, never()).stop(anyString());
        assertThat(ready.getStatus()).isEqualTo("READY");
    }
}
