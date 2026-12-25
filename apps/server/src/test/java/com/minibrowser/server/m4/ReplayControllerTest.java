package com.minibrowser.server.m4;

import com.minibrowser.server.m4.api.ReplayController;
import com.minibrowser.server.m4.service.ReplayService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReplayControllerTest {

    @Test
    void missingProjectHeaderUsesContractProblemJson() throws Exception {
        MockMvc mvc = MockMvcBuilders
                .standaloneSetup(new ReplayController(mock(ReplayService.class)))
                .build();

        mvc.perform(get("/api/runs/{runId}/replay", UUID.randomUUID()))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.type").value("urn:minibrowser:error:project-mismatch"))
                .andExpect(jsonPath("$.code").value("project-mismatch"));
    }

    @Test
    void malformedRunIdUsesRunNotFoundProblemJson() throws Exception {
        MockMvc mvc = MockMvcBuilders
                .standaloneSetup(new ReplayController(mock(ReplayService.class)))
                .build();

        mvc.perform(get("/api/runs/{runId}/replay", "not-a-uuid")
                        .header("X-Project-Id", "project-1"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.type").value("urn:minibrowser:error:run-not-found"))
                .andExpect(jsonPath("$.code").value("run-not-found"));
    }
}
