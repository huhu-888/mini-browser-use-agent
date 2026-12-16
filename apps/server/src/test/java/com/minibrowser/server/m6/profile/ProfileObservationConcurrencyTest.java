package com.minibrowser.server.m6.profile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "app.security.service-token=test-service-token",
        "app.security.service-token-project-id=proj-test",
        "app.profile.ref-store=memory"
})
class ProfileObservationConcurrencyTest {

    private static final String PROJECT = "proj-test";
    private static final long VERSION = 1L;
    private static final int STEP_INDEX = 0;

    @Autowired
    private ProfileObservationService observations;

    @Autowired
    private ProfileService profiles;

    @Autowired
    private ProfileStorageService storage;

    @Autowired
    private ProfileRepository profileRepository;

    @Autowired
    private ProfileObservationRepository observationRepository;

    @Autowired
    private ProfileLoadBindingRepository bindingRepository;

    @Autowired
    private ObjectMapper om;

    @Test
    void sameProfileConcurrentSameIdempotencyKeyStoresExactlyOneEvent() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String profileId = profiles.create(PROJECT,
                new ProfileDtos.CreateProfileRequest("obs-concurrent-a-" + suffix, null)).profileId();
        String runId = "run-concurrent-" + suffix;
        JsonNode body = observationBody(runId, VERSION, "LOGGED_IN", STEP_INDEX, 1000L);

        try {
            List<ProfileObservationService.Outcome> outcomes = runConcurrently(
                    () -> observations.observe(profileId, body),
                    () -> observations.observe(profileId, body));

            // 同档案同幂等键：一个真正落库，另一个是幂等重放；不能出现两条事件或两个 stored=true。
            assertThat(outcomes.stream().filter(ProfileObservationService.Outcome::stored).count())
                    .isEqualTo(1);
            assertThat(outcomes.stream().filter(ProfileObservationService.Outcome::replay).count())
                    .isEqualTo(1);
            assertThat(outcomes).allSatisfy(o -> assertThat(o.profileStatus()).isEqualTo("VALID"));
            Optional<ProfileObservationEntity> stored = observationRepository
                    .findByProfileIdAndRunIdAndProfileVersionAndStepIndex(profileId, runId, VERSION, STEP_INDEX);
            assertThat(stored).isPresent();
            assertThat(stored.get().getResult()).isEqualTo("LOGGED_IN");
            assertThat(profileRepository.findById(profileId).orElseThrow().getStatus())
                    .isEqualTo(ProfileStatus.VALID);
        } finally {
            cleanUp(profileId, runId);
        }
    }

    @Test
    void sameIdempotencyKeyOnDifferentProfilesIsIsolated() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String first = profiles.create(PROJECT,
                new ProfileDtos.CreateProfileRequest("obs-concurrent-c-" + suffix, null)).profileId();
        String second = profiles.create(PROJECT,
                new ProfileDtos.CreateProfileRequest("obs-concurrent-d-" + suffix, null)).profileId();
        String runId = "run-isolated-" + suffix;
        JsonNode body = observationBody(runId, VERSION, "LOGGED_IN", STEP_INDEX, 1000L);

        try {
            List<ProfileObservationService.Outcome> outcomes = runConcurrently(
                    () -> observations.observe(first, body),
                    () -> observations.observe(second, body));

            // 幂等键包含 profileId：两个不同档案提交同一 runId/version/step 必须各自独立落库。
            assertThat(outcomes).containsExactly(
                    new ProfileObservationService.Outcome(true, "VALID", false),
                    new ProfileObservationService.Outcome(true, "VALID", false));
            assertThat(observationRepository
                    .findByProfileIdAndRunIdAndProfileVersionAndStepIndex(first, runId, VERSION, STEP_INDEX))
                    .isPresent();
            assertThat(observationRepository
                    .findByProfileIdAndRunIdAndProfileVersionAndStepIndex(second, runId, VERSION, STEP_INDEX))
                    .isPresent();
            assertThat(profileRepository.findById(first).orElseThrow().getStatus())
                    .isEqualTo(ProfileStatus.VALID);
            assertThat(profileRepository.findById(second).orElseThrow().getStatus())
                    .isEqualTo(ProfileStatus.VALID);
        } finally {
            cleanUp(first, runId);
            cleanUp(second, runId);
        }
    }

    @Test
    void sameSessionConcurrentLoadsReturnSameStorageRefAndSingleBinding() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        ProfileDtos.ProfileMeta meta = profiles.create(PROJECT,
                new ProfileDtos.CreateProfileRequest("load-concurrent-a-" + suffix, null));
        String sessionId = "sess-load-" + suffix;
        JsonNode body = loadBody(meta.profileRef(), VERSION, sessionId, "verify");

        try {
            List<ProfileDtos.StorageRefResponse> responses = runConcurrently(
                    () -> storage.load(PROJECT, body),
                    () -> storage.load(PROJECT, body));

            assertThat(responses).hasSize(2);
            assertThat(responses.get(0).storageRef()).isNotBlank();
            // 同一会话/档案/用途并发 load：锁定 profile 行 + 唯一约束兜底，两个请求拿到同一个 ref。
            assertThat(responses.get(1).storageRef()).isEqualTo(responses.get(0).storageRef());
            assertThat(responses.get(0).profileId()).isEqualTo(meta.profileId());
            Optional<ProfileLoadBindingEntity> binding = bindingRepository
                    .findBySessionIdAndProfileRefAndPurpose(sessionId, meta.profileRef(), "verify");
            assertThat(binding).isPresent();
            assertThat(binding.get().getStorageRef()).isEqualTo(responses.get(0).storageRef());
        } finally {
            bindingRepository.findBySessionIdAndProfileRefAndPurpose(sessionId, meta.profileRef(), "verify")
                    .ifPresent(bindingRepository::delete);
            cleanUp(meta.profileId(), null);
        }
    }

    @Test
    void differentSessionsConcurrentLoadsIssueDistinctRefs() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        ProfileDtos.ProfileMeta meta = profiles.create(PROJECT,
                new ProfileDtos.CreateProfileRequest("load-concurrent-b-" + suffix, null));
        String sessionA = "sess-load-a-" + suffix;
        String sessionB = "sess-load-b-" + suffix;
        JsonNode bodyA = loadBody(meta.profileRef(), VERSION, sessionA, "verify");
        JsonNode bodyB = loadBody(meta.profileRef(), VERSION, sessionB, "verify");

        try {
            List<ProfileDtos.StorageRefResponse> responses = runConcurrently(
                    () -> storage.load(PROJECT, bodyA),
                    () -> storage.load(PROJECT, bodyB));

            assertThat(responses.get(0).storageRef()).isNotBlank();
            assertThat(responses.get(1).storageRef()).isNotBlank();
            assertThat(responses.get(0).storageRef()).isNotEqualTo(responses.get(1).storageRef());
            assertThat(bindingRepository.findBySessionIdAndProfileRefAndPurpose(sessionA, meta.profileRef(), "verify"))
                    .isPresent();
            assertThat(bindingRepository.findBySessionIdAndProfileRefAndPurpose(sessionB, meta.profileRef(), "verify"))
                    .isPresent();
        } finally {
            bindingRepository.findBySessionIdAndProfileRefAndPurpose(sessionA, meta.profileRef(), "verify")
                    .ifPresent(bindingRepository::delete);
            bindingRepository.findBySessionIdAndProfileRefAndPurpose(sessionB, meta.profileRef(), "verify")
                    .ifPresent(bindingRepository::delete);
            cleanUp(meta.profileId(), null);
        }
    }

    private JsonNode observationBody(String runId, long version, String result, int stepIndex, long observedAt)
            throws Exception {
        return om.readTree("{\"profileVersion\":" + version + ",\"result\":\"" + result
                + "\",\"runId\":\"" + runId + "\",\"stepIndex\":" + stepIndex
                + ",\"observedAt\":" + observedAt + "}");
    }

    private JsonNode loadBody(String profileRef, long version, String sessionId, String purpose) throws Exception {
        // 注意：/profiles/load 只接受 profileRef/sessionId/purpose 三个字段（版本从 profileRef 解析），
        // 多传 version 会被 ensureOnlyFields 判成 400 invalid-argument。
        String expectedRef = "prf_" + profileRef.substring("prf_".length(), profileRef.lastIndexOf("@v"))
                + "@v" + version;
        if (!expectedRef.equals(profileRef)) {
            throw new IllegalArgumentException("profileRef 与 version 不一致: " + profileRef + " / " + version);
        }
        return om.readTree("{\"profileRef\":\"" + profileRef
                + "\",\"sessionId\":\"" + sessionId + "\",\"purpose\":\"" + purpose + "\"}");
    }

    private void cleanUp(String profileId, String runId) {
        if (runId != null) {
            observationRepository.findByProfileIdAndRunIdAndProfileVersionAndStepIndex(profileId, runId, VERSION, STEP_INDEX)
                    .ifPresent(observationRepository::delete);
        }
        profileRepository.deleteById(profileId);
    }

    private static <T> List<T> runConcurrently(Callable<T> one, Callable<T> two) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<T> wrappedOne = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return one.call();
            };
            Callable<T> wrappedTwo = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return two.call();
            };
            Future<T> firstResult = pool.submit(wrappedOne);
            Future<T> secondResult = pool.submit(wrappedTwo);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            return List.of(firstResult.get(15, TimeUnit.SECONDS), secondResult.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }
}
