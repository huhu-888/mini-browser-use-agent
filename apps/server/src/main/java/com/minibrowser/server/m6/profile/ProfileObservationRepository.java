package com.minibrowser.server.m6.profile;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ProfileObservationRepository extends JpaRepository<ProfileObservationEntity, Long> {

    /**
     * 幂等键必须带 profileId：同一 runId/version/stepIndex 在不同档案下是互不相关的观测，
     * 不能跨档案串用同一个幂等槽位（数据库唯一约束同步改为 (profile_id, run_id, profile_version, step_index)）。
     */
    Optional<ProfileObservationEntity> findByProfileIdAndRunIdAndProfileVersionAndStepIndex(
            String profileId, String runId, long profileVersion, int stepIndex);

    /**
     * 某档案某版本已记录观测中 observedAt 最新的一条；用于单调更新判断：
     * 迟到/乱序到达的旧观测（observedAt 更小）只落事件，不允许回写 status。
     */
    Optional<ProfileObservationEntity> findTopByProfileIdAndProfileVersionOrderByObservedAtDesc(
            String profileId, long profileVersion);
}
