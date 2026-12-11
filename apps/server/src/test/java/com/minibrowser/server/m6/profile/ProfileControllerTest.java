package com.minibrowser.server.m6.profile;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ProfileControllerTest {

    private static final String PROJECT = "proj-test";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper om;

    @Test
    void createListGetDelete() throws Exception {
        String created = mvc.perform(post("/api/profiles")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"demo\",\"site\":\"https://example.com\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.profileId", startsWith("prof_")))
                .andExpect(jsonPath("$.profileRef", matchesPattern("^prf_prof_[a-f0-9]{32}@v1$")))
                .andExpect(jsonPath("$.status").value("UNVERIFIED"))
                .andReturn().getResponse().getContentAsString();

        String id = om.readTree(created).get("profileId").asText();

        mvc.perform(get("/api/profiles").header("X-Project-Id", PROJECT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].profileId").value(id));

        mvc.perform(get("/api/profiles/" + id).header("X-Project-Id", PROJECT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("demo"));

        mvc.perform(delete("/api/profiles/" + id).header("X-Project-Id", PROJECT))
                .andExpect(status().isNoContent());

        // DELETE 是幂等的：重复删除仍返回 204，不能把“已删”当异常
        mvc.perform(delete("/api/profiles/" + id).header("X-Project-Id", PROJECT))
                .andExpect(status().isNoContent());

        mvc.perform(get("/api/profiles/" + id).header("X-Project-Id", PROJECT))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("profile-deleted"));
    }

    @Test
    void duplicateNameIsRejected() throws Exception {
        create("dup");
        mvc.perform(post("/api/profiles")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"dup\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));
    }

    @Test
    void missingProjectHeaderIsForbidden() throws Exception {
        mvc.perform(post("/api/profiles")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"x\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
    }

    @Test
    void crossProjectIsForbidden() throws Exception {
        String id = create("private");
        mvc.perform(get("/api/profiles/" + id).header("X-Project-Id", "other-project"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
        mvc.perform(delete("/api/profiles/" + id).header("X-Project-Id", "other-project"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
    }

    private String create(String name) throws Exception {
        String body = mvc.perform(post("/api/profiles")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return om.readTree(body).get("profileId").asText();
    }
}
