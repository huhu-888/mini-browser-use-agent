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

class ReplayStatusResolverTest {

    private static final long NOW = 1_800_000_000_000L;
    private final ReplayStatusResolver resolver = new ReplayStatusResolver();

    @Test
    void noSessionWinsEvenWhenEveryOtherConditionWouldAlsoMatch() {
        RunDetail run = run(RunStatus.RUNNING, null);
        Recording recording = recording(Recording.StatusEnum.FAILED, NOW - 1);

        assertThat(resolver.resolve(run, recording, NOW)).isEqualTo(ReplayStatus.NO_SESSION);
    }

    @Test
    void nonTerminalRunIsRecordingBeforeRecordingFailureOrExpiry() {
        RunDetail run = run(RunStatus.RUNNING, "session-1");
        Recording recording = recording(Recording.StatusEnum.FAILED, NOW - 1);

        assertThat(resolver.resolve(run, recording, NOW)).isEqualTo(ReplayStatus.RECORDING);
    }

    @Test
    void terminalRunIsStillRecordingWhileM2IsFinalizingRecording() {
        RunDetail run = run(RunStatus.SUCCEEDED, "session-1");
        Recording recording = recording(Recording.StatusEnum.RECORDING, null);

        assertThat(resolver.resolve(run, recording, NOW)).isEqualTo(ReplayStatus.RECORDING);
    }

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
    void readyRecordingInsideRetentionIsPlayable() {
        Recording recording = recording(Recording.StatusEnum.READY, NOW + 1);

        assertThat(resolver.resolve(run(RunStatus.SUCCEEDED, "session-1"), recording, NOW))
                .isEqualTo(ReplayStatus.READY);
    }

    private static RunDetail run(RunStatus status, String sessionId) {
        return new RunDetail(UUID.randomUUID(), UUID.randomUUID(), status, 1, NOW)
                .sessionId(sessionId);
    }

    private static Recording recording(Recording.StatusEnum status, Long retentionUntil) {
        return new Recording(RecordingMode.KEYFRAMES, status, retentionUntil);
    }
}
