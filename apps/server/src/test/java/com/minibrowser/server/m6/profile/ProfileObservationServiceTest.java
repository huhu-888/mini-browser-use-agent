package com.minibrowser.server.m6.profile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m2.api.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProfileObservationServiceTest {

    private static final String PROJECT = "proj-1";
    private static final String PROFILE_ID = "prof_obs";
    private static final long VERSION = 1L;
    private static final String RUN_ID = "run-dup";
    private static final ObjectMapper OM = new ObjectMapper();

    private ProfileRepository profiles;
    private ProfileObservationRepository observations;
    private ProfileObservationService service;
    private ProfileEntity profile;

    @BeforeEach
    void setUp() {
        profiles = mock(ProfileRepository.class);
        observations = mock(ProfileObservationRepository.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        TransactionStatus txStatus = mock(TransactionStatus.class);
        when(txManager.getTransaction(any(TransactionDefinition.class))).thenReturn(txStatus);

        profile = profile();
        when(profiles.findWithLockById(PROFILE_ID)).thenReturn(Optional.of(profile));
        when(observations.saveAndFlush(any(ProfileObservationEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(profiles.save(profile)).thenReturn(profile);
        // 默认没有更早的观测（空表）；需要验证单调性的用例自行覆盖。
        when(observations.findTopByProfileIdAndProfileVersionOrderByObservedAtDesc(PROFILE_ID, VERSION))
                .thenReturn(Optional.empty());

        service = new ProfileObservationService(profiles, observations, PROJECT, txManager);
    }

    @Test
    void duplicateKeyInsertIsReplayedAfterRollback() throws Exception {
        ProfileObservationEntity existing = existing("LOGGED_IN", 1000L);
        when(observations.findByProfileIdAndRunIdAndProfileVersionAndStepIndex(PROFILE_ID, RUN_ID, VERSION, 0))
                .thenReturn(Optional.empty(), Optional.of(existing));
        when(observations.saveAndFlush(any(ProfileObservationEntity.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate idempotency key"));

        ProfileObservationService.Outcome outcome = service.observe(PROFILE_ID, body(VERSION, "LOGGED_IN", RUN_ID, 0, 1000L));

        assertThat(outcome).isEqualTo(
                new ProfileObservationService.Outcome(false, "UNVERIFIED", true));
        verify(observations, times(1)).saveAndFlush(any(ProfileObservationEntity.class));
        verify(profiles, never()).save(any(ProfileEntity.class));
        verify(observations, times(2))
                .findByProfileIdAndRunIdAndProfileVersionAndStepIndex(PROFILE_ID, RUN_ID, VERSION, 0);
    }

    @Test
    void newCurrentVersionObservationStoresAndUpdatesStatus() throws Exception {
        when(observations.findByProfileIdAndRunIdAndProfileVersionAndStepIndex(PROFILE_ID, RUN_ID, VERSION, 0))
                .thenReturn(Optional.empty());

        ProfileObservationService.Outcome outcome = service.observe(PROFILE_ID, body(VERSION, "LOGGED_IN", RUN_ID, 0, 1000L));

        assertThat(outcome).isEqualTo(
                new ProfileObservationService.Outcome(true, "VALID", false));
        assertThat(profile.getStatus()).isEqualTo(ProfileStatus.VALID);
        assertThat(profile.getLastVerifiedAt()).isNotNull();
        verify(profiles).save(profile);
        ArgumentCaptor<ProfileObservationEntity> saved = ArgumentCaptor.forClass(ProfileObservationEntity.class);
        verify(observations).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getProfileId()).isEqualTo(PROFILE_ID);
        assertThat(saved.getValue().getProfileVersion()).isEqualTo(VERSION);
        assertThat(saved.getValue().getRunId()).isEqualTo(RUN_ID);
        assertThat(saved.getValue().getStepIndex()).isZero();
        assertThat(saved.getValue().getResult()).isEqualTo("LOGGED_IN");
        assertThat(saved.getValue().getObservedAt()).isEqualTo(Instant.ofEpochMilli(1000L));
    }

    @Test
    void replayedObservationWithDifferentResultIsRejectedAsInvalidArgument() throws Exception {
        when(observations.findByProfileIdAndRunIdAndProfileVersionAndStepIndex(PROFILE_ID, RUN_ID, VERSION, 0))
                .thenReturn(Optional.of(existing("LOGIN_REQUIRED", 1000L)));

        assertThatThrownBy(() -> service.observe(
                PROFILE_ID, body(VERSION, "LOGGED_IN", RUN_ID, 0, 1000L)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(400);
                    assertThat(e.getCode()).isEqualTo("invalid-argument");
                });
        verify(observations, never()).saveAndFlush(any(ProfileObservationEntity.class));
        verify(profiles, never()).save(any(ProfileEntity.class));
    }

    @Test
    void replayedObservationWithDifferentObservedAtIsRejected() throws Exception {
        when(observations.findByProfileIdAndRunIdAndProfileVersionAndStepIndex(PROFILE_ID, RUN_ID, VERSION, 0))
                .thenReturn(Optional.of(existing("LOGGED_IN", 1000L)));

        assertThatThrownBy(() -> service.observe(
                PROFILE_ID, body(VERSION, "LOGGED_IN", RUN_ID, 0, 2000L)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(400);
                    assertThat(e.getCode()).isEqualTo("invalid-argument");
                });
    }

    @Test
    void observationFromAnotherProfileDoesNotReplayThisProfilesKey() throws Exception {
        // 同一 runId/version/step 在另一个档案（prof_other）下已存在，不应影响本档案的存储。
        when(observations.findByProfileIdAndRunIdAndProfileVersionAndStepIndex(PROFILE_ID, RUN_ID, VERSION, 0))
                .thenReturn(Optional.empty());

        ProfileObservationService.Outcome outcome = service.observe(PROFILE_ID, body(VERSION, "LOGGED_IN", RUN_ID, 0, 1000L));

        assertThat(outcome).isEqualTo(new ProfileObservationService.Outcome(true, "VALID", false));
        verify(observations).findByProfileIdAndRunIdAndProfileVersionAndStepIndex("prof_obs", RUN_ID, VERSION, 0);
        verify(observations, never()).findByProfileIdAndRunIdAndProfileVersionAndStepIndex("prof_other", RUN_ID, VERSION, 0);
    }

    @Test
    void staleObservationDoesNotOverrideNewerObservationStatus() throws Exception {
        profile.setStatus(ProfileStatus.VALID);
        when(observations.findTopByProfileIdAndProfileVersionOrderByObservedAtDesc(PROFILE_ID, VERSION))
                .thenReturn(Optional.of(existing("LOGGED_IN", 5000L)));
        when(observations.findByProfileIdAndRunIdAndProfileVersionAndStepIndex(PROFILE_ID, RUN_ID, VERSION, 0))
                .thenReturn(Optional.empty());
        Instant lastVerifiedBefore = profile.getLastVerifiedAt();

        // 迟到的旧观测（observedAt=1000 < 已记录的 5000）只落事件，不能把 VALID 打回 EXPIRED。
        ProfileObservationService.Outcome outcome = service.observe(
                PROFILE_ID, body(VERSION, "LOGIN_REQUIRED", RUN_ID, 0, 1000L));

        assertThat(outcome).isEqualTo(new ProfileObservationService.Outcome(false, "VALID", false));
        assertThat(profile.getStatus()).isEqualTo(ProfileStatus.VALID);
        assertThat(profile.getLastVerifiedAt()).isEqualTo(lastVerifiedBefore);
        verify(profiles, never()).save(any(ProfileEntity.class));
        verify(observations, times(1)).saveAndFlush(any(ProfileObservationEntity.class));
    }

    @Test
    void observationAtSameObservedAtStillAppliesInArrivalOrder() throws Exception {
        when(observations.findTopByProfileIdAndProfileVersionOrderByObservedAtDesc(PROFILE_ID, VERSION))
                .thenReturn(Optional.of(existing("LOGGED_IN", 1000L)));
        when(observations.findByProfileIdAndRunIdAndProfileVersionAndStepIndex(PROFILE_ID, RUN_ID, VERSION, 0))
                .thenReturn(Optional.empty());

        ProfileObservationService.Outcome outcome = service.observe(
                PROFILE_ID, body(VERSION, "LOGIN_REQUIRED", RUN_ID, 0, 1000L));

        assertThat(outcome).isEqualTo(new ProfileObservationService.Outcome(true, "EXPIRED", false));
        assertThat(profile.getStatus()).isEqualTo(ProfileStatus.EXPIRED);
    }

    @Test
    void observationForOldProfileVersionStoresEventWithoutChangingCurrentStatus() throws Exception {
        profile.setCurrentVersion(2);
        when(observations.findByProfileIdAndRunIdAndProfileVersionAndStepIndex(PROFILE_ID, RUN_ID, 1L, 0))
                .thenReturn(Optional.empty());

        ProfileObservationService.Outcome outcome = service.observe(
                PROFILE_ID, body(1L, "LOGIN_REQUIRED", RUN_ID, 0, 1000L));

        assertThat(outcome).isEqualTo(new ProfileObservationService.Outcome(false, "UNVERIFIED", false));
        assertThat(profile.getStatus()).isEqualTo(ProfileStatus.UNVERIFIED);
        verify(profiles, never()).save(any(ProfileEntity.class));
        ArgumentCaptor<ProfileObservationEntity> saved = ArgumentCaptor.forClass(ProfileObservationEntity.class);
        verify(observations).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getProfileVersion()).isEqualTo(1L);
        assertThat(saved.getValue().getResult()).isEqualTo("LOGIN_REQUIRED");
    }

    @Test
    void unknownResultStoresEventWithoutChangingStatus() throws Exception {
        when(observations.findByProfileIdAndRunIdAndProfileVersionAndStepIndex(PROFILE_ID, RUN_ID, VERSION, 0))
                .thenReturn(Optional.empty());

        ProfileObservationService.Outcome outcome = service.observe(
                PROFILE_ID, body(VERSION, "UNKNOWN", RUN_ID, 0, 1000L));

        assertThat(outcome).isEqualTo(new ProfileObservationService.Outcome(false, "UNVERIFIED", false));
        assertThat(profile.getStatus()).isEqualTo(ProfileStatus.UNVERIFIED);
        verify(profiles, never()).save(any(ProfileEntity.class));
        verify(observations, times(1)).saveAndFlush(any(ProfileObservationEntity.class));
    }

    @Test
    void observedAtOutOfInstantRangeIsRejectedWithInvalidArgument() throws Exception {
        for (long observedAt : new long[]{Long.MAX_VALUE, Long.MIN_VALUE, 253402300800000L, -1L}) {
            assertThatThrownBy(() -> service.observe(
                    PROFILE_ID, body(VERSION, "LOGGED_IN", RUN_ID, 0, observedAt)))
                    .as("observedAt=%s", observedAt)
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(400);
                        assertThat(e.getCode()).isEqualTo("invalid-argument");
                    });
        }
        verify(profiles, never()).findWithLockById(any());
        verify(observations, never()).saveAndFlush(any(ProfileObservationEntity.class));
    }

    @Test
    void observedAtAtInstantBoundaryIsAccepted() throws Exception {
        when(observations.findByProfileIdAndRunIdAndProfileVersionAndStepIndex(PROFILE_ID, RUN_ID, VERSION, 0))
                .thenReturn(Optional.empty());

        // 9999-12-31T23:59:59.999Z 是 java.time.Instant 可表示的最大毫秒时刻。
        ProfileObservationService.Outcome outcome = service.observe(
                PROFILE_ID, body(VERSION, "LOGGED_IN", RUN_ID, 0, 253402300799999L));

        assertThat(outcome).isEqualTo(new ProfileObservationService.Outcome(true, "VALID", false));
        ArgumentCaptor<ProfileObservationEntity> saved = ArgumentCaptor.forClass(ProfileObservationEntity.class);
        verify(observations).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getObservedAt()).isEqualTo(Instant.ofEpochMilli(253402300799999L));
    }

    @Test
    void runIdLongerThanColumnIsRejectedWithInvalidArgument() throws Exception {
        String tooLong = "r".repeat(256);

        assertThatThrownBy(() -> service.observe(
                PROFILE_ID, body(VERSION, "LOGGED_IN", tooLong, 0, 1000L)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(400);
                    assertThat(e.getCode()).isEqualTo("invalid-argument");
                });
        verify(profiles, never()).findWithLockById(any());
        verify(observations, never()).saveAndFlush(any(ProfileObservationEntity.class));
    }

    @Test
    void runIdAtMaxLengthIsAccepted() throws Exception {
        String maxLength = "r".repeat(255);
        when(observations.findByProfileIdAndRunIdAndProfileVersionAndStepIndex(PROFILE_ID, maxLength, VERSION, 0))
                .thenReturn(Optional.empty());

        ProfileObservationService.Outcome outcome = service.observe(
                PROFILE_ID, body(VERSION, "LOGGED_IN", maxLength, 0, 1000L));

        assertThat(outcome).isEqualTo(new ProfileObservationService.Outcome(true, "VALID", false));
    }

    @Test
    void observationForProfileInAnotherProjectIsForbidden() throws Exception {
        ProfileEntity foreign = profile();
        foreign.setProjectId("proj-other");
        when(profiles.findWithLockById(PROFILE_ID)).thenReturn(Optional.of(foreign));

        assertThatThrownBy(() -> service.observe(
                PROFILE_ID, body(VERSION, "LOGGED_IN", RUN_ID, 0, 1000L)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(403);
                    assertThat(e.getCode()).isEqualTo("project-mismatch");
                });
        verify(profiles, never()).save(any(ProfileEntity.class));
    }

    @Test
    void deletedProfileIsGone() throws Exception {
        profile.setDeletedAt(Instant.now());

        assertThatThrownBy(() -> service.observe(
                PROFILE_ID, body(VERSION, "LOGGED_IN", RUN_ID, 0, 1000L)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(410);
                    assertThat(e.getCode()).isEqualTo("profile-deleted");
                });
    }

    @Test
    void missingProfileIsNotFound() throws Exception {
        when(profiles.findWithLockById(PROFILE_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.observe(
                PROFILE_ID, body(VERSION, "LOGGED_IN", RUN_ID, 0, 1000L)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(404);
                    assertThat(e.getCode()).isEqualTo("profile-not-found");
                });
    }

    @Test
    void nonIntegralObservedAtIsRejected() throws Exception {
        String json = "{\"profileVersion\":1,\"result\":\"LOGGED_IN\",\"runId\":\"" + RUN_ID
                + "\",\"stepIndex\":0,\"observedAt\":1.5}";
        JsonNode node = OM.readTree(json);

        assertThatThrownBy(() -> service.observe(PROFILE_ID, node))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(400);
                    assertThat(e.getCode()).isEqualTo("invalid-argument");
                });
    }

    private static ProfileEntity profile() {
        ProfileEntity profile = new ProfileEntity();
        profile.setId(PROFILE_ID);
        profile.setProjectId(PROJECT);
        profile.setStatus(ProfileStatus.UNVERIFIED);
        profile.setCurrentVersion((int) VERSION);
        profile.setKeyVersion(1);
        return profile;
    }

    private static ProfileObservationEntity existing(String result, long observedAtMillis) {
        ProfileObservationEntity existing = new ProfileObservationEntity();
        existing.setProfileId(PROFILE_ID);
        existing.setProfileVersion(VERSION);
        existing.setRunId(RUN_ID);
        existing.setStepIndex(0);
        existing.setResult(result);
        existing.setObservedAt(Instant.ofEpochMilli(observedAtMillis));
        return existing;
    }

    private static JsonNode body(long version, String result, String runId, int stepIndex, long observedAt) throws Exception {
        return OM.readTree("{\"profileVersion\":" + version
                + ",\"result\":\"" + result + "\",\"runId\":\"" + runId
                + "\",\"stepIndex\":" + stepIndex + ",\"observedAt\":" + observedAt + "}");
    }
}
