package com.minibrowser.server.m6.profile;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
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

    @Test
    void duplicateKeyInsertIsReplayedAfterRollback() throws Exception {
        ProfileRepository profiles = mock(ProfileRepository.class);
        ProfileObservationRepository observations = mock(ProfileObservationRepository.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        TransactionStatus txStatus = mock(TransactionStatus.class);
        when(txManager.getTransaction(any(TransactionDefinition.class))).thenReturn(txStatus);

        ProfileEntity profile = profile();
        ProfileObservationEntity existing = new ProfileObservationEntity();
        when(profiles.findWithLockById(PROFILE_ID)).thenReturn(Optional.of(profile));
        when(observations.findByRunIdAndProfileVersionAndStepIndex(RUN_ID, VERSION, 0))
                .thenReturn(Optional.empty(), Optional.of(existing));
        when(observations.saveAndFlush(any(ProfileObservationEntity.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate idempotency key"));

        ProfileObservationService service =
                new ProfileObservationService(profiles, observations, PROJECT, txManager);
        ProfileObservationService.Outcome outcome = service.observe(PROFILE_ID, body());

        assertThat(outcome).isEqualTo(
                new ProfileObservationService.Outcome(false, "UNVERIFIED", true));
        verify(observations, times(1)).saveAndFlush(any(ProfileObservationEntity.class));
        verify(profiles, never()).save(any(ProfileEntity.class));
    }

    @Test
    void newCurrentVersionObservationStoresAndUpdatesStatus() throws Exception {
        ProfileRepository profiles = mock(ProfileRepository.class);
        ProfileObservationRepository observations = mock(ProfileObservationRepository.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        TransactionStatus txStatus = mock(TransactionStatus.class);
        when(txManager.getTransaction(any(TransactionDefinition.class))).thenReturn(txStatus);

        ProfileEntity profile = profile();
        when(profiles.findWithLockById(PROFILE_ID)).thenReturn(Optional.of(profile));
        when(observations.findByRunIdAndProfileVersionAndStepIndex(RUN_ID, VERSION, 0))
                .thenReturn(Optional.empty());
        when(observations.saveAndFlush(any(ProfileObservationEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(profiles.save(profile)).thenReturn(profile);

        ProfileObservationService service =
                new ProfileObservationService(profiles, observations, PROJECT, txManager);
        ProfileObservationService.Outcome outcome = service.observe(PROFILE_ID, body());

        assertThat(outcome).isEqualTo(
                new ProfileObservationService.Outcome(true, "VALID", false));
        assertThat(profile.getStatus()).isEqualTo(ProfileStatus.VALID);
        assertThat(profile.getLastVerifiedAt()).isNotNull();
        verify(profiles).save(profile);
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

    private static com.fasterxml.jackson.databind.JsonNode body() throws Exception {
        return new ObjectMapper().readTree(
                "{\"profileVersion\":1,\"result\":\"LOGGED_IN\",\"runId\":\"" + RUN_ID
                        + "\",\"stepIndex\":0,\"observedAt\":1000}");
    }
}
