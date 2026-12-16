package com.minibrowser.server.m4;

import com.minibrowser.server.contract.model.Recording;
import com.minibrowser.server.contract.model.RecordingMode;
import com.minibrowser.server.contract.model.ReplayStatus;
import com.minibrowser.server.contract.model.ReplaySummary;
import com.minibrowser.server.contract.model.RunDetail;
import com.minibrowser.server.contract.model.RunStatus;
import com.minibrowser.server.m4.api.ReplayProblem;
import com.minibrowser.server.m4.port.RecordingReader;
import com.minibrowser.server.m4.port.RunReader;
import com.minibrowser.server.m4.service.ReplayService;
import com.minibrowser.server.m4.service.ReplayStatusResolver;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ReplayService 归属与聚合矩阵：所有读取都带 projectId，只按 C3 返回的 Run 自身 sessionId 读录像，
 * C3/C2 的归属错误原样透传，上游错配不泄露数据。
 */
class ReplayServiceTest {

    private static final long NOW = System.currentTimeMillis();
    private final ReplayStatusResolver resolver = new ReplayStatusResolver();

    @Test
    void noSessionDoesNotCallRecordingReader() {
        RunDetail run = run(RunStatus.QUEUED, null);
        AtomicBoolean recordingRead = new AtomicBoolean();

        ReplaySummary summary = new ReplayService(
                (projectId, authorization, runId) -> run,
                (projectId, authorization, sessionId) -> {
                    recordingRead.set(true);
                    return Optional.empty();
                },
                resolver
        ).get("project-1", null, run.getRunId());

        assertThat(summary.getReplayStatus()).isEqualTo(ReplayStatus.NO_SESSION);
        assertThat(summary.getRecording()).isNull();
        assertThat(recordingRead).isFalse();
    }

    @Test
    void recordingIsReturnedWithReadySummaryOnlyOnceStorageIsStillValid() {
        RunDetail run = run(RunStatus.SUCCEEDED, "session-1");
        Recording recording = new Recording(
                RecordingMode.KEYFRAMES, Recording.StatusEnum.READY, NOW + 60_000);
        recording.setFrameCount(12);

        ReplaySummary summary = new ReplayService(
                (projectId, authorization, runId) -> run,
                (projectId, authorization, sessionId) -> Optional.of(recording),
                resolver
        ).get("project-1", null, run.getRunId());

        assertThat(summary.getReplayStatus()).isEqualTo(ReplayStatus.READY);
        assertThat(summary.getRecording()).isSameAs(recording);
    }

    @Test
    void runAndRecordingAreReadWithSameProjectAuthorizationAndRunOwnedSession() {
        UUID runId = UUID.randomUUID();
        RunDetail run = new RunDetail(runId, UUID.randomUUID(), RunStatus.SUCCEEDED, 1, NOW)
                .sessionId("session-1");
        Recording recording = new Recording(
                RecordingMode.KEYFRAMES, Recording.StatusEnum.READY, NOW + 60_000);

        AtomicReference<String> runProject = new AtomicReference<>();
        AtomicReference<String> runAuth = new AtomicReference<>();
        AtomicReference<UUID> requestedRunId = new AtomicReference<>();
        AtomicReference<String> recordingProject = new AtomicReference<>();
        AtomicReference<String> recordingAuth = new AtomicReference<>();
        AtomicReference<String> recordingSession = new AtomicReference<>();

        RunReader runs = (projectId, authorization, requested) -> {
            runProject.set(projectId);
            runAuth.set(authorization);
            requestedRunId.set(requested);
            return run;
        };
        RecordingReader recordings = (projectId, authorization, sessionId) -> {
            recordingProject.set(projectId);
            recordingAuth.set(authorization);
            recordingSession.set(sessionId);
            return Optional.of(recording);
        };

        ReplaySummary summary = new ReplayService(runs, recordings, resolver)
                .get("project-1", "Bearer token", runId);

        assertThat(summary.getReplayStatus()).isEqualTo(ReplayStatus.READY);
        assertThat(summary.getRun()).isSameAs(run);
        assertThat(summary.getRecording()).isSameAs(recording);
        assertThat(runProject).hasValue("project-1");
        assertThat(runAuth).hasValue("Bearer token");
        assertThat(requestedRunId).hasValue(runId);
        assertThat(recordingProject).hasValue("project-1");
        assertThat(recordingAuth).hasValue("Bearer token");
        assertThat(recordingSession).hasValue("session-1");
    }

    @Test
    void blankProjectIdIsRejectedBeforeReadingRun() {
        RunDetail run = run(RunStatus.SUCCEEDED, "session-1");
        AtomicBoolean runRead = new AtomicBoolean();

        ReplayService service = new ReplayService(
                (projectId, authorization, runId) -> {
                    runRead.set(true);
                    return run;
                },
                (projectId, authorization, sessionId) -> Optional.empty(),
                resolver);

        assertThatThrownBy(() -> service.get("  ", "Bearer token", run.getRunId()))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(403);
                    assertThat(problem.code()).isEqualTo("project-mismatch");
                });
        assertThat(runRead).isFalse();
    }

    @Test
    void nullRunIdIsRejectedAsInvalidArgument() {
        AtomicBoolean runRead = new AtomicBoolean();
        ReplayService service = new ReplayService(
                (projectId, authorization, runId) -> {
                    runRead.set(true);
                    return null;
                },
                (projectId, authorization, sessionId) -> Optional.empty(),
                resolver);

        assertThatThrownBy(() -> service.get("project-1", "Bearer token", null))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(400);
                    assertThat(problem.code()).isEqualTo("invalid-argument");
                });
        assertThat(runRead).isFalse();
    }

    // ------------------------------------------------- C3 归属错误透传（不读 C2）

    @Test
    void runNotFoundInProjectIsPropagatedAs404() {
        UUID runId = UUID.randomUUID();
        ReplayService service = new ReplayService(
                (projectId, authorization, requested) -> {
                    throw new ReplayProblem(404, "run-not-found", "本项目内不存在该 Run，或已过保留期");
                },
                (projectId, authorization, sessionId) -> {
                    throw new AssertionError("C3 已判不存在，不应再读 C2 Recording");
                },
                resolver);

        assertThatThrownBy(() -> service.get("project-1", "Bearer token", runId))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(404);
                    assertThat(problem.code()).isEqualTo("run-not-found");
                });
    }

    @Test
    void runOwnedByAnotherProjectIsPropagatedAs403() {
        UUID runId = UUID.randomUUID();
        ReplayService service = new ReplayService(
                (projectId, authorization, requested) -> {
                    throw new ReplayProblem(403, "project-mismatch", "该 Run 不属于当前项目");
                },
                (projectId, authorization, sessionId) -> {
                    throw new AssertionError("C3 已判跨项目，不应再读 C2 Recording");
                },
                resolver);

        assertThatThrownBy(() -> service.get("project-2", "Bearer token", runId))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(403);
                    assertThat(problem.code()).isEqualTo("project-mismatch");
                });
    }

    @Test
    void unauthenticatedRunReadIsPropagatedAs401() {
        UUID runId = UUID.randomUUID();
        ReplayService service = new ReplayService(
                (projectId, authorization, requested) -> {
                    throw new ReplayProblem(401, "unauthenticated", "读取 Run 时登录态无效");
                },
                (projectId, authorization, sessionId) -> {
                    throw new AssertionError("未认证时不应再读 C2 Recording");
                },
                resolver);

        assertThatThrownBy(() -> service.get("project-1", "Bearer expired", runId))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(401);
                    assertThat(problem.code()).isEqualTo("unauthenticated");
                });
    }

    // ------------------------------------------------- 上游错配防护

    @Test
    void runWithDifferentRunIdThanRequestedIsRejectedWithoutReadingRecording() {
        UUID requested = UUID.randomUUID();
        RunDetail otherRun = new RunDetail(UUID.randomUUID(), UUID.randomUUID(),
                RunStatus.SUCCEEDED, 1, NOW).sessionId("session-of-another-run");
        AtomicBoolean recordingRead = new AtomicBoolean();

        ReplayService service = new ReplayService(
                (projectId, authorization, runId) -> otherRun,
                (projectId, authorization, sessionId) -> {
                    recordingRead.set(true);
                    return Optional.empty();
                },
                resolver);

        assertThatThrownBy(() -> service.get("project-1", "Bearer token", requested))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(500);
                    assertThat(problem.code()).isEqualTo("internal");
                    assertThat(problem.getMessage()).doesNotContain("session-of-another-run");
                });
        assertThat(recordingRead).isFalse();
    }

    @Test
    void nullRunFromC3IsRejectedWithoutReadingRecording() {
        AtomicBoolean recordingRead = new AtomicBoolean();
        ReplayService service = new ReplayService(
                (projectId, authorization, runId) -> null,
                (projectId, authorization, sessionId) -> {
                    recordingRead.set(true);
                    return Optional.empty();
                },
                resolver);

        assertThatThrownBy(() -> service.get("project-1", "Bearer token", UUID.randomUUID()))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(500);
                    assertThat(problem.code()).isEqualTo("internal");
                });
        assertThat(recordingRead).isFalse();
    }

    @Test
    void runWithoutTaskIdIsRejectedWithoutReadingRecording() {
        UUID runId = UUID.randomUUID();
        RunDetail run = new RunDetail(runId, null, RunStatus.SUCCEEDED, 1, NOW)
                .sessionId("session-1");
        AtomicBoolean recordingRead = new AtomicBoolean();
        ReplayService service = new ReplayService(
                (projectId, authorization, requested) -> run,
                (projectId, authorization, sessionId) -> {
                    recordingRead.set(true);
                    return Optional.empty();
                },
                resolver);

        assertThatThrownBy(() -> service.get("project-1", "Bearer token", runId))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(500);
                    assertThat(problem.code()).isEqualTo("internal");
                });
        assertThat(recordingRead).isFalse();
    }

    @Test
    void recordingOwnedByAnotherProjectIsPropagatedAs403() {
        RunDetail run = run(RunStatus.SUCCEEDED, "session-1");
        ReplayService service = new ReplayService(
                (projectId, authorization, runId) -> run,
                (projectId, authorization, sessionId) -> {
                    throw new ReplayProblem(403, "project-mismatch", "该 Recording 不属于当前项目");
                },
                resolver);

        assertThatThrownBy(() -> service.get("project-1", "Bearer token", run.getRunId()))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(403);
                    assertThat(problem.code()).isEqualTo("project-mismatch");
                });
    }

    // ------------------------------------------------- 状态聚合

    @Test
    void expiredRecordingIsStillAttachedWithExpiredSummary() {
        RunDetail run = run(RunStatus.SUCCEEDED, "session-1");
        Recording recording = new Recording(
                RecordingMode.KEYFRAMES, Recording.StatusEnum.READY, NOW - 60_000);

        ReplaySummary summary = new ReplayService(
                (projectId, authorization, runId) -> run,
                (projectId, authorization, sessionId) -> Optional.of(recording),
                resolver).get("project-1", "Bearer token", run.getRunId());

        assertThat(summary.getReplayStatus()).isEqualTo(ReplayStatus.EXPIRED);
        assertThat(summary.getRecording()).isSameAs(recording);
    }

    @Test
    void terminalRunWithUnsealedRecordingIsSummarizedAsFailedNotReady() {
        RunDetail run = run(RunStatus.SUCCEEDED, "session-1");
        Recording recording = new Recording(
                RecordingMode.KEYFRAMES, Recording.StatusEnum.RECORDING, NOW + 60_000);

        ReplaySummary summary = new ReplayService(
                (projectId, authorization, runId) -> run,
                (projectId, authorization, sessionId) -> Optional.of(recording),
                resolver).get("project-1", "Bearer token", run.getRunId());

        assertThat(summary.getReplayStatus()).isEqualTo(ReplayStatus.FAILED);
        assertThat(summary.getRecording()).isSameAs(recording);
    }

    @Test
    void waitingConfigRunWithUnsealedRecordingIsSummarizedAsFailedNotRecording() {
        RunDetail run = run(RunStatus.WAITING_CONFIG, "session-1");
        Recording recording = new Recording(
                RecordingMode.KEYFRAMES, Recording.StatusEnum.RECORDING, NOW + 60_000);

        ReplaySummary summary = new ReplayService(
                (projectId, authorization, runId) -> run,
                (projectId, authorization, sessionId) -> Optional.of(recording),
                resolver).get("project-1", "Bearer token", run.getRunId());

        assertThat(summary.getReplayStatus()).isEqualTo(ReplayStatus.FAILED);
        assertThat(summary.getRecording()).isSameAs(recording);
    }

    @Test
    void waitingConfigRunWithDisabledRecordingIsDisabledNotRecording() {
        RunDetail run = run(RunStatus.WAITING_CONFIG, "session-1");

        ReplaySummary summary = new ReplayService(
                (projectId, authorization, runId) -> run,
                (projectId, authorization, sessionId) -> Optional.empty(),
                resolver).get("project-1", "Bearer token", run.getRunId());

        assertThat(summary.getReplayStatus()).isEqualTo(ReplayStatus.DISABLED);
        assertThat(summary.getRecording()).isNull();
    }

    private static RunDetail run(RunStatus status, String sessionId) {
        return new RunDetail(UUID.randomUUID(), UUID.randomUUID(), status, 1, NOW)
                .sessionId(sessionId);
    }
}
