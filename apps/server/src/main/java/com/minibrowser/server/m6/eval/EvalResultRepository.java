package com.minibrowser.server.m6.eval;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface EvalResultRepository extends JpaRepository<EvalResultEntity, String> {

    List<EvalResultEntity> findByRunId(String runId);

    long countByRunId(String runId);
}
