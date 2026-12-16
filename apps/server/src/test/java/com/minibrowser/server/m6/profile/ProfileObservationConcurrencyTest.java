package com.minibrowser.server.m6.profile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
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

    @Autowired
    private ProfileObservationService observations;

    @Autowired
    private ProfileService profiles;

    @Autowired
    private ProfileRepository profileRepository;

    @Autowired
    private ProfileObservationRepository observationRepository;

    @Autowired
    private ObjectMapper om;

    @Test
    void concurrentSameIdempotencyKeyCannotLeaveTwoStoredObservations() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String first = profiles.create(PROJECT,
                new ProfileDtos.CreateProfileRequest("obs-concurrent-a-" + suffix, null)).profileId();
        String second = profiles.create(PROJECT,
                new ProfileDtos.CreateProfileRequest("obs-concurrent-b-" + suffix, null)).profileId();
        String runId = "run-concurrent-" + suffix;
        JsonNode body = om.readTree(
                "{\"profileVersion\":1,\"result\":\"LOGGED_IN\",\"runId\":\"" + runId
                        + "\",\"stepIndex\":0,\"observedAt\":1000}");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<ProfileObservationService.Outcome> one = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return observations.observe(first, body);
            };
            Callable<ProfileObservationService.Outcome> two = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return observations.observe(second, body);
            };
            Future<ProfileObservationService.Outcome> firstResult = pool.submit(one);
            Future<ProfileObservationService.Outcome> secondResult = pool.submit(two);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<ProfileObservationService.Outcome> outcomes =
                    List.of(firstResult.get(10, TimeUnit.SECONDS),
                            secondResult.get(10, TimeUnit.SECONDS));
            assertThat(outcomes.stream().filter(ProfileObservationService.Outcome::stored).count())
                    .isEqualTo(1);
            assertThat(outcomes.stream().filter(ProfileObservationService.Outcome::replay).count())
                    .isEqualTo(1);
            assertThat(observationRepository.findByRunIdAndProfileVersionAndStepIndex(runId, 1L, 0))
                    .isPresent();
        } finally {
            pool.shutdownNow();
            observationRepository.findByRunIdAndProfileVersionAndStepIndex(runId, 1L, 0)
                    .ifPresent(observationRepository::delete);
            profileRepository.deleteById(first);
            profileRepository.deleteById(second);
        }
    }
}
