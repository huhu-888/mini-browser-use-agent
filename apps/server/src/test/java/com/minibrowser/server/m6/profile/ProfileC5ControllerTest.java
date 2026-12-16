package com.minibrowser.server.m6.profile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m1.domain.ProjectEntity;
import com.minibrowser.server.m1.domain.ProjectMemberEntity;
import com.minibrowser.server.m1.domain.ProjectMemberRepository;
import com.minibrowser.server.m1.domain.ProjectRepository;
import com.minibrowser.server.m1.domain.UserEntity;
import com.minibrowser.server.m1.domain.UserRepository;
import com.minibrowser.server.m2.storage.ObjectStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * C5（Profile 存储/验证/观测）HTTP 行为测试。
 *
 * <p>用户侧接口（/api/profiles/** 中除 observations 外）在真实安全链下要求 JWT + 项目成员：
 * 每个测试在 {@link #setUp()} 注册/登录真实用户拿 JWT，并在固定服务令牌作用域项目
 * {@value #PROJECT} 下落一条 OWNER 成员关系（用户侧走真实签名 JWT，成员关系直接落库，
 * 因为服务令牌作用域 {@code app.security.service-token-project-id} 是固定值）。
 * 观测上报与 storage-ref 兑换仍只走 {@code X-Service-Token}，不带 JWT / X-Project-Id。
 */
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
    private static final String AUTH_HEADER = "Authorization";
    private static final String PROJECT_HEADER = "X-Project-Id";
    private static final String PASSWORD = "Passw0rd!123";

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
    private ProfileLoadBindingRepository bindingRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private ProjectMemberRepository memberRepository;

    private String token;

    @BeforeEach
    void setUp() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String email = "c5-" + suffix + "@example.test";
        token = registerAndLogin(email);
        UserEntity user = userRepository.findByEmail(email).orElseThrow();
        ensureMembership(PROJECT, user.getId());
        ensureMembership(OTHER_PROJECT, user.getId());
    }

    @Test
    void updateStorageWritesObjectBeforeAndBumpsVersion() throws Exception {
        String id = create("storage-ok");
        byte[] cipher = "cipher-v2".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);

        mvc.perform(authed(put("/api/profiles/" + id + "/storage-ref"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, sha256(cipher))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.profileId").value(id))
                .andExpect(jsonPath("$.currentVersion").value(2))
                .andExpect(jsonPath("$.keyVersion").value(1))
                .andExpect(jsonPath("$.profileRef").value("prf_" + id + "@v2"))
                .andExpect(jsonPath("$.status").value("UNVERIFIED"))
                .andExpect(jsonPath("$.createdAt").isNumber())
                .andExpect(jsonPath("$.updatedAt").isNumber())
                .andExpect(jsonPath("$.retentionUntil").isNumber());

        assertThat(objectStore.read("profile-" + id + "-v2.enc")).isEqualTo(cipher);
        mvc.perform(authed(get("/api/profiles/" + id)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentVersion").value(2))
                .andExpect(jsonPath("$.profileRef").value("prf_" + id + "@v2"));

        // 写入新版本时必须写入 retention_until（= max(原值, now+30d)），供 janitor 在版本被取代后到期清理。
        ProfileEntity entity = profileRepository.findById(id).orElseThrow();
        assertThat(entity.getRetentionUntil()).isNotNull();
        Instant now = Instant.now();
        assertThat(entity.getRetentionUntil()).isAfter(now.plus(Duration.ofDays(29)));
        assertThat(entity.getRetentionUntil()).isBefore(now.plus(Duration.ofDays(31)));
    }

    @Test
    void updateStorageRejectsVersionConflictAndInvalidStorage() throws Exception {
        String id = create("storage-errors");
        byte[] cipher = "cipher-v2".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);

        mvc.perform(authed(put("/api/profiles/" + id + "/storage-ref"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(2, 1, base64, sha256(cipher))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("profile-version-conflict"))
                .andExpect(jsonPath("$.profileId").value(id))
                .andExpect(jsonPath("$.currentVersion").value(1))
                .andExpect(jsonPath("$.requestedVersion").value(2))
                .andExpect(jsonPath("$.profileStatus").value("UNVERIFIED"));

        mvc.perform(authed(put("/api/profiles/" + id + "/storage-ref"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, "0".repeat(64))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("profile-storage-invalid"));

        mvc.perform(authed(put("/api/profiles/" + id + "/storage-ref"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 99, base64, sha256(cipher))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("profile-storage-invalid"));

        mvc.perform(authed(put("/api/profiles/" + id + "/storage-ref"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, "not-base64!!", sha256(cipher))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("profile-storage-invalid"));

        // 失败的写入不能推进版本、不能写 retention_until 或留下 v2 对象。
        mvc.perform(authed(get("/api/profiles/" + id)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentVersion").value(1))
                .andExpect(jsonPath("$.profileRef").value("prf_" + id + "@v1"));
        assertThat(objectStore.read("profile-" + id + "-v2.enc")).isNull();
        assertThat(profileRepository.findById(id).orElseThrow().getRetentionUntil()).isNull();
    }

    @Test
    void updateStorageRejectsUnknownFieldsAndCrossProject() throws Exception {
        String id = create("storage-shape");
        byte[] cipher = "cipher".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);

        mvc.perform(authed(put("/api/profiles/" + id + "/storage-ref"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"storageStateCipher\":\"" + base64
                                + "\",\"keyVersion\":1,\"expectedVersion\":1,\"sha256\":\""
                                + sha256(cipher) + "\",\"extra\":1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        // 同一用户是自己另一个项目的成员：安全层放行，业务层按 X-Project-Id 拒绝。
        mvc.perform(asUser(put("/api/profiles/" + id + "/storage-ref"), OTHER_PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, sha256(cipher))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));

        // 缺项目头：安全层拒绝（403），不会触达业务层。
        mvc.perform(put("/api/profiles/" + id + "/storage-ref")
                        .header(AUTH_HEADER, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, sha256(cipher))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));

        // 无 JWT：401。
        mvc.perform(put("/api/profiles/" + id + "/storage-ref")
                        .header(PROJECT_HEADER, PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, sha256(cipher))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));

        assertThat(objectStore.read("profile-" + id + "-v2.enc")).isNull();
    }

    @Test
    void loadAndVerifyStateMachine() throws Exception {
        String id = create("verify-flow");
        byte[] cipher = "cipher".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);

        // 尚无密文时 verify 为 UNKNOWN，不能推进状态。
        mvc.perform(authed(post("/api/profiles/" + id + "/verify")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("UNKNOWN"))
                .andExpect(jsonPath("$.profileStatus").value("UNVERIFIED"))
                .andExpect(jsonPath("$.checkedAt").isNumber())
                .andExpect(jsonPath("$.latencyMs").isNumber());

        // UNVERIFIED 不允许 run，但允许 purpose=verify 签发。
        mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v1", "session-run", "run")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("profile-not-verified"))
                .andExpect(jsonPath("$.profileId").value(id))
                .andExpect(jsonPath("$.profileStatus").value("UNVERIFIED"));

        String verifyLoad = mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v1", "session-verify", "verify")))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.profileId").value(id))
                .andExpect(jsonPath("$.profileVersion").value(1))
                .andExpect(jsonPath("$.storageRef", matchesPattern("^srf_[a-f0-9]{32}$")))
                .andReturn().getResponse().getContentAsString();
        String verifyRef = om.readTree(verifyLoad).get("storageRef").asText();

        // 同会话幂等复用；不同 purpose 不能复用 verify 的 ref。
        mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v1", "session-verify", "verify")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storageRef").value(verifyRef));

        // 上传密文只推进版本并回到 UNVERIFIED：密文存在本身不等于登录态已验证。
        mvc.perform(authed(put("/api/profiles/" + id + "/storage-ref"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, sha256(cipher))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UNVERIFIED"));

        // verify 没有真实探测通道：即使密文在对象存储里存在，也只能诚实返回 UNKNOWN，不得标成 VALID。
        mvc.perform(authed(post("/api/profiles/" + id + "/verify")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.profileVersion").value(2))
                .andExpect(jsonPath("$.result").value("UNKNOWN"))
                .andExpect(jsonPath("$.profileStatus").value("UNVERIFIED"));
        // 不做伪造写入：密文对象仍在、状态未被改动、lastVerifiedAt 未被写成“已验证”。
        assertThat(objectStore.read("profile-" + id + "-v2.enc")).isEqualTo(cipher);
        ProfileEntity afterVerify = profileRepository.findById(id).orElseThrow();
        assertThat(afterVerify.getStatus()).isEqualTo(ProfileStatus.UNVERIFIED);
        assertThat(afterVerify.getLastVerifiedAt()).isNull();

        // 未被观测确认登录态前，run 不能签发。
        mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "session-run", "run")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("profile-not-verified"))
                .andExpect(jsonPath("$.profileStatus").value("UNVERIFIED"));

        // 只有 worker 上报的真实观测才能推进状态：LOGGED_IN → VALID。
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGGED_IN", "run-1", 1, 1000L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stored").value(true))
                .andExpect(jsonPath("$.profileStatus").value("VALID"));

        // VALID 后 run 可签发，且同会话幂等。
        String runLoad = mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "session-run", "run")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.profileVersion").value(2))
                .andExpect(jsonPath("$.status").value("VALID"))
                .andExpect(jsonPath("$.storageRef", matchesPattern("^srf_[a-f0-9]{32}$")))
                .andReturn().getResponse().getContentAsString();
        String runRef = om.readTree(runLoad).get("storageRef").asText();
        mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "session-run", "run")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storageRef").value(runRef));

        // 已是 VALID 的档案再调 verify：仍诚实返回 UNKNOWN，且不把已由观测确认的 VALID 改坏。
        mvc.perform(authed(post("/api/profiles/" + id + "/verify")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("UNKNOWN"))
                .andExpect(jsonPath("$.profileStatus").value("VALID"));

        // VALID 状态的重新验证走 verifyProfile + 正常 load，不借 purpose=verify 绕过。
        mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "session-reverify", "verify")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("profile-not-verified"));
    }

    @Test
    void loadReusesRefPerSessionAndIssuesNewAfterConsumption() throws Exception {
        String id = create("ref-reuse");
        byte[] cipher = "cipher".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);
        uploadV2(id, base64, cipher);
        markLoggedIn(id, 2L, "run-ref-reuse", 0, 1000L);

        String body = mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "session-a", "run")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String first = om.readTree(body).get("storageRef").asText();

        mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "session-b", "run")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storageRef", matchesPattern("^srf_[a-f0-9]{32}$")));

        refBackend.markRefUsed(first);
        String afterConsume = mvc.perform(authed(post("/api/profiles/load"))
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
        String body = mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v1", "verify-once-session", "verify")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String ref = om.readTree(body).get("storageRef").asText();
        refBackend.markRefUsed(ref);
        mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v1", "verify-once-session", "verify")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("profile-not-verified"));
    }

    @Test
    void loadRejectsBadProfileRefAndWrongVersion() throws Exception {
        String id = create("bad-ref");
        mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_bad", "s", "run")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("profile-ref-invalid"));

        mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "s", "run")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("profile-version-conflict"))
                .andExpect(jsonPath("$.profileId").value(id))
                .andExpect(jsonPath("$.currentVersion").value(1))
                .andExpect(jsonPath("$.requestedVersion").value(2));
    }

    @Test
    void observationsRequireServiceTokenAndEnforceMonotonicIdempotentSemantics() throws Exception {
        String id = create("observe");
        byte[] cipher = "cipher".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);
        uploadV2(id, base64, cipher);

        // 服务链只认 X-Service-Token：缺令牌、错令牌、只带用户 JWT 都是 401。
        mvc.perform(post("/api/profiles/" + id + "/observations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGGED_IN", "run-1", 1, 1000L)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));
        mvc.perform(post("/api/profiles/" + id + "/observations")
                        .header("X-Service-Token", "wrong-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGGED_IN", "run-1", 1, 1000L)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));
        mvc.perform(post("/api/profiles/" + id + "/observations")
                        .header(AUTH_HEADER, "Bearer " + token)
                        .header(PROJECT_HEADER, PROJECT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGGED_IN", "run-1", 1, 1000L)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));

        // 旧版本只记事件，不改当前状态。
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(1, "LOGIN_REQUIRED", "run-old", 0, 1000L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stored").value(false))
                .andExpect(jsonPath("$.profileStatus").value("UNVERIFIED"));
        mvc.perform(authed(get("/api/profiles/" + id)))
                .andExpect(jsonPath("$.status").value("UNVERIFIED"));

        // 当前版本的新观测：落库并推进状态。
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGGED_IN", "run-1", 1, 1000L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stored").value(true))
                .andExpect(jsonPath("$.profileStatus").value("VALID"));

        // 完全相同幂等键 + 相同内容重放：202，不重复落库、不改状态。
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGGED_IN", "run-1", 1, 1000L)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.stored").value(false))
                .andExpect(jsonPath("$.profileStatus").value("VALID"));

        // 幂等键相同但 result 不同：拒绝（400 invalid-argument），不能覆盖首次判定。
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGIN_REQUIRED", "run-1", 1, 1000L)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        // 幂等键相同且 result 相同但 observedAt 不同：同样属于内容不一致，拒绝。
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGGED_IN", "run-1", 1, 9999L)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        // 迟到的旧观测（observedAt=999 < 已记录 1000）：只记事件，不能把 VALID 打回 EXPIRED。
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGIN_REQUIRED", "run-stale", 0, 999L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stored").value(false))
                .andExpect(jsonPath("$.profileStatus").value("VALID"));
        mvc.perform(authed(get("/api/profiles/" + id)))
                .andExpect(jsonPath("$.status").value("VALID"));
    }

    @Test
    void observationsSetExpiredAndNewerObservationRecovers() throws Exception {
        String id = create("observe-expired");
        byte[] cipher = "cipher".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);
        uploadV2(id, base64, cipher);

        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGIN_REQUIRED", "run-exp", 2, 2000L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stored").value(true))
                .andExpect(jsonPath("$.profileStatus").value("EXPIRED"));

        mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "session-exp", "run")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("profile-login-required"))
                .andExpect(jsonPath("$.profileStatus").value("EXPIRED"));

        // verify 无真实探测能力：只能返回 UNKNOWN，且不擅自改状态（EXPIRED 保持）。
        mvc.perform(authed(post("/api/profiles/" + id + "/verify")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("UNKNOWN"))
                .andExpect(jsonPath("$.profileStatus").value("EXPIRED"));

        // 更新的观测（observedAt=3000 > 2000）可以把状态推进回 VALID。
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGGED_IN", "run-exp-2", 0, 3000L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stored").value(true))
                .andExpect(jsonPath("$.profileStatus").value("VALID"));
        mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "session-exp-2", "run")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("VALID"));

        // 介于两者之间的迟到观测（observedAt=2500 < 3000）仍被忽略，不回退状态。
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGIN_REQUIRED", "run-late", 0, 2500L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stored").value(false))
                .andExpect(jsonPath("$.profileStatus").value("VALID"));
    }

    @Test
    void observationIdempotencyKeyIsScopedByProfile() throws Exception {
        String first = create("observe-scope-a");
        String second = create("observe-scope-b");
        byte[] cipher = "cipher".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);
        uploadV2(first, base64, cipher);
        uploadV2(second, base64, cipher);

        // 相同 runId/profileVersion/stepIndex 在两个档案下互不串用：都是首次落库。
        mvc.perform(observations(first)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGGED_IN", "run-shared", 0, 1000L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stored").value(true))
                .andExpect(jsonPath("$.profileStatus").value("VALID"));
        mvc.perform(observations(second)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGGED_IN", "run-shared", 0, 1000L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stored").value(true))
                .andExpect(jsonPath("$.profileStatus").value("VALID"));
        // 各自的重放互不影响。
        mvc.perform(observations(second)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGGED_IN", "run-shared", 0, 1000L)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.stored").value(false));
    }

    @Test
    void observationsRejectMalformedBodyOverflowAndTooLongRunId() throws Exception {
        String id = create("observe-bad");

        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"profileVersion\":1,\"result\":\"LOGGED_IN\","
                                + "\"runId\":\"r\",\"stepIndex\":0,\"observedAt\":1,\"extra\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        // observedAt 超出 Instant 可表示范围（Long.MAX_VALUE/Long.MIN_VALUE/超过 9999 年/负数）→ 400，不是 500。
        for (String observedAt : new String[]{"9223372036854775807", "-9223372036854775808", "253402300800000", "-1"}) {
            mvc.perform(observations(id)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"profileVersion\":1,\"result\":\"UNKNOWN\",\"runId\":\"r\",\"stepIndex\":0,\"observedAt\":" + observedAt + "}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("invalid-argument"));
        }
        // 非整数 observedAt / 非法 result / 缺 runId 同样是 400。
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"profileVersion\":1,\"result\":\"UNKNOWN\",\"runId\":\"r\",\"stepIndex\":0,\"observedAt\":1.5}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(1, "MAYBE", "r", 0, 1L)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"profileVersion\":1,\"result\":\"UNKNOWN\",\"stepIndex\":0,\"observedAt\":1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        // runId 超过列长度 255 → 400 invalid-argument。
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(1, "UNKNOWN", "r".repeat(256), 0, 1L)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-argument"));

        // 边界：observedAt=Instant 最大毫秒时刻、runId 长度 255 可受理（UNKNOWN 不改状态）。
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(1, "UNKNOWN", "r".repeat(255), 0, 253402300799999L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stored").value(false))
                .andExpect(jsonPath("$.profileStatus").value("UNVERIFIED"));

        mvc.perform(post("/api/profiles/prof_missing/observations")
                        .header("X-Service-Token", SERVICE_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(1, "LOGGED_IN", "r", 0, 1L)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("profile-not-found"));
        // 确认上面的非法请求没有把该档案推进状态。
        mvc.perform(authed(get("/api/profiles/" + id)))
                .andExpect(jsonPath("$.status").value("UNVERIFIED"))
                .andExpect(jsonPath("$.currentVersion").value(1));
    }

    @Test
    void updateAndObservationOnDeletedProfileReturnGone() throws Exception {
        String id = create("deleted");
        uploadV2(id, Base64.getEncoder().encodeToString("cipher".getBytes(StandardCharsets.UTF_8)),
                "cipher".getBytes(StandardCharsets.UTF_8));
        mvc.perform(authed(delete("/api/profiles/" + id)))
                .andExpect(status().isNoContent());
        byte[] cipher = "cipher-2".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);
        mvc.perform(authed(put("/api/profiles/" + id + "/storage-ref"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(2, 1, base64, sha256(cipher))))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("profile-deleted"));
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGGED_IN", "r-del", 0, 1L)))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("profile-deleted"));
        mvc.perform(authed(post("/api/profiles/" + id + "/verify")))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("profile-deleted"));
        mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody("prf_" + id + "@v2", "sess-del", "run")))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("profile-deleted"));
        mvc.perform(authed(get("/api/profiles/" + id)))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("profile-deleted"));
    }

    @Test
    void softDeleteRevokesIssuedStorageRefsAndKeepsRetentionMetadata() throws Exception {
        String id = create("soft-delete");
        byte[] cipher = "cipher".getBytes(StandardCharsets.UTF_8);
        String base64 = Base64.getEncoder().encodeToString(cipher);
        uploadV2(id, base64, cipher);

        String profileRef = "prf_" + id + "@v2";
        String sessionId = "verify-soft-delete";
        String loadBody = mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody(profileRef, sessionId, "verify")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String ref = om.readTree(loadBody).get("storageRef").asText();
        assertThat(refBackend.isRefUsable(ref)).isTrue();
        assertThat(bindingRepository.findBySessionIdAndProfileRefAndPurpose(sessionId, profileRef, "verify"))
                .isPresent();

        // 先标记为 VALID，验证软删只改删除/留存元数据，不抹掉审计所需的状态字段。
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(2, "LOGGED_IN", "run-soft-del", 0, 1000L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.profileStatus").value("VALID"));

        Instant beforeDelete = Instant.now();
        mvc.perform(authed(delete("/api/profiles/" + id)))
                .andExpect(status().isNoContent());

        // 已签发 ref 立即吊销（不可再兑换）；该档案的 load 绑定行被清理。
        assertThat(refBackend.isRefUsable(ref)).isFalse();
        assertThat(bindingRepository.findBySessionIdAndProfileRefAndPurpose(sessionId, profileRef, "verify"))
                .isEmpty();

        ProfileEntity after = profileRepository.findById(id).orElseThrow();
        assertThat(after.getDeletedAt()).isNotNull();
        assertThat(after.getStatus()).isEqualTo(ProfileStatus.VALID);
        assertThat(after.getName()).isEqualTo("soft-delete");
        assertThat(after.getRetentionUntil()).isNotNull();
        assertThat(after.getRetentionUntil()).isAfterOrEqualTo(beforeDelete.plus(Duration.ofDays(30)));
        assertThat(after.getRetentionUntil()).isBefore(Instant.now().plus(Duration.ofDays(30)).plusSeconds(5));

        // 软删后 load 返回 410 profile-deleted（不会走到兑换步骤）。
        mvc.perform(authed(post("/api/profiles/load"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody(profileRef, sessionId, "verify")))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("profile-deleted"));

        // DELETE 幂等：重复删除仍 204，且不延长 retentionUntil。
        Instant retention = after.getRetentionUntil();
        mvc.perform(authed(delete("/api/profiles/" + id)))
                .andExpect(status().isNoContent());
        assertThat(profileRepository.findById(id).orElseThrow().getRetentionUntil()).isEqualTo(retention);
    }

    @Test
    void observationsRejectProfileFromAnotherProject() throws Exception {
        String id = create("other-project-profile", OTHER_PROJECT);
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(1, "LOGGED_IN", "run-other", 0, 1L)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
        // 同一用户在 proj-other 也是成员：用户侧读取正常，状态未被越权观测改动。
        mvc.perform(asUser(get("/api/profiles/" + id), OTHER_PROJECT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UNVERIFIED"));
    }

    @Test
    void userEndpointsRequireJwtAndProjectMembership() throws Exception {
        String id = create("auth-check");
        // 401：缺 JWT / 无效 JWT（即使带项目头）。
        mvc.perform(get("/api/profiles/" + id).header(PROJECT_HEADER, PROJECT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));
        mvc.perform(get("/api/profiles/" + id)
                        .header(AUTH_HEADER, "Bearer not-a-jwt")
                        .header(PROJECT_HEADER, PROJECT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));
        // 403：已认证但缺项目头。
        mvc.perform(get("/api/profiles/" + id).header(AUTH_HEADER, "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
        // 403：非成员带别人的项目头。
        String outsider = registerAndLogin("c5-outsider-" + UUID.randomUUID().toString().replace("-", "") + "@example.test");
        mvc.perform(get("/api/profiles/" + id)
                        .header(AUTH_HEADER, "Bearer " + outsider)
                        .header(PROJECT_HEADER, PROJECT))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("project-mismatch"));
        // 对照：成员带自己的项目头可访问。
        mvc.perform(authed(get("/api/profiles/" + id)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.profileId").value(id));
    }

    // ------------------------------------------------------------ helpers

    private MockHttpServletRequestBuilder authed(MockHttpServletRequestBuilder builder) {
        return asUser(builder, PROJECT);
    }

    private MockHttpServletRequestBuilder asUser(MockHttpServletRequestBuilder builder, String projectId) {
        return builder.header(AUTH_HEADER, "Bearer " + token).header(PROJECT_HEADER, projectId);
    }

    private MockHttpServletRequestBuilder observations(String profileId) {
        return post("/api/profiles/" + profileId + "/observations")
                .header("X-Service-Token", SERVICE_TOKEN);
    }

    private void uploadV2(String id, String base64, byte[] cipher) throws Exception {
        mvc.perform(authed(put("/api/profiles/" + id + "/storage-ref"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(1, 1, base64, sha256(cipher))))
                .andExpect(status().isOk());
    }

    private void markLoggedIn(String id, long version, String runId, int stepIndex, long observedAt) throws Exception {
        mvc.perform(observations(id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(observationBody(version, "LOGGED_IN", runId, stepIndex, observedAt)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stored").value(true))
                .andExpect(jsonPath("$.profileStatus").value("VALID"));
    }

    private void ensureMembership(String projectId, long userId) {
        if (!projectRepository.existsById(projectId)) {
            ProjectEntity project = ProjectEntity.newProject();
            project.setId(projectId);
            project.setName("c5-" + projectId);
            projectRepository.save(project);
        }
        ProjectMemberEntity member = ProjectMemberEntity.newMember();
        member.setUserId(userId);
        member.setProjectId(projectId);
        member.setRole("OWNER");
        memberRepository.save(member);
    }

    private String registerAndLogin(String email) throws Exception {
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD
                                + "\",\"displayName\":\"c5-tester\"}"))
                .andExpect(status().isCreated());
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String jwt = om.readTree(body).get("token").asText();
        if (jwt == null || jwt.isBlank()) {
            throw new IllegalStateException("登录响应缺少 token: " + body);
        }
        return jwt;
    }

    private String create(String name) throws Exception {
        return create(name, PROJECT);
    }

    private String create(String name, String projectId) throws Exception {
        String body = mvc.perform(asUser(post("/api/profiles"), projectId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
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
