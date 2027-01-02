package com.minibrowser.server.m3.run;

import com.minibrowser.server.m3.agent.ModelClient;
import com.minibrowser.server.m3.agent.ModelCallException;
import com.minibrowser.server.m3.agent.ModelResponse;
import com.minibrowser.server.m3.client.*;
import com.minibrowser.server.m3.model.RunEventType;
import com.minibrowser.server.m3.model.RunStatus;
import com.minibrowser.server.m3.model.TaskSource;
import com.minibrowser.server.m3.repo.AgentCaseRepository;
import com.minibrowser.server.m3.repo.AgentRunRepository;
import com.minibrowser.server.m3.repo.AgentTaskRepository;
import com.minibrowser.server.m3.event.RunEventWriter;
import com.minibrowser.server.m3.web.M3ApiException;
import org.springframework.transaction.PlatformTransactionManager;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import com.minibrowser.server.m3.service.CaseSeeder;
import com.minibrowser.server.m3.service.CaseService;
import com.minibrowser.server.m3.service.ControlService;
import com.minibrowser.server.m3.service.QueryService;
import com.minibrowser.server.m3.service.TaskService;
import com.minibrowser.server.m3.web.dto.M3Dtos.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 使用真实的 M3 队列、执行循环、H2 和查询服务，仅替换跨模块客户端和模型。 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:m3evidence;DB_CLOSE_DELAY=-1")
class M3RunEvidenceTest {
    private static final String PROJECT = "test-project";
    private static final String TOKEN = "test-token";
    private static final String SESSION = "test-session";
    private static final String URL = "https://example.com/";
    private static final ModelResponse FINISH = decision("{\"action\":\"finish\",\"result\":{\"title\":\"Example\"}}");
    private static final ModelResponse EXTRACT = decision("{\"action\":\"extract\",\"args\":{}}");

    @Autowired TaskService tasks;
    @Autowired AgentTaskRepository taskRepo;
    @Autowired RunEventWriter eventWriter;
    @Autowired PlatformTransactionManager transactions;
    @Autowired RunExecutor executor;
    @Autowired RunCredentials credentials;
    @Autowired com.minibrowser.server.m3.config.M3Properties properties;
    @Autowired RunRegistry registry;
    @Autowired AgentRunRepository runs;
    @Autowired ControlService control;
    @Autowired CaseSeeder seeder;
    @Autowired JdbcTemplate jdbc;
    @Autowired AgentCaseRepository caseRepository;
    @Autowired CaseService cases;
    @Autowired QueryService queries;
    @MockBean SessionClient sessions;
    @MockBean ModelClient model;
    @MockBean MediaClient media;
    @MockBean ProfileClient profiles;
    @MockBean ObservationReporter reporter;

    @BeforeEach
    void startBrowser() {
        when(sessions.createSession(eq(PROJECT), eq(TOKEN), any())).thenReturn(
                new SessionInfo(SESSION, PROJECT, null, "READY", "AGENT", 1, null, null, null));
        when(sessions.observe(SESSION, PROJECT, TOKEN)).thenReturn(new ObservationInfo(
                "obs", "AGENT", 1, URL, "Example", null, new ScreenshotInfo("obs-temp.jpg", "/temp"),
                List.of(), 0, false, null, System.currentTimeMillis()));
    }

    @Test
    @Transactional
    void reseedingPreservesEditsAndDoesNotReactivateDisabledCases() throws Exception {
        String id = cases.listCases().items().get(0).caseId();
        var row = caseRepository.findById(id).orElseThrow();
        row.setEnabled(false);
        row.setTitle("自定义标题");
        caseRepository.saveAndFlush(row);
        seeder.run(null);
        assertThat(caseRepository.count()).isEqualTo(5);
        assertThat(cases.listCases().items()).hasSize(4);
        assertThat(caseRepository.findById(id).orElseThrow().getTitle()).isEqualTo("自定义标题");
    }

    @Test
    @Transactional
    void startupLeavesAnExternallySeededCatalogAlone() throws Exception {
        // 模拟由外部 SQL 初始化的五条记录，ID 与 code 都不同，含停用配置。
        jdbc.update("UPDATE agent_case SET id = RANDOM_UUID(), code = CONCAT('team-', code), enabled = FALSE");
        seeder.run(null);
        assertThat(caseRepository.count()).isEqualTo(5);
        assertThat(cases.listCases().items()).isEmpty();
    }

    @Test
    void emptyCatalogHasOneCasePerTeamDemoSite() {
        assertThat(cases.listCases().items())
                .extracting(item -> java.net.URI.create(item.startUrl()).getHost().replaceFirst("^www\\.", ""))
                .containsExactlyInAnyOrder("example.com", "books.toscrape.com", "quotes.toscrape.com",
                        "saucedemo.com", "httpbin.org");
    }

    @Test
    void fiveParameterizedCasesCanStartATask() {
        List<CaseItem> items = cases.listCases().items();
        assertThat(items).hasSize(5).extracting(CaseItem::code).doesNotHaveDuplicates();
        for (CaseItem item : items) {
            UUID.fromString(item.caseId());
            assertThat(item.params()).isNotEmpty();
            assertThat(render(item)).doesNotContain("{{").isNotBlank();
        }
        CaseItem item = items.get(0);
        when(model.chat(anyList())).thenReturn(FINISH);
        String id = submit(new RunTaskRequest(render(item), item.startUrl(), item.title(), item.caseId(),
                null, null, null, null, null, TaskSource.MANUAL));
        assertThat(queries.getRun(PROJECT, TOKEN, id).status()).isEqualTo(RunStatus.SUCCEEDED);
    }

    @Test
    void workflowWithCurrentProfileCreatesOneReplayableFrameForTheCompletedStep() {
        String profile = "prof_case01";
        when(profiles.getProfile(PROJECT, TOKEN, profile)).thenReturn(new ProfileInfo(
                profile, "prf_prof_case01@v3", "Example", URL, "VALID", 3, 3, 1, null, null, null, null, null));
        when(model.chat(anyList())).thenReturn(EXTRACT, FINISH);
        long capturedAt = System.currentTimeMillis();
        when(sessions.createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(1)))
                .thenReturn(new SnapshotRefInfo("snap-step.jpg", "/short-lived", capturedAt,
                        66960L, 1280, 720));
        String id = submit(new RunTaskRequest("读取标题", URL, null, null, profile, 3,
                null, null, null, TaskSource.WORKFLOW));
        verify(sessions).createSession(eq(PROJECT), eq(TOKEN), argThat(cmd ->
                id.equals(cmd.correlationId()) && "prf_prof_case01@v3".equals(cmd.profileRef()) && "run".equals(cmd.purpose())));
        RunDetail detail = queries.getRun(PROJECT, TOKEN, id);
        assertThat(detail.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(detail.evidenceScreenshots()).containsExactly(new EvidenceShot(1, "snap-step.jpg"));
        List<TaskEvent> events = events(id);
        assertThat(events).filteredOn(e -> e.type() != RunEventType.ARTIFACT_SCREENSHOT)
                .allMatch(e -> e.screenshotKey() == null);
        TaskEvent event = events.stream().filter(e -> e.type() == RunEventType.ARTIFACT_SCREENSHOT)
                .findFirst().orElseThrow();
        assertThat(event.seq()).isLessThan(events.get(events.size() - 1).seq());
        assertThat(event.screenshotKey()).isEqualTo("snap-step.jpg");
        assertThat(event.payload()).doesNotContainKey("captureReason");
        assertThat(event.step()).isEqualTo(1);
        List<RunArtifact> frames = frames(id);
        assertThat(frames).hasSize(1);
        RunArtifact frame = frames.get(0);
        assertThat(frame.seq()).isEqualTo(event.seq());
        assertThat(frame.artifactKey()).isEqualTo(event.screenshotKey());
        assertThat(frame.ts()).isEqualTo(capturedAt);
        assertThat(frame.sizeBytes()).isEqualTo(66960L);
        assertThat(frame.width()).isEqualTo(1280);
        assertThat(frame.height()).isEqualTo(720);
        assertThat(frame.retentionUntil()).isNull();
        assertThat(frame.contentPath()).isEqualTo("/api/runs/" + id + "/artifacts/content?seq=" + event.seq());
        when(media.reSign(PROJECT, TOKEN, "snap-step.jpg")).thenReturn("/fresh");
        assertThat(queries.resolveArtifactLocation(PROJECT, TOKEN, id, event.seq())).isEqualTo("/fresh");
    }

    @Test
    void invalidActionIsReportedAsBadInputAndTheModelGetsACorrection() {
        when(model.chat(anyList())).thenReturn(
                decision("{\"action\":\"navigate\",\"args\":{\"url\":\"https://example.com/\"}}"), FINISH);
        when(sessions.act(eq(SESSION), eq(PROJECT), eq(TOKEN), any())).thenThrow(
                new M3ClientException(400, "invalid-argument", "observationId 必填"));
        String id = submitManual();
        var rejected = events(id).stream().filter(e -> e.type() == RunEventType.AGENT_OBSERVE)
                .findFirst().orElseThrow();
        assertThat(rejected.errorCode()).isEqualTo("ACTION_FAILED");
        assertThat(rejected.errorMessage()).contains("HTTP 400", "invalid-argument", "observationId");
        verify(model).chat(argThat(messages -> messages.stream().anyMatch(message ->
                message.content().contains("HTTP 400") && message.content().contains("参数"))));
        verify(sessions, times(1)).act(eq(SESSION), eq(PROJECT), eq(TOKEN), any());
    }

    @Test
    void assertionDuringDecisionClosesSessionAndPersistsOneSafeFailure() {
        when(model.chat(anyList())).thenThrow(new AssertionError("private-model-detail"));
        String id = submitManual();
        var run = queries.getRun(PROJECT, TOKEN, id);
        assertThat(run.status()).isEqualTo(RunStatus.FAILED);
        assertThat(run.errorCode()).isEqualTo("INTERNAL");
        assertThat(run.errorMessage()).doesNotContain("private-model-detail");
        assertThat(events(id)).filteredOn(e -> e.type() == RunEventType.RUN_FINISHED).hasSize(1);
        verify(sessions, never()).act(any(), any(), any(), any());
        await().atMost(Duration.ofSeconds(3)).until(() -> !credentials.contains(id) && registry.isIdle(id));
    }

    @Test
    void workerLossDuringActNeverReplaysAnUncertainAction() {
        when(model.chat(anyList())).thenReturn(decision("{\"action\":\"wait\",\"args\":{\"ms\":1}}"));
        when(sessions.act(eq(SESSION), eq(PROJECT), eq(TOKEN), any()))
                .thenThrow(new M3ClientException(503, "worker-unavailable", "connection closed"));
        String id = submitManual();
        assertThat(queries.getRun(PROJECT, TOKEN, id).errorCode()).isEqualTo("SESSION_LOST");
        assertThat(events(id)).filteredOn(e -> e.type() == RunEventType.RUN_FINISHED).hasSize(1);
        verify(sessions).act(eq(SESSION), eq(PROJECT), eq(TOKEN), any());
        verify(model).chat(anyList());
        await().atMost(Duration.ofSeconds(3)).until(() -> !credentials.contains(id) && registry.isIdle(id));
    }

    @Test
    void excessiveWaitIsCorrectedBeforeM2WithoutSpendingAnActionStep() {
        when(model.chat(anyList())).thenReturn(
                decision("{\"action\":\"wait\",\"args\":{\"milliseconds\":10001}}"), FINISH);
        var run = queries.getRun(PROJECT, TOKEN, submitManual());
        assertThat(run.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run.stepsUsed()).isZero();
        verify(sessions, never()).act(any(), any(), any(), any());
        verify(model).chat(argThat(messages -> messages.stream().anyMatch(m ->
                "user".equals(m.role()) && m.content().contains("wait.ms") && m.content().contains("10000"))));
    }

    @Test
    void missingSessionIdFinishesInsteadOfLeavingAQueuedTask() {
        when(sessions.createSession(eq(PROJECT), eq(TOKEN), any())).thenReturn(
                new SessionInfo("  ", PROJECT, null, "READY", "AGENT", 1, null, null, null));
        String id = tasks.create(PROJECT, TOKEN, "user", manualRequest()).runId();
        await().atMost(Duration.ofSeconds(4)).until(() -> !credentials.contains(id));
        assertThat(queries.getRun(PROJECT, TOKEN, id).errorCode()).isEqualTo("INTERNAL");
        assertThat(events(id)).filteredOn(e -> e.type() == RunEventType.RUN_FINISHED).hasSize(1);
        verify(sessions, never()).observe(any(), any(), any());
        verifyNoInteractions(model);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"http", "prefixed", "business", "mixed"})
    void repeatedControlConflictsShareOneBoundedRetryPolicy(String mode) {
        AtomicInteger calls = new AtomicInteger();
        when(model.chat(anyList())).thenReturn(decision("{\"action\":\"wait\",\"args\":{\"ms\":1}}"));
        when(sessions.act(eq(SESSION), eq(PROJECT), eq(TOKEN), any())).thenAnswer(invocation -> {
            int n = calls.incrementAndGet();
            if ("prefixed".equals(mode)) throw new M3ClientException(409, "m2/session-state-conflict", "请刷新");
            if ("http".equals(mode) || ("mixed".equals(mode) && n % 2 == 0)) {
                throw new M3ClientException(409, "session-version-conflict", "控制版本已变化");
            }
            return new ActionOutcome(false, "wait", 1, false, false, URL, 1, "AGENT", "SESSION_STATE_CONFLICT", "冲突");
        });
        String id = submitManual();
        assertThat(calls.get()).isEqualTo(5);
        assertThat(queries.getRun(PROJECT, TOKEN, id).errorCode()).isEqualTo("SESSION_LOST");
        assertThat(events(id)).filteredOn(e -> e.type() == RunEventType.AGENT_OBSERVE)
                .hasSize(5).allMatch(e -> "SESSION_STATE_CONFLICT".equals(e.errorCode()));
        assertThat(events(id)).filteredOn(e -> e.type() == RunEventType.RUN_FINISHED).hasSize(1);
    }

    @Test
    void unrelatedActionFailureBreaksTheControlConflictStreak() {
        ModelResponse wait = decision("{\"action\":\"wait\",\"args\":{\"ms\":1}}");
        when(model.chat(anyList())).thenReturn(wait, wait, wait, wait, wait, wait, FINISH);
        AtomicInteger calls = new AtomicInteger();
        when(sessions.act(eq(SESSION), eq(PROJECT), eq(TOKEN), any())).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 4) throw new M3ClientException(400, "invalid-argument", "输入格式错误");
            throw new M3ClientException(409, "session-state-conflict", "请同步状态");
        });
        assertThat(queries.getRun(PROJECT, TOKEN, submitManual()).status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(calls.get()).isEqualTo(6);
    }

    @Test
    void invalidModelOutputStillCapturesFinalFrameBeforeClosingBrowser() {
        when(model.chat(anyList())).thenReturn(decision("invalid"));
        // 连续非法输出发生在动作之前：0 个已完成步骤，证据帧与上报语义一致地记为 step=0。
        when(sessions.createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(0)))
                .thenReturn(new SnapshotRefInfo("snap-error.jpg", "/temp", System.currentTimeMillis()));
        String id = submitManual();
        RunDetail run = queries.getRun(PROJECT, TOKEN, id);
        assertThat(run.status()).isEqualTo(RunStatus.FAILED);
        assertThat(run.errorCode()).isEqualTo("MODEL_OUTPUT_INVALID");
        assertThat(run.stepsUsed()).isZero();
        assertThat(run.evidenceScreenshots()).containsExactly(new EvidenceShot(0, "snap-error.jpg"));
        var order = inOrder(sessions);
        order.verify(sessions).createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(0));
        order.verify(sessions).stopSession(SESSION, PROJECT, TOKEN);
    }

    @Test
    void snapshotOutageAndTemporaryKeyDoNotCorruptTheRun() {
        when(model.chat(anyList())).thenReturn(EXTRACT, EXTRACT, FINISH);
        when(sessions.createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), anyInt()))
                .thenThrow(new M3ClientException(503, "unavailable", "test"))
                .thenReturn(new SnapshotRefInfo("obs-invalid.jpg", "/temp", System.currentTimeMillis()));
        String id = submitManual();
        assertThat(queries.getRun(PROJECT, TOKEN, id).status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(frames(id)).isEmpty();
        assertThat(events(id)).allMatch(e -> e.screenshotKey() == null);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0, 500, 502, 504})
    void uncertainCreationNeverResubmitsOrAdoptsASession(int status) {
        when(sessions.createSession(eq(PROJECT), eq(TOKEN), any()))
                .thenThrow(new M3ClientException(status, "network-error", "response lost"));
        when(sessions.hasReadySession(eq(PROJECT), eq(TOKEN), anyString())).thenReturn(true);
        String id = tasks.create(PROJECT, TOKEN, "user", manualRequest()).runId();
        await().untilAsserted(() -> assertThat(events(id)).last().extracting(TaskEvent::type)
                .isEqualTo(RunEventType.RUN_FINISHED));
        assertThat(queries.getRun(PROJECT, TOKEN, id).errorCode()).isEqualTo("INTERNAL");
        verify(sessions).createSession(eq(PROJECT), eq(TOKEN), any());
        verify(sessions).hasReadySession(PROJECT, TOKEN, id);
        verify(sessions, never()).stopSession(anyString(), anyString(), anyString());
        verifyNoInteractions(model);
    }

    @Test
    void capacityRefusalStaysOutsideTheDatabaseAndDispatchRefusalFinishesTheSavedRun() {
        var pool = mock(ExecutorService.class);
        doThrow(new RejectedExecutionException("fixture")).when(pool).execute(any());
        var failed = new AtomicReference<String>();
        var scheduler = new RunScheduler(1, 0, executor::execute, pool, id -> {
            failed.set(id);
            executor.rejectBeforeStart(id);
        });
        var isolated = new TaskService(taskRepo, runs, caseRepository, profiles, scheduler,
                credentials, eventWriter, properties, transactions);
        var reservation = scheduler.reserve();
        long before = runs.count();
        var full = org.junit.jupiter.api.Assertions.assertThrows(M3ApiException.class,
                () -> isolated.create(PROJECT, TOKEN, "user", manualRequest()));
        assertThat(full.getStatus()).isEqualTo(429);
        assertThat(full.getCode()).isEqualTo("queue-full");
        assertThat(full.getHeaders()).containsEntry("Retry-After", "1").containsEntry("X-RateLimit-Remaining", "0");
        assertThat(runs.count()).isEqualTo(before);
        scheduler.cancelReservation(reservation);

        var refused = org.junit.jupiter.api.Assertions.assertThrows(M3ApiException.class,
                () -> isolated.create(PROJECT, TOKEN, "user", manualRequest()));
        assertThat(refused.getStatus()).isEqualTo(500);
        var id = failed.get();
        assertThat(id).isNotBlank();
        assertThat(credentials.contains(id)).isFalse();
        var run = queries.getRun(PROJECT, TOKEN, id);
        assertThat(run.status()).isEqualTo(RunStatus.FAILED);
        assertThat(run.errorCode()).isEqualTo("INTERNAL");
        assertThat(events(id)).extracting(TaskEvent::type)
                .containsExactly(RunEventType.RUN_CREATED, RunEventType.RUN_FINISHED);
        assertThat(scheduler.isIdle()).isTrue();
        verify(sessions, never()).createSession(any(), any(), any());
    }

    @Test
    void m2CapacityBackoffRetriesInsideTheSameRun() {
        when(sessions.createSession(eq(PROJECT), eq(TOKEN), any()))
                .thenThrow(new M3ClientException(429, "worker-capacity-exhausted", "busy"))
                .thenReturn(new SessionInfo(SESSION, PROJECT, null, "READY", "AGENT", 1, null, null, null));
        when(model.chat(anyList())).thenReturn(FINISH);
        String id = submitManual();
        assertThat(queries.getRun(PROJECT, TOKEN, id).status()).isEqualTo(RunStatus.SUCCEEDED);
        verify(sessions, times(2)).createSession(eq(PROJECT), eq(TOKEN),
                argThat(command -> command.correlationId().equals(id)));
        assertThat(events(id)).filteredOn(e -> e.type() == RunEventType.RUN_CREATED).hasSize(1);
    }

    @Test
    void confirmedWorkerUnavailableCanRetryOnce() {
        when(sessions.createSession(eq(PROJECT), eq(TOKEN), any()))
                .thenThrow(new M3ClientException(503, "worker-unavailable", "cold"))
                .thenReturn(new SessionInfo(SESSION, PROJECT, null, "READY", "AGENT", 1, null, null, null));
        when(model.chat(anyList())).thenReturn(FINISH);
        assertThat(queries.getRun(PROJECT, TOKEN, submitManual()).status()).isEqualTo(RunStatus.SUCCEEDED);
        verify(sessions, times(2)).createSession(eq(PROJECT), eq(TOKEN), any());
    }

    @Test
    void expiredConfirmationFinishesOnceAndAnchorsTheFailureAtTheLastEvent() {
        when(model.chat(anyList())).thenReturn(decision("{\"action\":\"ask_human\",\"question\":\"继续？\"}"));
        when(sessions.transferControl(SESSION, PROJECT, TOKEN, "HUMAN", "agent_handover", 1))
                .thenReturn(new ControlInfo("HUMAN", 2, null));
        when(sessions.transferControl(SESSION, PROJECT, TOKEN, "AGENT", "agent_handover", 2))
                .thenThrow(new M3ClientException(409, "session-state-conflict", "stopped"));
        when(sessions.getSession(SESSION, PROJECT, TOKEN)).thenReturn(new SessionStatusInfo("STOPPED"));
        String id = tasks.create(PROJECT, TOKEN, "user", manualRequest()).runId();
        await().until(() -> registry.isParked(id));
        int seq = runs.pendingConfirmSeq(id);
        for (int attempt = 0; attempt < 2; attempt++) {
            var ex = org.junit.jupiter.api.Assertions.assertThrows(
                    com.minibrowser.server.m3.web.M3ApiException.class,
                    () -> control.confirm(PROJECT, TOKEN, id, new ConfirmRequest("approve", null, 2, seq)));
            assertThat(ex.getStatus()).isEqualTo(409);
        }
        RunDetail detail = queries.getRun(PROJECT, TOKEN, id);
        assertThat(detail.status()).isEqualTo(RunStatus.FAILED);
        assertThat(detail.errorCode()).isEqualTo("SESSION_EXPIRED");
        assertThat(events(id)).filteredOn(e -> e.type() == RunEventType.RUN_FINISHED).hasSize(1);
        assertThat(detail.failureSeq().longValue()).isEqualTo((long) events(id).size());
        verify(model).chat(anyList());
    }

    @Test
    void failedConfirmationWriteReturnsControlAndRollsBackTheGate() {
        when(model.chat(anyList())).thenReturn(decision("{\"action\":\"ask_human\",\"question\":\"继续？\"}"));
        when(sessions.transferControl(SESSION, PROJECT, TOKEN, "HUMAN", "agent_handover", 1))
                .thenReturn(new ControlInfo("HUMAN", 2, null));
        // 仅在此用例的内存库中拒绝新确认事件，验证 CAS 后的实际事务回滚。
        jdbc.execute("ALTER TABLE agent_run_event ADD CONSTRAINT fail_confirmation CHECK (type <> 'confirm.request') NOCHECK");
        try {
            String id = tasks.create(PROJECT, TOKEN, "user", manualRequest()).runId();
            await().atMost(Duration.ofSeconds(5)).until(() -> !credentials.contains(id));
            assertThat(queries.getRun(PROJECT, TOKEN, id).errorCode()).isEqualTo("INTERNAL");
            assertThat(events(id)).noneMatch(e -> e.type() == RunEventType.CONFIRM_REQUEST);
            assertThat(events(id)).filteredOn(e -> e.type() == RunEventType.RUN_FINISHED).hasSize(1);
            assertThat(runs.findById(id).orElseThrow().getControlVersion()).isEqualTo(1);
            verify(sessions).transferControl(SESSION, PROJECT, TOKEN, "AGENT", "user_release", 2);
        } finally {
            jdbc.execute("ALTER TABLE agent_run_event DROP CONSTRAINT fail_confirmation");
        }
    }

    @Test
    void confirmationUsesThePermanentFrameTakenBeforeHumanControl() {
        when(model.chat(anyList())).thenReturn(decision("{\"action\":\"ask_human\",\"question\":\"继续？\"}"));
        when(sessions.createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(1)))
                .thenReturn(new SnapshotRefInfo("snap-approval.jpg", "/temp", System.currentTimeMillis()));
        when(sessions.transferControl(SESSION, PROJECT, TOKEN, "HUMAN", "agent_handover", 1))
                .thenReturn(new ControlInfo("HUMAN", 2, null));
        String id = tasks.create(PROJECT, TOKEN, "user", manualRequest()).runId();
        try {
            await().atMost(Duration.ofSeconds(5)).until(() -> registry.isParked(id));
            assertThat(queries.getRun(PROJECT, TOKEN, id).status()).isEqualTo(RunStatus.WAITING_CONFIRM);
            assertThat(events(id)).filteredOn(e -> e.type() == RunEventType.CONFIRM_REQUEST)
                    .extracting(TaskEvent::screenshotKey).containsExactly("snap-approval.jpg");
            assertThat(frames(id)).extracting(RunArtifact::artifactKey).containsExactly("snap-approval.jpg");
            var order = inOrder(sessions);
            order.verify(sessions).createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(1));
            order.verify(sessions).transferControl(SESSION, PROJECT, TOKEN, "HUMAN", "agent_handover", 1);
        } finally {
            control.stop(PROJECT, id, new StopRunRequest("user"));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"approve", "reject", "changed"})
    void sensitiveClickRequiresOneMatchingApproval(String mode) {
        var click = decision("{\"action\":\"click\",\"args\":{\"ref\":1}}");
        when(model.chat(anyList())).thenReturn(click, click, FINISH);
        var original = new ObservationInfo("obs1", "AGENT", 1, URL, "购物车", null, null,
                List.of(new NodeInfo(1, "button", "确认支付", null, "button", null, true, false, true)),
                1, false, null, 1L, "总价 30 元", false, 7);
        var refreshed = new ObservationInfo("obs2", "AGENT", 3, URL, "购物车", null, null,
                original.nodes(), 1, false, null, 2L, "changed".equals(mode) ? "总价 90 元" : "总价 30 元", false, 7);
        when(sessions.observe(SESSION, PROJECT, TOKEN)).thenReturn(original, refreshed, refreshed);
        when(sessions.transferControl(SESSION, PROJECT, TOKEN, "HUMAN", "agent_handover", 1))
                .thenReturn(new ControlInfo("HUMAN", 2, null));
        when(sessions.transferControl(SESSION, PROJECT, TOKEN, "AGENT", "agent_handover", 2))
                .thenReturn(new ControlInfo("AGENT", 3, null));
        when(sessions.transferControl(SESSION, PROJECT, TOKEN, "HUMAN", "agent_handover", 3))
                .thenReturn(new ControlInfo("HUMAN", 4, null));
        when(sessions.act(eq(SESSION), eq(PROJECT), eq(TOKEN), any()))
                .thenReturn(new ActionOutcome(true, "click", 50, false, false, URL, 3, "AGENT", null, null));
        String id = tasks.create(PROJECT, TOKEN, "user", manualRequest()).runId();
        try {
            await().until(() -> registry.isParked(id));
            int seq = runs.pendingConfirmSeq(id);
            verify(sessions, never()).act(any(), any(), any(), any());
            control.confirm(PROJECT, TOKEN, id, new ConfirmRequest(
                    "reject".equals(mode) ? "reject" : "approve", "核对金额", 2, seq));
            if ("approve".equals(mode)) {
                await().until(() -> queries.getRun(PROJECT, TOKEN, id).status() == RunStatus.SUCCEEDED);
                verify(sessions).act(eq(SESSION), eq(PROJECT), eq(TOKEN),
                        argThat(cmd -> "click".equals(cmd.action()) && "obs2".equals(cmd.observationId())));
            } else {
                await().untilAsserted(() -> assertThat(runs.pendingConfirmSeq(id)).isGreaterThan(seq));
                verify(sessions, never()).act(any(), any(), any(), any());
            }
        } finally {
            if (!registry.isIdle(id)) {
                try { control.stop(PROJECT, id, new StopRunRequest("user")); }
                catch (com.minibrowser.server.m3.web.M3ApiException ex) { assertThat(ex.getStatus()).isEqualTo(409); }
            }
        }
    }

    @Test
    void slowDecisionRenewsAtCompletedStepAndCancelsTimerAtFinish() throws Exception {
        long original = properties.getDecisionSnapshotIntervalMs();
        var shot = new CountDownLatch(1);
        properties.setDecisionSnapshotIntervalMs(1000);
        try {
            when(model.chat(anyList())).thenAnswer(i -> {
                if (!shot.await(5, TimeUnit.SECONDS)) throw new AssertionError("no decision snapshot");
                return FINISH;
            });
            when(sessions.createSnapshot(SESSION, PROJECT, TOKEN, "decision", 0)).thenAnswer(i -> {
                shot.countDown();
                return new SnapshotRefInfo("snap-slow.jpg", "/temp", System.currentTimeMillis());
            });
            String id = submitManual();
            var run = queries.getRun(PROJECT, TOKEN, id);
            assertThat(run.status()).isEqualTo(RunStatus.SUCCEEDED);
            assertThat(run.stepsUsed()).isZero();
            assertThat(frames(id)).extracting(RunArtifact::artifactKey).containsExactly("snap-slow.jpg");
            assertThat(events(id)).filteredOn(e -> e.type() == RunEventType.ARTIFACT_SCREENSHOT)
                    .singleElement().satisfies(e -> {
                        assertThat(e.step()).isZero();
                        assertThat(e.payload()).containsEntry("captureReason", "decision");
                    });
            verify(sessions, after(1150).times(1)).createSnapshot(SESSION, PROJECT, TOKEN, "decision", 0);
        } finally {
            properties.setDecisionSnapshotIntervalMs(original);
        }
    }

    @Test
    void takeoverDuringSlowDecisionDiscardsTheOldResponseEvenAfterReturn() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(model.chat(anyList())).thenAnswer(call -> {
            entered.countDown();
            release.await(8, TimeUnit.SECONDS);
            return decision("{\"action\":\"wait\",\"args\":{\"ms\":500}}");
        }).thenReturn(FINISH);
        mockHandoff();
        String id = tasks.create(PROJECT, TOKEN, "user", manualRequest()).runId();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(control.takeover(PROJECT, TOKEN, id).controlVersion()).isEqualTo(2);
            assertThat(runs.updateControlVersion(id, 9)).isZero();
            assertThat(control.returnControl(PROJECT, TOKEN, id).controlVersion()).isEqualTo(3);
            assertThat(runs.updateControlVersion(id, 1)).isZero();
        } finally {
            release.countDown();
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> registry.isIdle(id));
        verify(sessions, never()).act(any(), any(), any(), any());
        verify(model, times(2)).chat(anyList());
        var run = queries.getRun(PROJECT, TOKEN, id);
        assertThat(run.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run.controlVersion()).isEqualTo(3);
        assertThat(run.tokensUsed()).isEqualTo(26);
    }

    @Test
    void takeoverWaitsForActAndItsFrameBeforeHandingOver() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        mockHandoff();
        mockBlockedAction(entered, release);
        when(sessions.createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(1)))
                .thenReturn(new SnapshotRefInfo("snap-act.jpg", "/temp", System.currentTimeMillis()));
        String id = tasks.create(PROJECT, TOKEN, "user", manualRequest()).runId();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        var handoff = java.util.concurrent.CompletableFuture.supplyAsync(() -> control.takeover(PROJECT, TOKEN, id));
        try {
            await().atMost(Duration.ofSeconds(2)).until(() -> registry.isTakeoverPending(id));
            var duplicate = org.junit.jupiter.api.Assertions.assertThrows(M3ApiException.class,
                    () -> control.takeover(PROJECT, TOKEN, id));
            assertThat(duplicate.getStatus()).isEqualTo(409);
            assertThat(registry.isTakeoverPending(id)).isTrue();
            assertThat(queries.getRun(PROJECT, TOKEN, id).status()).isEqualTo(RunStatus.RUNNING);
            verify(sessions, never()).transferControl(any(), any(), any(), any(), any(), anyInt());
        } finally {
            release.countDown();
        }
        try {
            assertThat(handoff.get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.WAITING_HUMAN);
            assertThat(frames(id)).extracting(RunArtifact::artifactKey).containsExactly("snap-act.jpg");
            var prefix = events(id);
            assertThat(prefix).extracting(TaskEvent::type).containsSubsequence(RunEventType.AGENT_OBSERVE,
                    RunEventType.ARTIFACT_SCREENSHOT, RunEventType.HUMAN_TAKEOVER);
            control.returnControl(PROJECT, TOKEN, id);
            await().atMost(Duration.ofSeconds(5)).until(() -> registry.isIdle(id));
            assertThat(events(id)).startsWith(prefix.toArray(TaskEvent[]::new));
            assertThat(events(id)).last().extracting(TaskEvent::type).isEqualTo(RunEventType.RUN_FINISHED);
        } finally {
            if (registry.isActive(id)) control.stop(PROJECT, id, new StopRunRequest("user"));
        }
    }

    @Test
    void stopDuringActKeepsRunFinishedLast() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        mockBlockedAction(entered, release);
        String id = tasks.create(PROJECT, TOKEN, "user", manualRequest()).runId();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            control.stop(PROJECT, id, new StopRunRequest("user"));
        } finally {
            release.countDown();
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> registry.isIdle(id));
        assertThat(events(id)).last().extracting(TaskEvent::type).isEqualTo(RunEventType.RUN_FINISHED);
        assertThat(frames(id)).isEmpty();
    }

    private void mockBlockedAction(CountDownLatch entered, CountDownLatch release) {
        when(model.chat(anyList())).thenReturn(decision("{\"action\":\"wait\",\"args\":{\"ms\":500}}"), FINISH);
        when(sessions.act(eq(SESSION), eq(PROJECT), eq(TOKEN), any())).thenAnswer(call -> {
            entered.countDown();
            release.await(8, TimeUnit.SECONDS);
            return new ActionOutcome(true, "wait", 500, false, false, URL, 1, "AGENT", null, null);
        });
    }

    private void mockHandoff() {
        when(sessions.observe(SESSION, PROJECT, TOKEN)).thenReturn(
                new ObservationInfo("obs-1", "AGENT", 1, URL, "Example", null, null, List.of(), 0, false, null, 1L),
                new ObservationInfo("obs-3", "AGENT", 3, URL, "Example", null, null, List.of(), 0, false, null, 2L));
        when(sessions.transferControl(SESSION, PROJECT, TOKEN, "HUMAN", "user_takeover", 1))
                .thenReturn(new ControlInfo("HUMAN", 2, null));
        when(sessions.transferControl(SESSION, PROJECT, TOKEN, "AGENT", "user_release", 2))
                .thenReturn(new ControlInfo("AGENT", 3, null));
    }

    @Test
    void stoppingDuringSnapshotDiscardsLateFrameAndKeepsRunFinishedLast() throws Exception {
        var requested = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(model.chat(anyList())).thenReturn(EXTRACT, FINISH);
        when(sessions.createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(1))).thenAnswer(call -> {
            requested.countDown();
            release.await(5, TimeUnit.SECONDS);
            return new SnapshotRefInfo("snap-late.jpg", "/temp", System.currentTimeMillis());
        });
        String id = tasks.create(PROJECT, TOKEN, "user", manualRequest()).runId();
        try {
            assertThat(requested.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(control.stop(PROJECT, id, new StopRunRequest("user")).status()).isEqualTo(RunStatus.STOPPED);
        } finally {
            release.countDown();
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> registry.isIdle(id));
        assertThat(frames(id)).isEmpty();
        assertThat(events(id)).last().extracting(TaskEvent::type).isEqualTo(RunEventType.RUN_FINISHED);
    }

    @Test
    void repeatedSnapshotKeyRollsBackBothRowsWithoutASequenceGap() {
        when(model.chat(anyList())).thenReturn(EXTRACT, EXTRACT, FINISH);
        when(sessions.createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), anyInt()))
                .thenReturn(new SnapshotRefInfo("snap-repeat.jpg", "/temp", System.currentTimeMillis()));
        String id = submitManual();
        verify(sessions).createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(2));
        assertThat(frames(id)).hasSize(1);
        assertThat(events(id)).filteredOn(e -> e.type() == RunEventType.ARTIFACT_SCREENSHOT).hasSize(1);
        assertThat(queries.getRun(PROJECT, TOKEN, id).status()).isEqualTo(RunStatus.SUCCEEDED);
    }

    private ProfileInfo profile(int version, String status) {
        return new ProfileInfo("prof_case01", "prf_prof_case01@v" + version, "Example", URL,
                status, version, version, 1, null, null, null, null, null);
    }

    private RunTaskRequest boundTask() {
        return new RunTaskRequest("读取标题", URL, null, null, "prof_case01", 3,
                null, null, null, TaskSource.MANUAL);
    }

    private ObservationInfo page(String url, String title, String role) {
        return new ObservationInfo("obs", "AGENT", 1, url, title, null, null,
                List.of(new NodeInfo(0, role, "Sign in", null, "input", null, true, false, true)),
                1, false, null, System.currentTimeMillis());
    }

    @Test
    void securityCenterReauthenticationReportsLoginRequiredBeforeCallingModel() {
        when(profiles.getProfile(PROJECT, TOKEN, "prof_case01")).thenReturn(profile(3, "VALID"));
        String expired = "Session expired. Sign in again";
        when(sessions.observe(SESSION, PROJECT, TOKEN)).thenReturn(new ObservationInfo(
                "obs", "AGENT", 1, URL + "account/security", "Sign In | Account Security", null, null,
                List.of(new NodeInfo(0, "password", "Current password", null, "input", null, true, false, true),
                        new NodeInfo(1, "button", "Sign in", null, "button", null, true, false, true)),
                2, false, null, System.currentTimeMillis(), expired, false, expired.length()));
        String id = submit(boundTask());
        await().untilAsserted(() -> verify(reporter).report(eq("prof_case01"), eq(3), eq("LOGIN_REQUIRED"),
                eq(id), eq(0), anyLong()));
        assertThat(queries.getRun(PROJECT, TOKEN, id).errorCode()).isEqualTo("LOGIN_REQUIRED");
        verifyNoInteractions(model);
    }

    @Test
    void loginBeforeFirstActionStopsWithoutSendingLoginPageToModel() {
        when(profiles.getProfile(PROJECT, TOKEN, "prof_case01")).thenReturn(profile(3, "VALID"));
        when(sessions.observe(SESSION, PROJECT, TOKEN)).thenReturn(page(URL + "login", "Sign in", "password"));
        when(model.chat(anyList())).thenReturn(FINISH);
        String id = submit(boundTask());
        await().untilAsserted(() -> verify(reporter).report(eq("prof_case01"), eq(3), eq("LOGIN_REQUIRED"),
                eq(id), eq(0), anyLong()));
        assertThat(queries.getRun(PROJECT, TOKEN, id).errorCode()).isEqualTo("LOGIN_REQUIRED");
        verifyNoInteractions(model);
    }

    @Test
    void logoutAfterTwoActionsUsesCompletedStepsEvenWhenReportingFails() {
        when(profiles.getProfile(PROJECT, TOKEN, "prof_case01")).thenReturn(profile(3, "VALID"));
        when(sessions.observe(SESSION, PROJECT, TOKEN)).thenReturn(
                page(URL, "Welcome", "link"), page(URL + "account", "Account", "link"),
                page(URL + "signin", "登录", "password"));
        when(model.chat(anyList())).thenReturn(EXTRACT, EXTRACT, FINISH);
        when(reporter.report(any(), any(), any(), any(), anyInt(), anyLong()))
                .thenThrow(new M3ClientException(403, "project-mismatch", "fixture"));
        String id = submit(boundTask());
        assertThat(queries.getRun(PROJECT, TOKEN, id).errorCode()).isEqualTo("LOGIN_REQUIRED");
        await().untilAsserted(() -> verify(reporter).report(eq("prof_case01"), eq(3), eq("LOGIN_REQUIRED"),
                eq(id), eq(2), anyLong()));
        verify(model, times(2)).chat(anyList());
    }

    @Test
    void zeroStepLoginWallStoresArtifactEventAndReportAtStepZero() {
        when(profiles.getProfile(PROJECT, TOKEN, "prof_case01")).thenReturn(profile(3, "VALID"));
        when(sessions.observe(SESSION, PROJECT, TOKEN)).thenReturn(page(URL + "login", "Sign in", "password"));
        when(model.chat(anyList())).thenReturn(FINISH);
        when(sessions.createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(0)))
                .thenReturn(new SnapshotRefInfo("snap-login-0.jpg", "/temp", System.currentTimeMillis()));

        String id = submit(boundTask());

        RunDetail run = queries.getRun(PROJECT, TOKEN, id);
        assertThat(run.status()).isEqualTo(RunStatus.FAILED);
        assertThat(run.errorCode()).isEqualTo("LOGIN_REQUIRED");
        assertThat(run.stepsUsed()).isZero();
        assertThat(run.evidenceScreenshots()).containsExactly(new EvidenceShot(0, "snap-login-0.jpg"));
        List<RunArtifact> frames = frames(id);
        assertThat(frames).singleElement().satisfies(frame -> {
            assertThat(frame.step()).isZero();
            assertThat(frame.artifactKey()).isEqualTo("snap-login-0.jpg");
        });
        List<TaskEvent> artifactEvents = events(id).stream()
                .filter(e -> e.type() == RunEventType.ARTIFACT_SCREENSHOT).toList();
        assertThat(artifactEvents).singleElement().satisfies(e -> {
            assertThat(e.step()).isZero();
            assertThat(e.screenshotKey()).isEqualTo("snap-login-0.jpg");
            assertThat(e.seq()).isEqualTo(frames.get(0).seq());
        });
        TaskEvent finished = events(id).get(events(id).size() - 1);
        assertThat(finished.type()).isEqualTo(RunEventType.RUN_FINISHED);
        assertThat(finished.status()).isEqualTo(RunStatus.FAILED);
        assertThat(finished.errorCode()).isEqualTo("LOGIN_REQUIRED");
        assertThat(artifactEvents.get(0).seq()).isLessThan(finished.seq());
        await().untilAsserted(() -> verify(reporter).report(eq("prof_case01"), eq(3), eq("LOGIN_REQUIRED"),
                eq(id), eq(0), anyLong()));
        verify(sessions).createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(0));
        verify(sessions, never()).createSnapshot(any(), any(), any(), any(), eq(1));
        verifyNoInteractions(model);
    }

    @Test
    void loginWallAfterOneActionKeepsDistinctTerminalEvidenceFrameAtSameStep() {
        when(profiles.getProfile(PROJECT, TOKEN, "prof_case01")).thenReturn(profile(3, "VALID"));
        when(sessions.observe(SESSION, PROJECT, TOKEN)).thenReturn(
                page(URL, "Welcome", "link"), page(URL + "signin", "登录", "password"));
        when(model.chat(anyList())).thenReturn(EXTRACT, FINISH);
        long capturedAt = System.currentTimeMillis();
        when(sessions.createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(1)))
                .thenReturn(new SnapshotRefInfo("snap-action-wall-1.jpg", "/temp", capturedAt),
                        new SnapshotRefInfo("snap-login-wall-frame.jpg", "/temp", capturedAt + 1));

        String id = submit(boundTask());

        RunDetail run = queries.getRun(PROJECT, TOKEN, id);
        assertThat(run.status()).isEqualTo(RunStatus.FAILED);
        assertThat(run.errorCode()).isEqualTo("LOGIN_REQUIRED");
        assertThat(run.stepsUsed()).isEqualTo(1);
        assertThat(run.evidenceScreenshots()).containsExactly(
                new EvidenceShot(1, "snap-action-wall-1.jpg"), new EvidenceShot(1, "snap-login-wall-frame.jpg"));
        List<RunArtifact> frames = frames(id);
        assertThat(frames).extracting(RunArtifact::step).containsExactly(1, 1);
        assertThat(frames).extracting(RunArtifact::artifactKey)
                .containsExactly("snap-action-wall-1.jpg", "snap-login-wall-frame.jpg");
        assertThat(frames).extracting(RunArtifact::seq).doesNotHaveDuplicates();
        assertThat(frames.get(0).seq()).isLessThan(frames.get(1).seq());
        List<TaskEvent> artifactEvents = events(id).stream()
                .filter(e -> e.type() == RunEventType.ARTIFACT_SCREENSHOT).toList();
        assertThat(artifactEvents).hasSize(2);
        assertThat(artifactEvents).extracting(TaskEvent::step).containsExactly(1, 1);
        assertThat(artifactEvents).extracting(TaskEvent::screenshotKey)
                .containsExactly("snap-action-wall-1.jpg", "snap-login-wall-frame.jpg");
        for (int i = 0; i < frames.size(); i++) {
            assertThat(artifactEvents.get(i).seq()).isEqualTo(frames.get(i).seq());
            assertThat(artifactEvents.get(i).screenshotKey()).isEqualTo(frames.get(i).artifactKey());
        }
        TaskEvent finished = events(id).get(events(id).size() - 1);
        assertThat(finished.type()).isEqualTo(RunEventType.RUN_FINISHED);
        assertThat(finished.status()).isEqualTo(RunStatus.FAILED);
        assertThat(finished.errorCode()).isEqualTo("LOGIN_REQUIRED");
        assertThat(finished.seq()).isGreaterThan(artifactEvents.get(1).seq());
        await().untilAsserted(() -> verify(reporter).report(eq("prof_case01"), eq(3), eq("LOGIN_REQUIRED"),
                eq(id), eq(1), anyLong()));
        verify(model, times(1)).chat(anyList());
        verify(sessions, times(2)).createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(1));
    }

    @Test
    void modelFailureAfterOneActionStillPersistsTerminalFrameAtSameStep() {
        when(model.chat(anyList())).thenReturn(EXTRACT).thenThrow(new ModelCallException("upstream unavailable"));
        long capturedAt = System.currentTimeMillis();
        when(sessions.createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(1)))
                .thenReturn(new SnapshotRefInfo("snap-action-model-1.jpg", "/temp", capturedAt),
                        new SnapshotRefInfo("snap-model-failure-frame.jpg", "/temp", capturedAt + 1));

        String id = submitManual();

        RunDetail run = queries.getRun(PROJECT, TOKEN, id);
        assertThat(run.status()).isEqualTo(RunStatus.FAILED);
        assertThat(run.errorCode()).isEqualTo("MODEL_ERROR");
        assertThat(run.stepsUsed()).isEqualTo(1);
        assertThat(run.evidenceScreenshots()).containsExactly(
                new EvidenceShot(1, "snap-action-model-1.jpg"), new EvidenceShot(1, "snap-model-failure-frame.jpg"));
        List<RunArtifact> frames = frames(id);
        assertThat(frames).extracting(RunArtifact::step).containsExactly(1, 1);
        assertThat(frames).extracting(RunArtifact::artifactKey)
                .containsExactly("snap-action-model-1.jpg", "snap-model-failure-frame.jpg");
        assertThat(frames).extracting(RunArtifact::seq).doesNotHaveDuplicates();
        List<TaskEvent> artifactEvents = events(id).stream()
                .filter(e -> e.type() == RunEventType.ARTIFACT_SCREENSHOT).toList();
        assertThat(artifactEvents).extracting(TaskEvent::step).containsExactly(1, 1);
        assertThat(artifactEvents).extracting(TaskEvent::screenshotKey)
                .containsExactly("snap-action-model-1.jpg", "snap-model-failure-frame.jpg");
        for (int i = 0; i < frames.size(); i++) {
            assertThat(artifactEvents.get(i).seq()).isEqualTo(frames.get(i).seq());
        }
        TaskEvent finished = events(id).get(events(id).size() - 1);
        assertThat(finished.type()).isEqualTo(RunEventType.RUN_FINISHED);
        assertThat(finished.status()).isEqualTo(RunStatus.FAILED);
        assertThat(finished.errorCode()).isEqualTo("MODEL_ERROR");
        assertThat(finished.seq()).isGreaterThan(artifactEvents.get(1).seq());
        verify(model, times(2)).chat(anyList());
        verify(sessions, times(2)).createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(1));
        verifyNoInteractions(reporter);
    }

    @Test
    void publicLoginLinkAndUnrelatedOriginDoNotExpireProfile() {
        when(profiles.getProfile(PROJECT, TOKEN, "prof_case01")).thenReturn(profile(3, "VALID"));
        when(sessions.observe(SESSION, PROJECT, TOKEN)).thenReturn(
                page(URL + "?next=/login", "Home", "link"),
                page("https://other.example/login", "Sign in", "password"));
        when(model.chat(anyList())).thenReturn(EXTRACT, FINISH);
        String id = submit(boundTask());
        assertThat(queries.getRun(PROJECT, TOKEN, id).status()).isEqualTo(RunStatus.SUCCEEDED);
        verifyNoInteractions(reporter);
    }

    @Test
    void changedVersionDoesNotReportALoginFailure() {
        when(profiles.getProfile(PROJECT, TOKEN, "prof_case01")).thenReturn(profile(3, "VALID"), profile(4, "EXPIRED"));
        String id = tasks.create(PROJECT, TOKEN, "user", boundTask()).runId();
        await().untilAsserted(() -> assertThat(events(id)).last().extracting(TaskEvent::type)
                .isEqualTo(RunEventType.RUN_FINISHED));
        assertThat(events(id)).anyMatch(e -> "profile-version-conflict".equals(e.errorCode()));
        verifyNoInteractions(reporter);
    }

    @Test
    void expiredQueuedProfileReportsOnceAndClosesForReconfiguration() {
        when(profiles.getProfile(PROJECT, TOKEN, "prof_case01")).thenReturn(profile(3, "VALID"), profile(3, "EXPIRED"));
        String id = tasks.create(PROJECT, TOKEN, "user", boundTask()).runId();
        await().untilAsserted(() -> verify(reporter).report(eq("prof_case01"), eq(3), eq("LOGIN_REQUIRED"),
                eq(id), eq(0), anyLong()));
        assertThat(queries.getRun(PROJECT, TOKEN, id).status()).isEqualTo(RunStatus.STOPPED);
        assertThat(events(id)).anyMatch(e -> "profile-login-required".equals(e.errorCode()));
        verifyNoInteractions(model);
    }

    @Test
    void sessionVersionConflictIsNotALoginWall() {
        when(profiles.getProfile(PROJECT, TOKEN, "prof_case01")).thenReturn(profile(3, "VALID"));
        when(sessions.createSession(eq(PROJECT), eq(TOKEN), any()))
                .thenThrow(new M3ClientException(409, "profile-version-conflict", "fixture"));
        String id = tasks.create(PROJECT, TOKEN, "user", boundTask()).runId();
        await().untilAsserted(() -> assertThat(events(id)).last().extracting(TaskEvent::type)
                .isEqualTo(RunEventType.RUN_FINISHED));
        assertThat(events(id)).anyMatch(e -> "profile-version-conflict".equals(e.errorCode()));
        verifyNoInteractions(reporter);
    }

    @Test
    void forbiddenSnapshotDoesNotRetry() {
        when(model.chat(anyList())).thenReturn(EXTRACT, FINISH);
        when(sessions.createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), anyInt()))
                .thenThrow(new M3ClientException(403, "project-mismatch", "fixture"));
        String id = submitManual();
        verify(sessions).createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(1));
        assertThat(frames(id)).isEmpty();
    }

    @Test
    void transientSnapshotFailureRetriesOnceWithoutDuplicatingEitherRow() {
        when(model.chat(anyList())).thenReturn(EXTRACT, FINISH);
        when(sessions.createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(1)))
                .thenThrow(new M3ClientException(503, "worker-unavailable", "fixture"))
                .thenReturn(new SnapshotRefInfo("snap-recovered.jpg", "/short", System.currentTimeMillis()));
        String id = submitManual();
        verify(sessions, times(2)).createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(1));
        assertThat(frames(id)).hasSize(1);
        assertThat(events(id)).filteredOn(e -> e.type() == RunEventType.ARTIFACT_SCREENSHOT)
                .singleElement().satisfies(e -> {
                    assertThat(e.seq()).isEqualTo(frames(id).get(0).seq());
                    assertThat(e.screenshotKey()).isEqualTo("snap-recovered.jpg");
                });
    }

    @Test
    void resultsEventsAndTaskResponsesShareTheSamePrivacyRules() {
        when(model.chat(anyList())).thenReturn(decision("""
                {"action":"finish","rationale":"记录已完成 Bearer PRIVATE_SUMMARY",
                 "result":{"title":"公开标题","items":[{"accessToken":"PRIVATE_RESULT","price":12}],
                           "url":"https://example.test/?token=PRIVATE_LINK&lang=zh"}}
                """));
        var request = new RunTaskRequest("读取公开标题 apiKey=PRIVATE_GOAL", URL + "?access_token=PRIVATE_URL",
                "隐私回归 password=PRIVATE_TITLE", null, null, null, null, null, null, TaskSource.MANUAL);
        String id = submit(request);
        var run = queries.getRun(PROJECT, TOKEN, id);
        assertThat(run.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run.result().toString()).contains("公开标题", "price=12", "lang=zh").doesNotContain("PRIVATE_");
        assertThat(queries.getTask(PROJECT, TOKEN, run.taskId(), id).toString()).doesNotContain("PRIVATE_");
        assertThat(queries.listTasks(PROJECT, 0, 20, null, "隐私回归").items().toString())
                .contains("隐私回归").doesNotContain("PRIVATE_");
        assertThat(jdbc.queryForMap("SELECT result, result_summary FROM agent_run WHERE id=?", id).toString())
                .contains("公开标题").doesNotContain("PRIVATE_");
        assertThat(jdbc.queryForList("SELECT payload FROM agent_run_event WHERE run_id=?", id).toString())
                .contains("公开标题").doesNotContain("PRIVATE_");

        // 模拟升级前已存在的结果。查询过滤的是响应副本，不重写历史。
        String legacy = "{\"title\":\"历史标题\",\"items\":[{\"api_key\":\"PRIVATE_LEGACY\"}]}";
        jdbc.update("UPDATE agent_run SET result=? WHERE id=?", legacy, id);
        jdbc.update("UPDATE agent_run_event SET payload=? WHERE run_id=? AND type='run.finished'",
                "{\"result\":" + legacy + "}", id);
        assertThat(queries.getRun(PROJECT, TOKEN, id).result().toString())
                .contains("历史标题").doesNotContain("PRIVATE_");
        assertThat(events(id).toString()).contains("历史标题").doesNotContain("PRIVATE_");
        assertThat(jdbc.queryForObject("SELECT result FROM agent_run WHERE id=?", String.class, id)).isEqualTo(legacy);
    }

    @Test
    void observationsAndTypeEventsDoNotCarrySensitiveFieldsIntoHistory() {
        var obs = new ObservationInfo("obs", "AGENT", 1, URL, "Example", null, null, List.of(
                new NodeInfo(1, "password", "Password", "FIELD_SECRET", "input", null, true, false, true),
                new NodeInfo(2, "textbox", "验证码", "CODE_SECRET", "input", null, true, false, true),
                new NodeInfo(3, "textbox", "Query", "PUBLIC_TEXT", "input", null, true, false, true)),
                3, false, null, 1L);
        when(sessions.observe(SESSION, PROJECT, TOKEN)).thenReturn(obs);
        var extract = new com.minibrowser.server.m3.agent.ActionParser().parse("{\"action\":\"extract\",\"ref\":1}");
        assertThat(RunExecutor.extractText(obs, extract)).doesNotContain("FIELD_SECRET");
        assertThat(RunExecutor.extractText(obs, null)).contains("PUBLIC_TEXT").doesNotContain("FIELD_SECRET", "CODE_SECRET");
        var messages = new java.util.concurrent.CopyOnWriteArrayList<String>();
        when(model.chat(anyList())).thenAnswer(i -> {
            List<com.minibrowser.server.m3.agent.ChatMessage> chat = i.getArgument(0);
            messages.add(chat.get(1).toWire().toString());
            return messages.size() == 1
                    ? decision("{\"action\":\"type\",\"args\":{\"ref\":1,\"text\":\"ACTION_SECRET\"}}") : FINISH;
        });
        when(sessions.act(eq(SESSION), eq(PROJECT), eq(TOKEN), any()))
                .thenReturn(new ActionOutcome(true, "type", 20, false, false, URL, 1, "AGENT", null, null));
        String id = submitManual();
        assertThat(messages).hasSize(2).allSatisfy(s ->
                assertThat(s).contains("PUBLIC_TEXT").doesNotContain("ACTION_SECRET", "FIELD_SECRET", "CODE_SECRET"));
        verify(sessions).act(eq(SESSION), eq(PROJECT), eq(TOKEN), argThat(cmd -> "ACTION_SECRET".equals(cmd.text())));
        String raw = jdbc.queryForObject("SELECT payload FROM agent_run_event WHERE run_id=? AND type='agent.action'",
                String.class, id);
        assertThat(raw).contains("ref").doesNotContain("ACTION_SECRET");
        jdbc.update("UPDATE agent_run_event SET payload=? WHERE run_id=? AND type='agent.action'",
                "{\"args\":{\"text\":\"LEGACY_SECRET\",\"ref\":1}}", id);
        assertThat(events(id).toString()).contains("ref").doesNotContain("LEGACY_SECRET");
        jdbc.update("UPDATE agent_run_event SET payload=? WHERE run_id=? AND type='agent.action'",
                "{\"truncated\":true,\"originalLength\":9000,\"preview\":\"LEGACY_PREVIEW\"}", id);
        assertThat(events(id).toString()).contains("originalLength").doesNotContain("LEGACY_PREVIEW");
    }

    @Test
    void dialogRequiresTakeoverEvenWhenModelAsksForApproval() {
        when(sessions.observe(SESSION, PROJECT, TOKEN)).thenReturn(new ObservationInfo(
                "obs", "AGENT", 1, URL, "Fixture", null, null, List.of(), 0, false,
                new DialogInfo("confirm", "Fixture"), 1L));
        when(model.chat(anyList())).thenReturn(decision("{\"action\":\"ask_human\",\"question\":\"继续？\"}"));
        when(sessions.transferControl(SESSION, PROJECT, TOKEN, "HUMAN", "agent_handover", 1))
                .thenReturn(new ControlInfo("HUMAN", 2, null));
        String id = tasks.create(PROJECT, TOKEN, "user", manualRequest()).runId();
        try {
            await().until(() -> registry.isParked(id));
            int seq = runs.pendingConfirmSeq(id);
            assertThat(events(id).get(seq - 1).payload()).containsEntry("manualOnly", true);
            var error = org.junit.jupiter.api.Assertions.assertThrows(M3ApiException.class, () ->
                    control.confirm(PROJECT, TOKEN, id, new ConfirmRequest("approve", null, 2, seq)));
            assertThat(error.getStatus()).isEqualTo(409);
            assertThat(runs.pendingConfirmSeq(id)).isEqualTo(seq);
            verify(sessions, never()).transferControl(any(), any(), any(), eq("AGENT"), any(), anyInt());
            verify(sessions, never()).act(any(), any(), any(), any());
        } finally {
            control.stop(PROJECT, id, new StopRunRequest("user"));
            await().until(() -> registry.isIdle(id));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"finish", "click", "ask_human"})
    void lateModelDecisionCannotDispatchOrSucceed(String action) throws Exception {
        var pool = mock(ExecutorService.class);
        var job = new AtomicReference<Runnable>();
        doAnswer(i -> { job.set(i.getArgument(0)); return null; }).when(pool).execute(any());
        var isolated = new TaskService(taskRepo, runs, caseRepository, profiles,
                new RunScheduler(1, 0, executor::execute, pool), credentials, eventWriter, properties, transactions);
        String id = isolated.create(PROJECT, TOKEN, "user", manualRequest()).runId();
        var row = runs.findById(id).orElseThrow();
        var deadline = java.time.Instant.now().plusMillis(900);
        row.setDeadlineAt(deadline);
        runs.saveAndFlush(row);
        when(model.chat(anyList())).thenAnswer(i -> {
            long remaining = Duration.between(java.time.Instant.now(), deadline).toMillis();
            Thread.sleep(Math.max(0, remaining) + 30);
            return switch (action) {
                case "click" -> decision("{\"action\":\"click\",\"ref\":1}");
                case "ask_human" -> decision("{\"action\":\"ask_human\",\"question\":\"继续？\"}");
                default -> FINISH;
            };
        });
        job.get().run();
        verify(model).chat(anyList());
        verify(sessions, never()).act(any(), any(), any(), any());
        verify(sessions, never()).transferControl(any(), any(), any(), any(), any(), anyInt());
        await().untilAsserted(() -> assertThat(queries.getRun(PROJECT, TOKEN, id).errorCode()).isEqualTo("LIMIT_TIME"));
        assertThat(events(id)).filteredOn(e -> e.type() == RunEventType.RUN_FINISHED).hasSize(1);
        assertThat(events(id)).noneMatch(e -> e.type() == RunEventType.AGENT_ACTION);
    }

    @Test
    void successWriteChecksThePersistedDeadline() {
        var pool = mock(ExecutorService.class);
        var job = new AtomicReference<Runnable>();
        doAnswer(i -> { job.set(i.getArgument(0)); return null; }).when(pool).execute(any());
        var isolated = new TaskService(taskRepo, runs, caseRepository, profiles,
                new RunScheduler(1, 0, executor::execute, pool), credentials, eventWriter, properties, transactions);
        String id = isolated.create(PROJECT, TOKEN, "user", manualRequest()).runId();
        when(model.chat(anyList())).thenAnswer(i -> {
            var row = runs.findById(id).orElseThrow();
            row.setDeadlineAt(java.time.Instant.now().minusSeconds(1));
            runs.saveAndFlush(row);
            return FINISH;
        });
        job.get().run();
        assertThat(queries.getRun(PROJECT, TOKEN, id).errorCode()).isEqualTo("LIMIT_TIME");
        assertThat(events(id)).filteredOn(e -> e.type() == RunEventType.RUN_FINISHED).hasSize(1);
    }

    private String submitManual() {
        return submit(manualRequest());
    }

    private RunTaskRequest manualRequest() {
        return new RunTaskRequest("读取标题", URL, null, null, null, null, null, null, null, TaskSource.MANUAL);
    }

    private String submit(RunTaskRequest request) {
        String id = tasks.create(PROJECT, TOKEN, "user", request).runId();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> verify(sessions).stopSession(SESSION, PROJECT, TOKEN));
        List<TaskEvent> events = events(id);
        assertThat(events).last().extracting(TaskEvent::type).isEqualTo(RunEventType.RUN_FINISHED);
        for (int i = 0; i < events.size(); i++) assertThat(events.get(i).seq()).isEqualTo(i + 1);
        return id;
    }

    private List<TaskEvent> events(String id) {
        return queries.listRunEvents(PROJECT, id, 0, 100).items();
    }

    private List<RunArtifact> frames(String id) {
        return queries.listRunArtifacts(PROJECT, id, "SCREENSHOT", 0, 100).items();
    }

    private static ModelResponse decision(String content) {
        return new ModelResponse(content, 10, 3, 0);
    }

    private static String render(CaseItem item) {
        String goal = item.goalTemplate();
        for (CaseParam param : item.params()) {
            assertThat(param.defaultValue()).isNotBlank();
            String key = "{{" + param.key() + "}}";
            assertThat(goal).contains(key);
            goal = goal.replace(key, param.defaultValue());
        }
        return goal;
    }
}
