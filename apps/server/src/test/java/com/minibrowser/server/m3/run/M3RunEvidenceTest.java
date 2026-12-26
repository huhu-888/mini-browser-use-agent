package com.minibrowser.server.m3.run;

import com.minibrowser.server.m3.agent.ModelClient;
import com.minibrowser.server.m3.agent.ModelResponse;
import com.minibrowser.server.m3.client.*;
import com.minibrowser.server.m3.model.RunEventType;
import com.minibrowser.server.m3.model.RunStatus;
import com.minibrowser.server.m3.model.TaskSource;
import com.minibrowser.server.m3.repo.AgentCaseRepository;
import com.minibrowser.server.m3.repo.AgentRunRepository;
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
                .thenReturn(new SnapshotRefInfo("snap-step.jpg", "/short-lived", capturedAt));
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
        assertThat(event.step()).isEqualTo(1);
        List<RunArtifact> frames = frames(id);
        assertThat(frames).hasSize(1);
        RunArtifact frame = frames.get(0);
        assertThat(frame.seq()).isEqualTo(event.seq());
        assertThat(frame.artifactKey()).isEqualTo(event.screenshotKey());
        assertThat(frame.ts()).isEqualTo(capturedAt);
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
    void invalidModelOutputStillCapturesFinalFrameBeforeClosingBrowser() {
        when(model.chat(anyList())).thenReturn(decision("invalid"));
        when(sessions.createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(1)))
                .thenReturn(new SnapshotRefInfo("snap-error.jpg", "/temp", System.currentTimeMillis()));
        String id = submitManual();
        RunDetail run = queries.getRun(PROJECT, TOKEN, id);
        assertThat(run.status()).isEqualTo(RunStatus.FAILED);
        assertThat(run.errorCode()).isEqualTo("MODEL_OUTPUT_INVALID");
        assertThat(run.evidenceScreenshots()).containsExactly(new EvidenceShot(1, "snap-error.jpg"));
        var order = inOrder(sessions);
        order.verify(sessions).createSnapshot(eq(SESSION), eq(PROJECT), eq(TOKEN), any(), eq(1));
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
