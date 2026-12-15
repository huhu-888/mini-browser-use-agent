package com.minibrowser.server.m6.profile;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ProfileLoadBindingRepository extends JpaRepository<ProfileLoadBindingEntity, Long> {

    Optional<ProfileLoadBindingEntity> findBySessionIdAndProfileRefAndPurpose(
            String sessionId, String profileRef, String purpose);
}
