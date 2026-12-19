package com.minibrowser.server.m4.mock;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.hamcrest.Matchers.hasSize;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class M3MockControllerTest {

    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new M3MockController())
            .build();

    @Test
    void controllerIsAbsentByDefaultAndEnabledOnlyByExplicitProperty() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(M3MockController.class);

        runner.run(context ->
                org.assertj.core.api.Assertions.assertThat(context)
                        .doesNotHaveBean(M3MockController.class));
        runner.withPropertyValues("app.m4.mock-c3.enabled=true").run(context ->
                org.assertj.core.api.Assertions.assertThat(context)
                        .hasSingleBean(M3MockController.class));
    }

    @Test
    void taskReturnsCurrentRunAndSingleHistoryEntry() throws Exception {
        mvc.perform(get("/api/tasks/{taskId}", M3MockFixtures.SUCCESS_TASK_ID)
                        .header("X-Project-Id", "demo-project"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.taskId").value(M3MockFixtures.SUCCESS_TASK_ID.toString()))
                .andExpect(jsonPath("$.currentRun.runId")
                        .value(M3MockFixtures.SUCCESS_RUN_ID.toString()))
                .andExpect(jsonPath("$.history", hasSize(1)))
                .andExpect(jsonPath("$.source").value("MANUAL"));
    }

    @Test
    void missingProjectHeaderUsesProblemJson() throws Exception {
        mvc.perform(get("/api/runs/{runId}", M3MockFixtures.SUCCESS_RUN_ID))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.type").value("urn:minibrowser:error:project-mismatch"))
                .andExpect(jsonPath("$.code").value("project-mismatch"));
    }

    @Test
    void eventsUseStrictAfterSeqCursorAndReturnStableNextCursor() throws Exception {
        mvc.perform(get("/api/runs/{runId}/events", M3MockFixtures.SUCCESS_RUN_ID)
                        .header("X-Project-Id", "demo-project")
                        .param("afterSeq", "2")
                        .param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(2)))
                .andExpect(jsonPath("$.items[0].seq").value(3))
                .andExpect(jsonPath("$.items[1].seq").value(4))
                .andExpect(jsonPath("$.nextAfterSeq").value(4))
                .andExpect(jsonPath("$.hasMore").value(true));

        mvc.perform(get("/api/runs/{runId}/events", M3MockFixtures.SUCCESS_RUN_ID)
                        .header("X-Project-Id", "demo-project")
                        .param("afterSeq", "7")
                        .param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(0)))
                .andExpect(jsonPath("$.nextAfterSeq").value(7))
                .andExpect(jsonPath("$.hasMore").value(false));
    }

    @Test
    void failureRunPointsToFailureEventAndMatchingEvidence() throws Exception {
        mvc.perform(get("/api/runs/{runId}", M3MockFixtures.FAILURE_RUN_ID)
                        .header("X-Project-Id", "demo-project"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureSeq").value(6));

        mvc.perform(get("/api/runs/{runId}/events", M3MockFixtures.FAILURE_RUN_ID)
                        .header("X-Project-Id", "demo-project")
                        .param("afterSeq", "5")
                        .param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].seq").value(6))
                .andExpect(jsonPath("$.items[0].errorCode").value("STALE_REF"))
                .andExpect(jsonPath("$.items[0].screenshotKey").isNotEmpty());
    }

    @Test
    void videoArtifactFilterReturnsEmptyContractPage() throws Exception {
        mvc.perform(get("/api/runs/{runId}/artifacts", M3MockFixtures.SUCCESS_RUN_ID)
                        .header("X-Project-Id", "demo-project")
                        .param("kind", "VIDEO"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(0)))
                .andExpect(jsonPath("$.nextAfterSeq").value(0))
                .andExpect(jsonPath("$.hasMore").value(false));
    }

    @Test
    void artifactContentReturnsJpegAndMissingSeqUsesArtifactNotFound() throws Exception {
        byte[] image = mvc.perform(get("/api/runs/{runId}/artifacts/content",
                                M3MockFixtures.FAILURE_RUN_ID)
                        .header("X-Project-Id", "demo-project")
                        .param("seq", "6"))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/jpeg"))
                .andReturn()
                .getResponse()
                .getContentAsByteArray();
        assertThat(image).isNotEmpty();
        assertThat(image[0] & 0xff).isEqualTo(0xff);
        assertThat(image[1] & 0xff).isEqualTo(0xd8);

        mvc.perform(get("/api/runs/{runId}/artifacts/content",
                                M3MockFixtures.FAILURE_RUN_ID)
                        .header("X-Project-Id", "demo-project")
                        .param("seq", "99"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("artifact-not-found"));
    }

    @Test
    void invalidPagingAndUnknownRunUseContractErrors() throws Exception {
        mvc.perform(get("/api/runs/{runId}/artifacts", M3MockFixtures.SUCCESS_RUN_ID)
                        .header("X-Project-Id", "demo-project")
                        .param("limit", "501"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        mvc.perform(get("/api/runs/{runId}", UUID.randomUUID())
                        .header("X-Project-Id", "demo-project"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("run-not-found"));
    }
}
