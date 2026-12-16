package com.minibrowser.server.m4;

import com.minibrowser.server.contract.model.Recording;
import com.minibrowser.server.contract.model.RecordingMode;
import com.minibrowser.server.contract.model.ReplayStatus;
import com.minibrowser.server.contract.model.ReplaySummary;
import com.minibrowser.server.contract.model.RunDetail;
import com.minibrowser.server.contract.model.RunStatus;
import com.minibrowser.server.m4.api.ReplayController;
import com.minibrowser.server.m4.api.ReplayProblem;
import com.minibrowser.server.m4.service.ReplayService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 纯 standalone MockMvc（不启动 Spring 上下文），覆盖鉴权头、成功响应与 problem+json 映射。 */
class ReplayControllerTest {

    private static MockMvc mvc(ReplayService service) {
        return MockMvcBuilders.standaloneSetup(new ReplayController(service)).build();
    }

    @Test
    void missingProjectHeaderUsesContractProblemJson() throws Exception {
        MockMvc mvc = mvc(mock(ReplayService.class));

        mvc.perform(get("/api/runs/{runId}/replay", UUID.randomUUID()))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.type").value("urn:minibrowser:error:project-mismatch"))
                .andExpect(jsonPath("$.code").value("project-mismatch"));
    }

    @Test
    void blankProjectHeaderIsRejectedWithoutCallingService() throws Exception {
        ReplayService service = mock(ReplayService.class);

        mvc(service).perform(get("/api/runs/{runId}/replay", UUID.randomUUID())
                        .header("X-Project-Id", "   ")
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("project-mismatch"));

        verifyNoInteractions(service);
    }

    @Test
    void validRequestReturnsSummaryWithNoStoreCacheControlAndForwardsHeaders() throws Exception {
        ReplayService service = mock(ReplayService.class);
        UUID runId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        RunDetail run = new RunDetail(runId, taskId, RunStatus.SUCCEEDED, 1, 1_800_000_000_000L)
                .sessionId("session-1");
        Recording recording = new Recording(
                RecordingMode.KEYFRAMES, Recording.StatusEnum.READY, 1_900_000_000_000L);
        recording.setFrameCount(12);
        ReplaySummary summary = new ReplaySummary(run, ReplayStatus.READY);
        summary.setRecording(recording);
        when(service.get("project-1", "Bearer token", runId)).thenReturn(summary);

        mvc(service).perform(get("/api/runs/{runId}/replay", runId)
                        .header("X-Project-Id", "project-1")
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.replayStatus").value("READY"))
                .andExpect(jsonPath("$.run.runId").value(runId.toString()))
                .andExpect(jsonPath("$.run.taskId").value(taskId.toString()))
                .andExpect(jsonPath("$.run.sessionId").value("session-1"))
                .andExpect(jsonPath("$.recording.frameCount").value(12));

        verify(service).get("project-1", "Bearer token", runId);
    }

    @Test
    void runNotFoundFromServiceIsRenderedAs404Problem() throws Exception {
        ReplayService service = mock(ReplayService.class);
        UUID runId = UUID.randomUUID();
        when(service.get("project-1", "Bearer token", runId))
                .thenThrow(new ReplayProblem(404, "run-not-found", "本项目内不存在该 Run，或已过保留期"));

        mvc(service).perform(get("/api/runs/{runId}/replay", runId)
                        .header("X-Project-Id", "project-1")
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.type").value("urn:minibrowser:error:run-not-found"))
                .andExpect(jsonPath("$.title").value("Run 不存在或已过保留期"))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.code").value("run-not-found"));
    }

    @Test
    void crossProjectRunFromServiceIsRenderedAs403Problem() throws Exception {
        ReplayService service = mock(ReplayService.class);
        UUID runId = UUID.randomUUID();
        when(service.get("project-2", "Bearer token", runId))
                .thenThrow(new ReplayProblem(403, "project-mismatch", "该 Run 不属于当前项目"));

        mvc(service).perform(get("/api/runs/{runId}/replay", runId)
                        .header("X-Project-Id", "project-2")
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.type").value("urn:minibrowser:error:project-mismatch"))
                .andExpect(jsonPath("$.code").value("project-mismatch"));
    }

    @Test
    void unauthenticatedFromServiceIsRenderedAs401Problem() throws Exception {
        ReplayService service = mock(ReplayService.class);
        UUID runId = UUID.randomUUID();
        when(service.get("project-1", "Bearer expired", runId))
                .thenThrow(new ReplayProblem(401, "unauthenticated", "读取 Run 时登录态无效"));

        mvc(service).perform(get("/api/runs/{runId}/replay", runId)
                        .header("X-Project-Id", "project-1")
                        .header("Authorization", "Bearer expired"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.type").value("urn:minibrowser:error:unauthenticated"))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.code").value("unauthenticated"));
    }

    @Test
    void unexpectedExceptionBecomesInternalProblemWithoutLeakingMessage() throws Exception {
        ReplayService service = mock(ReplayService.class);
        UUID runId = UUID.randomUUID();
        when(service.get("project-1", "Bearer token", runId))
                .thenThrow(new IllegalStateException("sensitive-upstream-detail"));

        mvc(service).perform(get("/api/runs/{runId}/replay", runId)
                        .header("X-Project-Id", "project-1")
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.type").value("urn:minibrowser:error:internal"))
                .andExpect(jsonPath("$.code").value("internal"))
                .andExpect(jsonPath("$.detail", containsString(runId.toString())))
                .andExpect(jsonPath("$.detail", org.hamcrest.Matchers.not(containsString("sensitive-upstream-detail"))));
    }
}
