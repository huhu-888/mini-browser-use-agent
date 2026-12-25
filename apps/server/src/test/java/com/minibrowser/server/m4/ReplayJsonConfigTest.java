package com.minibrowser.server.m4;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.contract.model.Recording;
import com.minibrowser.server.contract.model.RecordingMode;
import com.minibrowser.server.contract.model.ReplayStatus;
import com.minibrowser.server.contract.model.ReplaySummary;
import com.minibrowser.server.contract.model.RunDetail;
import com.minibrowser.server.contract.model.RunStatus;
import com.minibrowser.server.m4.config.ReplayJsonConfig;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ReplayJsonConfigTest {

    private static final long NOW = 1_800_000_000_000L;

    @Test
    void absentRecordingIsOmitted() throws Exception {
        String json = mapper().writeValueAsString(new ReplaySummary(run(), ReplayStatus.NO_SESSION));

        assertThat(json).contains("\"replayStatus\":\"NO_SESSION\"");
        assertThat(json).doesNotContain("\"recording\"");
    }

    @Test
    void presentRecordingIsStillSerialized() throws Exception {
        ReplaySummary summary = new ReplaySummary(run(), ReplayStatus.READY)
                .recording(new Recording(RecordingMode.KEYFRAMES, Recording.StatusEnum.READY, NOW + 60_000));

        String json = mapper().writeValueAsString(summary);

        assertThat(json).contains("\"recording\":{");
        assertThat(json).contains("\"status\":\"READY\"");
    }

    private static RunDetail run() {
        return new RunDetail(UUID.randomUUID(), UUID.randomUUID(), RunStatus.SUCCEEDED, 0, NOW);
    }

    private static ObjectMapper mapper() {
        Jackson2ObjectMapperBuilder builder = Jackson2ObjectMapperBuilder.json();
        new ReplayJsonConfig().replayJsonNonNullCustomizer().customize(builder);
        return builder.build();
    }
}
