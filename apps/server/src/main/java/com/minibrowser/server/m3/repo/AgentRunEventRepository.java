package com.minibrowser.server.m3.repo;

import com.minibrowser.server.m3.entity.AgentRunEventEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface AgentRunEventRepository extends JpaRepository<AgentRunEventEntity, Long> {
    Optional<AgentRunEventEntity> findTopByRunIdOrderBySeqDesc(String runId);

    Optional<AgentRunEventEntity> findTopByRunIdAndTypeOrderBySeqDesc(String runId, String type);

    @Query("select coalesce(max(e.seq), 0) from AgentRunEventEntity e where e.runId = :runId")
    int maxSeq(@Param("runId") String runId);

    List<AgentRunEventEntity> findByRunIdAndSeqGreaterThanOrderBySeqAsc(String runId, int afterSeq, Pageable pageable);

    List<AgentRunEventEntity> findByRunIdAndSeqGreaterThanOrderBySeqAsc(String runId, int afterSeq);

    List<AgentRunEventEntity> findByRunIdOrderBySeqAsc(String runId);
}
