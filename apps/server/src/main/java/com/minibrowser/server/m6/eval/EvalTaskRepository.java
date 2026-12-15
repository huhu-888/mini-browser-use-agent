package com.minibrowser.server.m6.eval;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface EvalTaskRepository extends JpaRepository<EvalTaskEntity, String> {

    List<EvalTaskEntity> findByRunIdOrderByTaskIdAsc(String runId);

    Optional<EvalTaskEntity> findByRunIdAndTaskId(String runId, String taskId);
}
