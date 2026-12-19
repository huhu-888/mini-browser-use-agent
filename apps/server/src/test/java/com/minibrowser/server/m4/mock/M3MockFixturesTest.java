package com.minibrowser.server.m4.mock;

import com.minibrowser.server.contract.model.RunArtifact;
import com.minibrowser.server.contract.model.RunDetail;
import com.minibrowser.server.contract.model.TaskEvent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class M3MockFixturesTest {

    @Test
    void successAndFailureEventStreamsAreContiguousAndTimeOrdered() {
        assertEvents(M3MockFixtures.SUCCESS_RUN_ID);
        assertEvents(M3MockFixtures.FAILURE_RUN_ID);
    }

    @Test
    void failureSeqPointsAtFailedEventWithMatchingArtifact() {
        RunDetail run = M3MockFixtures.findRun(M3MockFixtures.FAILURE_RUN_ID).orElseThrow();
        List<TaskEvent> events = M3MockFixtures.events(M3MockFixtures.FAILURE_RUN_ID);

        TaskEvent failed = events.stream()
                .filter(event -> event.getSeq().equals(run.getFailureSeq()))
                .findFirst()
                .orElseThrow();

        assertThat(failed.getErrorCode()).isEqualTo(TaskEvent.ErrorCodeEnum.STALE_REF);
        assertThat(failed.getScreenshotKey()).isNotBlank();
        assertThat(M3MockFixtures.artifacts(M3MockFixtures.FAILURE_RUN_ID))
                .extracting(RunArtifact::getArtifactKey)
                .contains(failed.getScreenshotKey());
    }

    @Test
    void everyScreenshotKeyHasExactlyOneArtifactAndNoKeyframeLeaksIntoArtifacts() {
        for (var runId : List.of(M3MockFixtures.SUCCESS_RUN_ID, M3MockFixtures.FAILURE_RUN_ID)) {
            Set<String> artifactKeys = M3MockFixtures.artifacts(runId).stream()
                    .map(RunArtifact::getArtifactKey)
                    .collect(Collectors.toSet());
            Set<String> screenshotKeys = M3MockFixtures.events(runId).stream()
                    .map(TaskEvent::getScreenshotKey)
                    .filter(key -> key != null && !key.isBlank())
                    .collect(Collectors.toSet());

            assertThat(artifactKeys).isEqualTo(screenshotKeys);
            assertThat(artifactKeys).allMatch(key -> !key.contains("manifest"));
        }
    }

    private static void assertEvents(java.util.UUID runId) {
        List<TaskEvent> events = M3MockFixtures.events(runId);
        assertThat(events).isNotEmpty();
        for (int i = 0; i < events.size(); i++) {
            TaskEvent event = events.get(i);
            assertThat(event.getSeq()).isEqualTo(i + 1L);
            assertThat(event.getRunId()).isEqualTo(runId.toString());
            if (i > 0) {
                assertThat(event.getTs()).isGreaterThan(events.get(i - 1).getTs());
            }
        }
    }
}
