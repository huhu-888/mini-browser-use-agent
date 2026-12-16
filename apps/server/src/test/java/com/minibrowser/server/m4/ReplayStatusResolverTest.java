package com.minibrowser.server.m4;

import com.minibrowser.server.contract.model.Recording;
import com.minibrowser.server.contract.model.RecordingMode;
import com.minibrowser.server.contract.model.ReplayStatus;
import com.minibrowser.server.contract.model.RunDetail;
import com.minibrowser.server.contract.model.RunStatus;
import com.minibrowser.server.m4.service.ReplayStatusResolver;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 回放状态机矩阵：状态由 Recording 决定 + “Run 已结束仍未封口 → FAILED”这一条收敛规则。
 * 覆盖“终态 Run + 未封口 Recording 不得 READY”“WAITING_CONFIG 不得无限 RECORDING”
 * “过期优先于 RECORDING/READY、DISABLED/FAILED 优先于过期”等边界。
 */
class ReplayStatusResolverTest {

    private static final long NOW = 1_800_000_000_000L;
    private final ReplayStatusResolver resolver = new ReplayStatusResolver();

    // ---------------------------------------------------------------- NO_SESSION

    @Test
    void noSessionWinsEvenWhenEveryOtherConditionWouldAlsoMatch() {
        RunDetail run = run(RunStatus.RUNNING, null);
        Recording recording = recording(Recording.StatusEnum.FAILED, NOW - 1);

        assertThat(resolver.resolve(run, recording, NOW)).isEqualTo(ReplayStatus.NO_SESSION);
    }

    @Test
    void blankSessionIdIsAlsoNoSession() {
        RunDetail run = run(RunStatus.SUCCEEDED, "   ");
        Recording recording = recording(Recording.StatusEnum.READY, NOW + 1);

        assertThat(resolver.resolve(run, recording, NOW)).isEqualTo(ReplayStatus.NO_SESSION);
    }

    // ------------------------------------------------- 终态/准终态 Run + 未封口 Recording

    @Test
    void terminalRunWithUnsealedRecordingIsNotReadyAndNotRecording() {
        Recording recording = recording(Recording.StatusEnum.RECORDING, NOW + 60_000);
        for (RunStatus status : new RunStatus[]{
                RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.STOPPED}) {
            assertThat(resolver.resolve(run(status, "session-1"), recording, NOW))
                    .as("run.status=%s, recording.status=RECORDING（已结束但未封口）", status)
                    .isEqualTo(ReplayStatus.FAILED);
        }
    }

    @Test
    void terminalRunWithoutSealedRecordingButFailedRecordingIsFailed() {
        Recording recording = recording(Recording.StatusEnum.FAILED, null);
        for (RunStatus status : new RunStatus[]{
                RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.STOPPED}) {
            assertThat(resolver.resolve(run(status, "session-1"), recording, NOW))
                    .as("run.status=%s, recording.status=FAILED", status)
                    .isEqualTo(ReplayStatus.FAILED);
        }
    }

    @Test
    void terminalRunWithSealedRecordingIsReady() {
        Recording recording = recording(Recording.StatusEnum.READY, NOW + 60_000);
        for (RunStatus status : new RunStatus[]{
                RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.STOPPED}) {
            assertThat(resolver.resolve(run(status, "session-1"), recording, NOW))
                    .as("run.status=%s, recording.status=READY（已封口）", status)
                    .isEqualTo(ReplayStatus.READY);
            assertThat(resolver.resolve(run(status, "session-1"), null, NOW))
                    .as("run.status=%s, 无 recording（未启用）", status)
                    .isEqualTo(ReplayStatus.DISABLED);
        }
    }

    // ------------------------------------------------- 未结束 Run 按 Recording 判定

    @Test
    void runningRunWithFailedRecordingIsFailedNotRecording() {
        RunDetail run = run(RunStatus.RUNNING, "session-1");
        Recording recording = recording(Recording.StatusEnum.FAILED, null);

        assertThat(resolver.resolve(run, recording, NOW)).isEqualTo(ReplayStatus.FAILED);
    }

    @Test
    void runningRunWithoutRecordingOrWithDisabledRecordingIsDisabled() {
        RunDetail run = run(RunStatus.RUNNING, "session-1");

        assertThat(resolver.resolve(run, null, NOW)).isEqualTo(ReplayStatus.DISABLED);
        assertThat(resolver.resolve(run, recording(Recording.StatusEnum.DISABLED, null), NOW))
                .isEqualTo(ReplayStatus.DISABLED);
    }

    @Test
    void runningRunWithLiveRecordingIsRecording() {
        Recording recording = recording(Recording.StatusEnum.RECORDING, NOW + 60_000);

        assertThat(resolver.resolve(run(RunStatus.RUNNING, "session-1"), recording, NOW))
                .isEqualTo(ReplayStatus.RECORDING);
    }

    @Test
    void pausedButRecoverableRunsWithLiveRecordingStayRecording() {
        Recording recording = recording(Recording.StatusEnum.RECORDING, NOW + 60_000);
        for (RunStatus status : new RunStatus[]{
                RunStatus.CREATED, RunStatus.QUEUED, RunStatus.WAITING_HUMAN, RunStatus.WAITING_CONFIRM}) {
            assertThat(resolver.resolve(run(status, "session-1"), recording, NOW))
                    .as("run.status=%s 仍可继续执行，未封口录像应保持 RECORDING", status)
                    .isEqualTo(ReplayStatus.RECORDING);
        }
    }

    @Test
    void runningRunWithSealedRecordingIsPlayable() {
        // M2 允许在会话仍运行时封口已有分段；Run 非终态不代表录像不可播。
        Recording recording = recording(Recording.StatusEnum.READY, NOW + 60_000);

        assertThat(resolver.resolve(run(RunStatus.RUNNING, "session-1"), recording, NOW))
                .isEqualTo(ReplayStatus.READY);
    }

    // ------------------------------------------------- WAITING_CONFIG 准终态

    @Test
    void waitingConfigIsJudgedByRecordingNotLingeringInRecording() {
        RunDetail waiting = run(RunStatus.WAITING_CONFIG, "session-1");

        assertThat(resolver.resolve(waiting, null, NOW)).isEqualTo(ReplayStatus.DISABLED);
        assertThat(resolver.resolve(waiting, recording(Recording.StatusEnum.DISABLED, null), NOW))
                .isEqualTo(ReplayStatus.DISABLED);
        assertThat(resolver.resolve(waiting, recording(Recording.StatusEnum.FAILED, null), NOW))
                .isEqualTo(ReplayStatus.FAILED);
        assertThat(resolver.resolve(waiting, recording(Recording.StatusEnum.READY, NOW + 60_000), NOW))
                .isEqualTo(ReplayStatus.READY);
        assertThat(resolver.resolve(waiting, recording(Recording.StatusEnum.READY, NOW - 1), NOW))
                .isEqualTo(ReplayStatus.EXPIRED);
        // 准终态不可能恢复执行：C2 仍报未封口时给出明确终态 FAILED，不再无限 RECORDING。
        assertThat(resolver.resolve(waiting, recording(Recording.StatusEnum.RECORDING, NOW + 60_000), NOW))
                .isEqualTo(ReplayStatus.FAILED);
    }

    // ------------------------------------------------- 全量 RunStatus × Recording 矩阵

    @Test
    void everyRunStatusResolvesFromRecordingAndWhetherRunCanStillProgress() {
        Recording unsealed = recording(Recording.StatusEnum.RECORDING, NOW + 60_000);
        Recording sealed = recording(Recording.StatusEnum.READY, NOW + 60_000);
        Recording failed = recording(Recording.StatusEnum.FAILED, null);
        Recording disabled = recording(Recording.StatusEnum.DISABLED, null);

        for (RunStatus status : RunStatus.values()) {
            RunDetail run = run(status, "session-1");
            ReplayStatus expectedForUnsealed = isFinished(status)
                    ? ReplayStatus.FAILED : ReplayStatus.RECORDING;
            assertThat(resolver.resolve(run, unsealed, NOW))
                    .as("RECORDING recording / run.status=%s", status).isEqualTo(expectedForUnsealed);
            assertThat(resolver.resolve(run, sealed, NOW))
                    .as("READY recording / run.status=%s", status).isEqualTo(ReplayStatus.READY);
            assertThat(resolver.resolve(run, failed, NOW))
                    .as("FAILED recording / run.status=%s", status).isEqualTo(ReplayStatus.FAILED);
            assertThat(resolver.resolve(run, disabled, NOW))
                    .as("DISABLED recording / run.status=%s", status).isEqualTo(ReplayStatus.DISABLED);
            assertThat(resolver.resolve(run, null, NOW))
                    .as("missing recording / run.status=%s", status).isEqualTo(ReplayStatus.DISABLED);
        }
    }

    // ------------------------------------------------- DISABLED / FAILED / EXPIRED 优先级

    @Test
    void terminalRunWithoutRecordingIsDisabled() {
        assertThat(resolver.resolve(run(RunStatus.SUCCEEDED, "session-1"), null, NOW))
                .isEqualTo(ReplayStatus.DISABLED);
    }

    @Test
    void disabledRecordingIsDisabled() {
        Recording recording = recording(Recording.StatusEnum.DISABLED, null);

        assertThat(resolver.resolve(run(RunStatus.SUCCEEDED, "session-1"), recording, NOW))
                .isEqualTo(ReplayStatus.DISABLED);
    }

    @Test
    void disabledWinsBeforeExpired() {
        Recording recording = recording(Recording.StatusEnum.DISABLED, NOW - 1);

        assertThat(resolver.resolve(run(RunStatus.SUCCEEDED, "session-1"), recording, NOW))
                .isEqualTo(ReplayStatus.DISABLED);
    }

    @Test
    void failedWinsBeforeExpired() {
        Recording recording = recording(Recording.StatusEnum.FAILED, NOW - 1);

        assertThat(resolver.resolve(run(RunStatus.FAILED, "session-1"), recording, NOW))
                .isEqualTo(ReplayStatus.FAILED);
    }

    @Test
    void readyRecordingBecomesExpiredAfterRetentionDeadline() {
        Recording recording = recording(Recording.StatusEnum.READY, NOW - 1);

        assertThat(resolver.resolve(run(RunStatus.SUCCEEDED, "session-1"), recording, NOW))
                .isEqualTo(ReplayStatus.EXPIRED);
    }

    @Test
    void unsealedRecordingPastRetentionDeadlineIsExpired() {
        // M2 在 retentionUntil 之后对 /recording 也返回 404；此时即使未封口也归为 EXPIRED。
        Recording recording = recording(Recording.StatusEnum.RECORDING, NOW - 1);

        assertThat(resolver.resolve(run(RunStatus.RUNNING, "session-1"), recording, NOW))
                .isEqualTo(ReplayStatus.EXPIRED);
        assertThat(resolver.resolve(run(RunStatus.SUCCEEDED, "session-1"), recording, NOW))
                .isEqualTo(ReplayStatus.EXPIRED);
    }

    @Test
    void retentionDeadlineIsExclusiveBoundary() {
        // M2 用 now.isAfter(until) 判过期：now == until 仍可读。
        Recording recording = recording(Recording.StatusEnum.READY, NOW);

        assertThat(resolver.resolve(run(RunStatus.SUCCEEDED, "session-1"), recording, NOW))
                .isEqualTo(ReplayStatus.READY);
    }

    @Test
    void readyRecordingInsideRetentionIsPlayable() {
        Recording recording = recording(Recording.StatusEnum.READY, NOW + 1);

        assertThat(resolver.resolve(run(RunStatus.SUCCEEDED, "session-1"), recording, NOW))
                .isEqualTo(ReplayStatus.READY);
    }

    @Test
    void readyRecordingWithoutRetentionDeadlineCannotBeProvenExpired() {
        Recording recording = recording(Recording.StatusEnum.READY, null);

        assertThat(resolver.resolve(run(RunStatus.SUCCEEDED, "session-1"), recording, NOW))
                .isEqualTo(ReplayStatus.READY);
    }

    // ------------------------------------------------- 畸形响应

    @Test
    void recordingWithoutStatusIsNeverReady() {
        Recording recording = new Recording(RecordingMode.KEYFRAMES, null, NOW + 60_000);

        assertThat(resolver.resolve(run(RunStatus.SUCCEEDED, "session-1"), recording, NOW))
                .isEqualTo(ReplayStatus.FAILED);
    }

    @Test
    void runWithoutStatusWithUnsealedRecordingCannotBeTreatedAsRecording() {
        Recording recording = recording(Recording.StatusEnum.RECORDING, NOW + 60_000);
        RunDetail run = new RunDetail(UUID.randomUUID(), UUID.randomUUID(), null, 1, NOW)
                .sessionId("session-1");

        assertThat(resolver.resolve(run, recording, NOW)).isEqualTo(ReplayStatus.FAILED);
    }

    private static boolean isFinished(RunStatus status) {
        return status == RunStatus.WAITING_CONFIG
                || status == RunStatus.SUCCEEDED
                || status == RunStatus.FAILED
                || status == RunStatus.STOPPED;
    }

    private static RunDetail run(RunStatus status, String sessionId) {
        return new RunDetail(UUID.randomUUID(), UUID.randomUUID(), status, 1, NOW)
                .sessionId(sessionId);
    }

    private static Recording recording(Recording.StatusEnum status, Long retentionUntil) {
        return new Recording(RecordingMode.KEYFRAMES, status, retentionUntil);
    }
}
