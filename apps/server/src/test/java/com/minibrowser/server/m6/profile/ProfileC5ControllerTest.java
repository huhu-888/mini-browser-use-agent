package com.minibrowser.server.m6.profile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m2.storage.ObjectStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "app.security.service-token=test-service-token",
        "app.security.service-token-project-id=proj-test",
        "app.profile.ref-store=memory"
})
@AutoConfigureMockMvc
@Transactional
class ProfileC5ControllerTest {

    private static final String PROJECT = "proj-test";
    private static final String OTHER_PROJECT = "proj-other";
    private static final String SERVICE_TOKEN = "test-service-token";
    private static final String PASSWORD = "Passw0rd!2026";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper om;

    @Autowired
    private ObjectStore objectStore;

    @Autowired
    private ProfileRefBackend refBackend;

    @Autowired
    private ProfileRepository profileRepository;

    @Autowired
    private ProfileStorageService profileStorage;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private JwtDecoder jwtDecoder;

    @MockBean
    private ProfileProbe profileProbe;

    private String token;

    /**
     * 鉴权收紧后，用户链上的请求必须带真实身份。
     *
     * <p>这里同时把 {@code proj-test} 与 {@code proj-other} 都建成该用户的项目：
     * {@code observationsRejectProfileFromAnotherProject} 要造一个"属于另一个项目的 profile"，
     * 而创建它本身也得过成员校验——不放行的话，那条用例会在第一步就被 403 卡住，
     * 测不到真正想测的"C5 用 SERVICE_TOKEN_PROJECT_ID 判归属"。
     */
    @BeforeEach
    void setUp() throws Exception {
        when(profileProbe.probe(anyString(), anyString(), anyString(), anyInt(), anyString(), anyString()))
                .thenReturn(ProfileProbe.Outcome.LOGGED_IN);
        String email = "c5-" + UUID.randomUUID() + "@test.local";
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isCreated());
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        token = om.readTree(body).get("token").asText();

        long userId = Long.parseLong(jwtDecoder.decode(token).getSubject());
        for (String project : new String[]{PROJECT, OTHER_PROJECT}) {
            jdbc.update("insert into projects (id, name) values (?, ?)", project, "test-" + project);
            jdbc.update("insert into project_members (user_id, project_id, role) values (?, ?, ?)",
                    userId, project, "OWNER");
        }
    }

    /** 统一带身份：只是让业务断言能跑到，不在每个请求里重复写 Authorization。 */
    private ResultActions perform(MockHttpServletRequestBuilder builder) throws Exception {
        return mvc.perform(builder.header("Authorization", "Bearer " + token));
    }

    @Test
    void updateStorageWritesObjectBeforeAndBumpsVersion() throws Exception {
        String id = create("storage-ok");
        byte[] cipher = "cipher-v2".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);

        perform(put("/api/profiles/" + id + "/storage-ref")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, sha256(cipher))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.profileId").value(id))
                .andExpect(jsonPath("$.currentVersion").value(2))
                .andExpect(jsonPath("$.keyVersion").value(1))
                .andExpect(jsonPath("$.profileRef").value("prf_" + id + "@v2"))
                .andExpect(jsonPath("$.status").value("UNVERIFIED"))
                .andExpect(jsonPath("$.createdAt").isNumber())
                .andExpect(jsonPath("$.updatedAt").isNumber());

        assertThat(objectStore.read("profile-" + id + "-v2.enc")).isEqualTo(cipher);
        perform(get("/api/profiles/" + id).header("X-Project-Id", PROJECT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentVersion").value(2))
                .andExpect(jsonPath("$.profileRef").value("prf_" + id + "@v2"));
    }

    @Test
    void updateStorageRejectsVersionConflictAndInvalidStorage() throws Exception {
        String id = create("storage-errors");
        byte[] cipher = "cipher-v2".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);

        perform(put("/api/profiles/" + id + "/storage-ref")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(2, 1, base64, sha256(cipher))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("profile-version-conflict"))
                .andExpect(jsonPath("$.profileId").value(id))
                .andExpect(jsonPath("$.currentVersion").value(1))
                .andExpect(jsonPath("$.requestedVersion").value(2))
                .andExpect(jsonPath("$.profileStatus").value("UNVERIFIED"));

        perform(put("/api/profiles/" + id + "/storage-ref")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, "0".repeat(64))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("profile-storage-invalid"));

        perform(put("/api/profiles/" + id + "/storage-ref")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 99, base64, sha256(cipher))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("profile-storage-invalid"));

        perform(put("/api/profiles/" + id + "/storage-ref")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, "not-base64!!", sha256(cipher))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("profile-storage-invalid"));

        // 失败的写入不能推进版本或留下 v2 对象。
        perform(get("/api/profiles/" + id).header("X-Project-Id", PROJECT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentVersion").value(1))
                .andExpect(jsonPath("$.profileRef").value("prf_" + id + "@v1"));
        assertThat(objectStore.read("profile-" + id + "-v2.enc")).isNull();
    }

    @Test
    void updateStorageRejectsUnknownFieldsAndCrossProject() throws Exception {
        String id = create("storage-shape");
        byte[] cipher = "cipher".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);

        perform(put("/api/profiles/" + id + "/storage-ref")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"storageStateCipher\":\"" + base64
                                + "\",\"keyVersion\":1,\"expectedVersion\":1,\"sha256\":\""
                                + sha256(cipher) + "\",\"extra\":1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        perform(put("/api/profiles/" + id + "/storage-ref")
                        .header("X-Project-Id", "other")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, sha256(cipher))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
    }

    @Test
    void loadAndVerifyStateMachine() throws Exception {
        String id = create("verify-flow");
        byte[] cipher = "cipher".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);

        // 尚无密文时 verify 为 UNKNOWN，不能推进状态。
        perform(post("/api/profiles/" + id + "/verify").header("X-Project-Id", PROJECT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("UNKNOWN"))
                .andExpect(jsonPath("$.profileStatus").value("UNVERIFIED"))
                .andExpect(jsonPath("$.checkedAt").isNumber())
                .andExpect(jsonPath("$.latencyMs").isNumber());

        // 尚无密文时，run 仍按状态报 profile-not-verified；verify 也不能签发指向空对象的 ref。
        perform(post("/api/profiles/load")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v1", "session-run", "run")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("profile-not-verified"))
                .andExpect(jsonPath("$.profileId").value(id))
                .andExpect(jsonPath("$.profileStatus").value("UNVERIFIED"));

        perform(post("/api/profiles/load")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v1", "session-verify", "verify")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("profile-login-required"))
                .andExpect(jsonPath("$.profileId").value(id))
                .andExpect(jsonPath("$.profileStatus").value("UNVERIFIED"));

        // 先写密文并 verify 成 VALID。
        perform(put("/api/profiles/" + id + "/storage-ref")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, sha256(cipher))))
                .andExpect(status().isOk());
        perform(post("/api/profiles/" + id + "/verify").header("X-Project-Id", PROJECT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.profileVersion").value(2))
                .andExpect(jsonPath("$.result").value("LOGGED_IN"))
                .andExpect(jsonPath("$.profileStatus").value("VALID"));
        // verify 不算“使用”：lastVerifiedAt 写入，但 lastUsedAt 保持不变（仍为 null）。
        assertThat(profileRepository.findById(id).orElseThrow().getLastUsedAt()).isNull();
        assertThat(profileRepository.findById(id).orElseThrow().getLastVerifiedAt()).isNotNull();

        // VALID 后 run 可签发，且同会话幂等。
        String runLoad = perform(post("/api/profiles/load")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "session-run", "run")))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.profileVersion").value(2))
                .andExpect(jsonPath("$.status").value("VALID"))
                .andExpect(jsonPath("$.storageRef", matchesPattern("^srf_[a-f0-9]{32}$")))
                .andReturn().getResponse().getContentAsString();
        String runRef = om.readTree(runLoad).get("storageRef").asText();
        perform(post("/api/profiles/load")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "session-run", "run")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storageRef").value(runRef));

        // VALID 状态的重新验证走 verifyProfile + 正常 load，不借 purpose=verify 绕过。
        perform(post("/api/profiles/load")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "session-reverify", "verify")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("profile-not-verified"));
    }

    @Test
    void verifyMapsProbeOutcomesToProfileStatus() throws Exception {
        String id = create("verify-outcome");
        byte[] cipher = "cipher".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);
        perform(put("/api/profiles/" + id + "/storage-ref")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, sha256(cipher))))
                .andExpect(status().isOk());

        when(profileProbe.probe(eq(PROJECT), eq(id), anyString(), eq(2),
                eq("https://example.com"), eq("verify")))
                .thenReturn(ProfileProbe.Outcome.UNKNOWN);
        perform(post("/api/profiles/" + id + "/verify").header("X-Project-Id", PROJECT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("UNKNOWN"))
                .andExpect(jsonPath("$.profileStatus").value("UNVERIFIED"));
        assertThat(profileRepository.findById(id).orElseThrow().getLastVerifiedAt()).isNull();

        when(profileProbe.probe(eq(PROJECT), eq(id), anyString(), eq(2),
                eq("https://example.com"), eq("verify")))
                .thenReturn(ProfileProbe.Outcome.LOGIN_REQUIRED);
        perform(post("/api/profiles/" + id + "/verify").header("X-Project-Id", PROJECT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("LOGIN_REQUIRED"))
                .andExpect(jsonPath("$.profileStatus").value("EXPIRED"));
        assertThat(profileRepository.findById(id).orElseThrow().getStatus())
                .isEqualTo(ProfileStatus.EXPIRED);
    }

    @Test
    void staleProbeResultDoesNotOverwriteProfile() throws Exception {
        String id = create("stale-verify");
        byte[] cipher = "cipher".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);
        perform(put("/api/profiles/" + id + "/storage-ref")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, sha256(cipher))))
                .andExpect(status().isOk());

        ProfileDtos.VerifyProfileResult stale =
                profileStorage.applyVerifyResult(PROJECT, id, 1, "LOGGED_IN", 5);
        assertThat(stale.result()).isEqualTo("UNKNOWN");
        assertThat(stale.profileStatus()).isEqualTo("UNVERIFIED");
        assertThat(profileRepository.findById(id).orElseThrow().getStatus())
                .isEqualTo(ProfileStatus.UNVERIFIED);
    }

    @Test
    void loadReusesRefPerSessionAndIssuesNewAfterConsumption() throws Exception {
        String id = create("ref-reuse");
        byte[] cipher = "cipher".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);
        perform(put("/api/profiles/" + id + "/storage-ref")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, sha256(cipher))))
                .andExpect(status().isOk());
        perform(post("/api/profiles/" + id + "/verify").header("X-Project-Id", PROJECT))
                .andExpect(status().isOk());

        String body = perform(post("/api/profiles/load")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "session-a", "run")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String first = om.readTree(body).get("storageRef").asText();

        perform(post("/api/profiles/load")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "session-b", "run")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storageRef", matchesPattern("^srf_[a-f0-9]{32}$")));

        refBackend.markRefUsed(first);
        String afterConsume = perform(post("/api/profiles/load")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "session-a", "run")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storageRef", matchesPattern("^srf_[a-f0-9]{32}$")))
                .andReturn().getResponse().getContentAsString();
        assertThat(om.readTree(afterConsume).get("storageRef").asText()).isNotEqualTo(first);
    }

    @Test
    void consumedVerifySessionCannotLoadAgain() throws Exception {
        String id = create("verify-once");
        byte[] cipher = "cipher".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);
        perform(put("/api/profiles/" + id + "/storage-ref")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, sha256(cipher))))
                .andExpect(status().isOk());
        String body = perform(post("/api/profiles/load")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "verify-once-session", "verify")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String ref = om.readTree(body).get("storageRef").asText();
        // 同一 verify 会话在未兑换前幂等复用。
        perform(post("/api/profiles/load")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "verify-once-session", "verify")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storageRef").value(ref));
        refBackend.markRefUsed(ref);
        perform(post("/api/profiles/load")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "verify-once-session", "verify")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("profile-not-verified"));
    }

    @Test
    void loadRejectsBadProfileRefAndWrongVersion() throws Exception {
        String id = create("bad-ref");
        perform(post("/api/profiles/load")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_bad", "s", "run")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("profile-ref-invalid"));

        perform(post("/api/profiles/load")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "s", "run")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("profile-version-conflict"))
                .andExpect(jsonPath("$.profileId").value(id))
                .andExpect(jsonPath("$.currentVersion").value(1))
                .andExpect(jsonPath("$.requestedVersion").value(2));
    }

    @Test
    void observationsRequireServiceTokenAndWriteCurrentVersionOnly() throws Exception {
        String id = create("observe");
        byte[] cipher = "cipher".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);
        perform(put("/api/profiles/" + id + "/storage-ref")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, sha256(cipher))))
                .andExpect(status().isOk());

        perform(post("/api/profiles/" + id + "/observations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGGED_IN", "run-1", 1, 1000L)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));

        perform(post("/api/profiles/" + id + "/observations")
                        .header("X-Service-Token", "wrong-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGGED_IN", "run-1", 1, 1000L)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));

        // 旧版本只记事件，不改当前状态。
        perform(post("/api/profiles/" + id + "/observations")
                        .header("X-Service-Token", SERVICE_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(1, "LOGIN_REQUIRED", "run-old", 0, 1000L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stored").value(false))
                .andExpect(jsonPath("$.profileStatus").value("UNVERIFIED"));
        perform(get("/api/profiles/" + id).header("X-Project-Id", PROJECT))
                .andExpect(jsonPath("$.status").value("UNVERIFIED"));

        perform(post("/api/profiles/" + id + "/observations")
                        .header("X-Service-Token", SERVICE_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGGED_IN", "run-1", 1, 1000L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stored").value(true))
                .andExpect(jsonPath("$.profileStatus").value("VALID"));

        // 相同幂等键重放返回 202，不覆盖首次判定的状态。
        perform(post("/api/profiles/" + id + "/observations")
                        .header("X-Service-Token", SERVICE_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGIN_REQUIRED", "run-1", 1, 1000L)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.stored").value(false))
                .andExpect(jsonPath("$.profileStatus").value("VALID"));
        perform(get("/api/profiles/" + id).header("X-Project-Id", PROJECT))
                .andExpect(jsonPath("$.status").value("VALID"));
    }

    @Test
    void observationsSetExpiredAndLoadRejectsLoginRequired() throws Exception {
        String id = create("observe-expired");
        byte[] cipher = "cipher".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);
        perform(put("/api/profiles/" + id + "/storage-ref")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, sha256(cipher))))
                .andExpect(status().isOk());
        perform(post("/api/profiles/" + id + "/observations")
                        .header("X-Service-Token", SERVICE_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGIN_REQUIRED", "run-exp", 2, 2000L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stored").value(true))
                .andExpect(jsonPath("$.profileStatus").value("EXPIRED"));

        perform(post("/api/profiles/load")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "session-exp", "run")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("profile-login-required"))
                .andExpect(jsonPath("$.profileStatus").value("EXPIRED"));

        perform(post("/api/profiles/" + id + "/verify").header("X-Project-Id", PROJECT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("LOGIN_REQUIRED"))
                .andExpect(jsonPath("$.profileStatus").value("EXPIRED"));
    }

    @Test
    void observationsRejectMalformedBodyAndMissingProfile() throws Exception {
        String id = create("observe-bad");
        perform(post("/api/profiles/" + id + "/observations")
                        .header("X-Service-Token", SERVICE_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"profileVersion\":1,\"result\":\"LOGGED_IN\","
                                + "\"runId\":\"r\",\"stepIndex\":0,\"observedAt\":1,\"extra\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        perform(post("/api/profiles/prof_missing/observations")
                        .header("X-Service-Token", SERVICE_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(1, "LOGGED_IN", "r", 0, 1L)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("profile-not-found"));
    }

    @Test
    void updateAndObservationOnDeletedProfileReturnGone() throws Exception {
        String id = create("deleted");
        perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .delete("/api/profiles/" + id).header("X-Project-Id", PROJECT))
                .andExpect(status().isNoContent());
        byte[] cipher = "cipher".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);
        perform(put("/api/profiles/" + id + "/storage-ref")
                        .header("X-Project-Id", PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, sha256(cipher))))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("profile-deleted"));
        perform(post("/api/profiles/" + id + "/observations")
                        .header("X-Service-Token", SERVICE_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(1, "LOGGED_IN", "r-del", 0, 1L)))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("profile-deleted"));
    }

    @Test
    void observationsRejectProfileFromAnotherProject() throws Exception {
        String id = create("other-project-profile", "proj-other");
        perform(post("/api/profiles/" + id + "/observations")
                        .header("X-Service-Token", SERVICE_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(1, "LOGGED_IN", "run-other", 0, 1L)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
        perform(get("/api/profiles/" + id).header("X-Project-Id", "proj-other"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UNVERIFIED"));
    }

    private String create(String name) throws Exception {
        return create(name, PROJECT);
    }

    private String create(String name, String project) throws Exception {
        String body = perform(post("/api/profiles")
                        .header("X-Project-Id", project)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"site\":\"https://example.com\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return om.readTree(body).get("profileId").asText();
    }

    private static String updateBody(long expectedVersion, int keyVersion, String cipher, String sha) {
        return "{\"storageStateCipher\":\"" + cipher + "\",\"keyVersion\":" + keyVersion
                + ",\"expectedVersion\":" + expectedVersion
                + ",\"sha256\":\"" + sha + "\"}";
    }

    private static String loadBody(String profileRef, String sessionId, String purpose) {
        return "{\"profileRef\":\"" + profileRef + "\",\"sessionId\":\"" + sessionId
                + "\",\"purpose\":\"" + purpose + "\"}";
    }

    private static String observationBody(
            long version, String result, String runId, int stepIndex, long observedAt) {
        return "{\"profileVersion\":" + version + ",\"result\":\"" + result
                + "\",\"runId\":\"" + runId + "\",\"stepIndex\":" + stepIndex
                + ",\"observedAt\":" + observedAt + "}";
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
