package com.minibrowser.server.m3.service;

import com.minibrowser.server.m3.client.ControlInfo;
import com.minibrowser.server.m3.client.M3ClientException;
import com.minibrowser.server.m3.client.SessionClient;
import com.minibrowser.server.m3.config.M3Properties;
import com.minibrowser.server.m3.entity.AgentRunEntity;
import com.minibrowser.server.m3.event.RunEventWriter;
import com.minibrowser.server.m3.model.Actor;
import com.minibrowser.server.m3.model.RunStatus;
import com.minibrowser.server.m3.repo.AgentRunRepository;
import com.minibrowser.server.m3.run.RunCredentials;
import com.minibrowser.server.m3.run.RunFinisher;
import com.minibrowser.server.m3.run.RunRegistry;
import com.minibrowser.server.m3.web.M3ApiException;
import com.minibrowser.server.m3.web.dto.M3Dtos.ConfirmRequest;
import com.minibrowser.server.m3.web.dto.M3Dtos.ConfirmResponse;
import com.minibrowser.server.m3.web.dto.M3Dtos.RunStatusResponse;
import com.minibrowser.server.m3.web.dto.M3Dtos.StopRunRequest;
import com.minibrowser.server.m3.web.dto.M3Dtos.TakeoverResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** ControlService 单元测试：停止 / 接管 / 归还 / 确认门的契约状态机与 M2 失败传播。 */
class ControlServiceTest {

    private AgentRunRepository runRepo;
    private RunFinisher finisher;
    private RunRegistry registry;
    private SessionClient sessionClient;
    private RunCredentials credentials;
    private RunEventWriter writer;
    private M3Properties properties;
    private ControlService service;

    @BeforeEach
    void setUp() {
        runRepo = mock(AgentRunRepository.class);
        finisher = mock(RunFinisher.class);
        registry = mock(RunRegistry.class);
        when(registry.stateLock("r1")).thenReturn(new Object());
        sessionClient = mock(SessionClient.class);
        credentials = mock(RunCredentials.class);
        writer = mock(RunEventWriter.class);
        properties = new M3Properties();
        service = new ControlService(runRepo, finisher, registry, sessionClient, credentials, writer, properties);
    }

    private static AgentRunEntity run(String status, String sessionId, int cv, int rejects) {
        AgentRunEntity run = new AgentRunEntity();
        run.setId("r1");
        run.setProjectId("p1");
        run.setTaskId("t1");
        run.setStatus(status);
        run.setSessionId(sessionId);
        run.setControlVersion(cv);
        run.setRejectCount(rejects);
        run.setStepsUsed(2);
        return run;
    }

    private void givenRun(AgentRunEntity run) {
        when(runRepo.findByIdAndProjectId("r1", "p1")).thenReturn(Optional.of(run));
    }

    private static M3ApiException status409(String code, Runnable call) {
        M3ApiException ex = assertThrows(M3ApiException.class, call::run);
        assertEquals(409, ex.getStatus());
        assertEquals(code, ex.getCode());
        return ex;
    }

    // ------------------------------------------------------------------ stop

    @Test
    void stopTerminalRunConflicts() {
        givenRun(run("SUCCEEDED", "s1", 1, 0));
        status409("session-state-conflict", () -> service.stop("p1", "r1", new StopRunRequest("user")));
        verify(finisher, never()).stopRun(anyString(), anyString(), any());
    }

    @Test
    void stopInvalidReasonRejected() {
        givenRun(run("RUNNING", "s1", 1, 0));
        M3ApiException ex = assertThrows(M3ApiException.class,
                () -> service.stop("p1", "r1", new StopRunRequest("because")));
        assertEquals(400, ex.getStatus());
        assertEquals("invalid-argument", ex.getCode());
    }

    @Test
    void stopRunningRunDelegatesAndReportsAsyncPending() {
        AgentRunEntity run = run("RUNNING", "s1", 1, 0);
        givenRun(run);
        when(registry.isBusy("r1")).thenReturn(true);
        when(finisher.stopRun("r1", "user", Actor.HUMAN)).thenAnswer(inv -> {
            run.setStatus("STOPPED");
            return true;
        });
        when(runRepo.findById("r1")).thenReturn(Optional.of(run));

        RunStatusResponse resp = service.stop("p1", "r1", new StopRunRequest("user"));

        assertEquals(RunStatus.STOPPED, resp.status());
        assertEquals(1, resp.controlVersion());
        assertTrue(resp.asyncPending());
    }

    @Test
    void stopReturnsConflictWhenFinisherCasLost() {
        givenRun(run("RUNNING", "s1", 1, 0));
        when(finisher.stopRun("r1", "user", Actor.HUMAN)).thenReturn(false);
        status409("session-state-conflict", () -> service.stop("p1", "r1", new StopRunRequest("user")));
    }

    // ------------------------------------------------------------------ takeover

    @Test
    void takeoverRunningTransfersControlToHuman() {
        givenRun(run("RUNNING", "s1", 3, 0));
        when(runRepo.casControl("r1", "RUNNING", "WAITING_HUMAN", 3, 3)).thenReturn(1);
        when(registry.reserveTakeover("r1", 3000L)).thenReturn(true);
        when(credentials.get("r1")).thenReturn("tok");
        when(sessionClient.transferControl("s1", "p1", "tok", "HUMAN", "user_takeover", 3))
                .thenReturn(new ControlInfo("HUMAN", 4, 1L));

        when(runRepo.casControl("r1", "WAITING_HUMAN", "WAITING_HUMAN", 3, 4)).thenReturn(1);
        TakeoverResponse resp = service.takeover("p1", "bearer", "r1");

        assertEquals(RunStatus.WAITING_HUMAN, resp.status());
        assertEquals(4, resp.controlVersion());
        assertEquals("s1", resp.sessionId());
        assertEquals("/ws/sessions/s1/frames", resp.frameWsUrl());
        verify(registry).releaseTakeover("r1");
        verify(writer).append(eq("r1"), eq(com.minibrowser.server.m3.model.RunEventType.HUMAN_TAKEOVER),
                eq(Actor.HUMAN), eq(null), eq(null), eq(RunStatus.WAITING_HUMAN), eq(null), eq(null), eq(null), any());
    }

    @Test
    void stopWinsWhileM2IsReturningTheNewVersion() {
        givenRun(run("RUNNING", "s1", 3, 0));
        when(registry.reserveTakeover("r1", 3000L)).thenReturn(true);
        when(runRepo.casControl("r1", "RUNNING", "WAITING_HUMAN", 3, 3)).thenReturn(1);
        when(sessionClient.transferControl("s1", "p1", "bearer", "HUMAN", "user_takeover", 3))
                .thenReturn(new ControlInfo("HUMAN", 4, 1L));
        when(runRepo.casControl("r1", "WAITING_HUMAN", "WAITING_HUMAN", 3, 4)).thenReturn(0);
        status409("session-state-conflict", () -> service.takeover("p1", "bearer", "r1"));
        verify(registry).releaseTakeover("r1");
        org.mockito.Mockito.verifyNoInteractions(writer);
    }

    @Test
    void takeoverRejectsNonRunning() {
        givenRun(run("WAITING_HUMAN", "s1", 3, 0));
        status409("session-state-conflict", () -> service.takeover("p1", "bearer", "r1"));
        verify(sessionClient, never()).transferControl(anyString(), anyString(), anyString(), anyString(), anyString(), anyInt());
    }

    @Test
    void takeoverRejectsWhenSessionNotYetCreated() {
        givenRun(run("RUNNING", null, 1, 0));
        status409("session-state-conflict", () -> service.takeover("p1", "bearer", "r1"));
    }

    @Test
    void takeoverDoesNotChangeStateBeforeASafePoint() {
        AgentRunEntity run = run("RUNNING", "s1", 3, 0);
        givenRun(run);
        when(registry.reserveTakeover("r1", 3000L)).thenReturn(false);

        status409("session-state-conflict", () -> service.takeover("p1", "bearer", "r1"));
        verify(runRepo, never()).casControl(anyString(), anyString(), anyString(), anyInt(), anyInt());
        verify(sessionClient, never()).transferControl(anyString(), anyString(), anyString(), anyString(), anyString(), anyInt());
    }

    @Test
    void takeoverMapsM2VersionConflictToSessionVersionConflict() {
        givenRun(run("RUNNING", "s1", 3, 0));
        when(runRepo.casControl("r1", "RUNNING", "WAITING_HUMAN", 3, 3)).thenReturn(1);
        when(registry.reserveTakeover("r1", 3000L)).thenReturn(true);
        when(credentials.get("r1")).thenReturn("tok");
        when(sessionClient.transferControl("s1", "p1", "tok", "HUMAN", "user_takeover", 3))
                .thenThrow(new M3ClientException(409, "session-version-conflict", "stale"));
        when(runRepo.casControl("r1", "WAITING_HUMAN", "RUNNING", 3, 3)).thenReturn(1);

        status409("session-version-conflict", () -> service.takeover("p1", "bearer", "r1"));
        verify(runRepo).casControl("r1", "WAITING_HUMAN", "RUNNING", 3, 3);
    }

    // ------------------------------------------------------------------ return

    @Test
    void returnTransfersBackToAgentAndWakesLoop() {
        givenRun(run("WAITING_HUMAN", "s1", 4, 0));
        when(credentials.get("r1")).thenReturn("tok");
        when(sessionClient.transferControl("s1", "p1", "tok", "AGENT", "user_release", 4))
                .thenReturn(new ControlInfo("AGENT", 5, 1L));
        when(runRepo.casControl("r1", "WAITING_HUMAN", "RUNNING", 4, 5)).thenReturn(1);

        RunStatusResponse resp = service.returnControl("p1", "bearer", "r1");

        assertEquals(RunStatus.RUNNING, resp.status());
        assertEquals(5, resp.controlVersion());
        verify(registry).wake("r1");
    }

    @Test
    void returnRejectsWhenNotWaitingHuman() {
        givenRun(run("RUNNING", "s1", 4, 0));
        status409("session-state-conflict", () -> service.returnControl("p1", "bearer", "r1"));
        verify(sessionClient, never()).transferControl(anyString(), anyString(), anyString(), anyString(), anyString(), anyInt());
    }

    // ------------------------------------------------------------------ confirm

    @Test
    void confirmRejectRequiresNoteAndVersion() {
        M3ApiException missingNote = assertThrows(M3ApiException.class,
                () -> service.confirm("p1", "bearer", "r1", new ConfirmRequest("reject", " ", 2)));
        assertEquals(400, missingNote.getStatus());
        M3ApiException missingVersion = assertThrows(M3ApiException.class,
                () -> service.confirm("p1", "bearer", "r1", new ConfirmRequest("approve", null, null)));
        assertEquals(400, missingVersion.getStatus());
        M3ApiException badDecision = assertThrows(M3ApiException.class,
                () -> service.confirm("p1", "bearer", "r1", new ConfirmRequest("maybe", null, 2)));
        assertEquals(400, badDecision.getStatus());
    }

    @Test
    void confirmRejectsWhenRunNotWaitingConfirm() {
        givenRun(run("RUNNING", "s1", 2, 0));
        status409("session-state-conflict",
                () -> service.confirm("p1", "bearer", "r1", new ConfirmRequest("approve", null, 2)));
    }

    @Test
    void confirmRejectsStaleControlVersionWithoutCallingM2() {
        givenRun(run("WAITING_CONFIRM", "s1", 2, 0));
        status409("session-version-conflict",
                () -> service.confirm("p1", "bearer", "r1", new ConfirmRequest("approve", null, 1)));
        verify(sessionClient, never()).transferControl(anyString(), anyString(), anyString(), anyString(), anyString(), anyInt());
    }

    @Test
    void confirmApproveTransfersToAgentAndResumesRunning() {
        givenRun(run("WAITING_CONFIRM", "s1", 2, 0));
        when(credentials.get("r1")).thenReturn("tok");
        when(sessionClient.transferControl("s1", "p1", "tok", "AGENT", "agent_handover", 2))
                .thenReturn(new ControlInfo("AGENT", 3, 1L));
        when(runRepo.casControl("r1", "WAITING_CONFIRM", "RUNNING", 2, 3)).thenReturn(1);

        ConfirmResponse resp = service.confirm("p1", "bearer", "r1", new ConfirmRequest("approve", null, 2));

        assertEquals(RunStatus.RUNNING, resp.status());
        assertEquals(0, resp.rejectCount());
        verify(registry).wake("r1");
    }

    @Test
    void confirmRejectBelowMaxCountsAndFeedsNoteBack() {
        givenRun(run("WAITING_CONFIRM", "s1", 2, 0));
        AgentRunEntity fresh = run("RUNNING", "s1", 3, 1);
        when(credentials.get("r1")).thenReturn("tok");
        when(sessionClient.transferControl("s1", "p1", "tok", "AGENT", "agent_handover", 2))
                .thenReturn(new ControlInfo("AGENT", 3, 1L));
        when(runRepo.casConfirmReject("r1", "RUNNING", 2, 3)).thenReturn(1);
        when(runRepo.findById("r1")).thenReturn(Optional.of(fresh));

        ConfirmResponse resp = service.confirm("p1", "bearer", "r1", new ConfirmRequest("reject", "按钮点错了", 2));

        assertEquals(RunStatus.RUNNING, resp.status());
        assertEquals(1, resp.rejectCount());
        verify(registry).setConfirmNote("r1", "按钮点错了");
        verify(registry).wake("r1");
        verify(finisher, never()).finishRejectedTwice(anyString());
    }

    @Test
    void confirmSecondRejectFinishesFailed() {
        givenRun(run("WAITING_CONFIRM", "s1", 2, 1));
        AgentRunEntity fresh = run("FAILED", "s1", 3, 2);
        when(credentials.get("r1")).thenReturn("tok");
        when(sessionClient.transferControl("s1", "p1", "tok", "AGENT", "agent_handover", 2))
                .thenReturn(new ControlInfo("AGENT", 3, 1L));
        when(runRepo.casConfirmReject("r1", "FAILED", 2, 3)).thenReturn(1);
        when(runRepo.findById("r1")).thenReturn(Optional.of(fresh));

        ConfirmResponse resp = service.confirm("p1", "bearer", "r1", new ConfirmRequest("reject", "还是不对", 2));

        assertEquals(RunStatus.FAILED, resp.status());
        assertEquals(2, resp.rejectCount());
        verify(finisher).finishRejectedTwice("r1");
        verify(registry, never()).wake("r1");
    }

    @Test
    void confirmWithoutRunReturns404() {
        when(runRepo.findByIdAndProjectId("r1", "p1")).thenReturn(Optional.empty());
        M3ApiException ex = assertThrows(M3ApiException.class,
                () -> service.confirm("p1", "bearer", "r1", new ConfirmRequest("approve", null, 2)));
        assertEquals(404, ex.getStatus());
        assertEquals("run-not-found", ex.getCode());
    }
}
