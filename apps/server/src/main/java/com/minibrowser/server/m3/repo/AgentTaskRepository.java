package com.minibrowser.server.m3.repo;
import com.minibrowser.server.m3.entity.AgentTaskEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.util.Optional;

public interface AgentTaskRepository extends JpaRepository<AgentTaskEntity, String>, JpaSpecificationExecutor<AgentTaskEntity> {
    Optional<AgentTaskEntity> findByIdAndProjectId(String id, String projectId);
    @Query("""
            select t from AgentTaskEntity t
            left join AgentRunEntity r on r.id = t.currentRunId
            where t.projectId = :projectId
              and (:status is null or r.status = :status)
              and (:keyword is null or lower(t.title) like lower(concat('%', :keyword, '%')))
            order by t.createdAt desc
            """)
    Page<AgentTaskEntity> search(@Param("projectId") String projectId, @Param("status") String status,
                                 @Param("keyword") String keyword, Pageable pageable);
}
