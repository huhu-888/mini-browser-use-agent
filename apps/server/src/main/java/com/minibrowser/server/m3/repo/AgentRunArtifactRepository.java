package com.minibrowser.server.m3.repo;

import com.minibrowser.server.m3.entity.AgentRunArtifactEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface AgentRunArtifactRepository extends JpaRepository<AgentRunArtifactEntity, Long> {
    Optional<AgentRunArtifactEntity> findByRunIdAndSeq(String runId, int seq);

    Optional<AgentRunArtifactEntity> findByArtifactKey(String artifactKey);

    List<AgentRunArtifactEntity> findByRunIdAndSeqGreaterThanOrderBySeqAsc(String runId, int afterSeq, Pageable pageable);

    List<AgentRunArtifactEntity> findByRunIdAndKindAndSeqGreaterThanOrderBySeqAsc(String runId, String kind, int afterSeq, Pageable pageable);

    List<AgentRunArtifactEntity> findByRunIdAndIsEvidenceTrueOrderBySeqAsc(String runId);
}
