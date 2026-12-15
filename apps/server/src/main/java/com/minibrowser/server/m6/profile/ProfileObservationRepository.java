package com.minibrowser.server.m6.profile;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ProfileObservationRepository extends JpaRepository<ProfileObservationEntity, Long> {

    Optional<ProfileObservationEntity> findByRunIdAndProfileVersionAndStepIndex(
            String runId, long profileVersion, int stepIndex);
}
