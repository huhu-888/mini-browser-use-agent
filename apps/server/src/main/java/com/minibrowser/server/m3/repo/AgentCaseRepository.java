package com.minibrowser.server.m3.repo;

import com.minibrowser.server.m3.entity.AgentCaseEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface AgentCaseRepository extends JpaRepository<AgentCaseEntity, String> {
    boolean existsByCode(String code);

    List<AgentCaseEntity> findByEnabledTrueOrderBySortOrderAscCodeAsc();

    Optional<AgentCaseEntity> findByIdAndEnabledTrue(String id);
}
