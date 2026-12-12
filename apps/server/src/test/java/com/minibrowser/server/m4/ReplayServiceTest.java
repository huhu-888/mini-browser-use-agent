package com.minibrowser.server.m4;

import com.minibrowser.server.contract.model.Recording;
import com.minibrowser.server.contract.model.RecordingMode;
import com.minibrowser.server.contract.model.ReplayStatus;
import com.minibrowser.server.contract.model.ReplaySummary;
import com.minibrowser.server.contract.model.RunDetail;
import com.minibrowser.server.contract.model.RunStatus;
import com.minibrowser.server.m4.service.ReplayService;
import com.minibrowser.server.m4.service.ReplayStatusResolver;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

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

    private static RunDetail run(RunStatus status, String sessionId) {
        return new RunDetail(UUID.randomUUID(), UUID.randomUUID(), status, 1, NOW)
                .sessionId(sessionId);
    }
}
