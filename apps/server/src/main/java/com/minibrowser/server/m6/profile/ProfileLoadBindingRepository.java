package com.minibrowser.server.m6.profile;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ProfileLoadBindingRepository extends JpaRepository<ProfileLoadBindingEntity, Long> {

    Optional<ProfileLoadBindingEntity> findBySessionIdAndProfileRefAndPurpose(
            String sessionId, String profileRef, String purpose);

    /**
     * 找出某档案所有版本（{@code prf_<profileId>@v*}）已签发的绑定。
     * 软删档案时据此吊销全部仍可能有效的 storageRef，而不是只吊销当前版本的 ref。
     */
    List<ProfileLoadBindingEntity> findByProfileRefStartingWith(String profileRefPrefix);
}
