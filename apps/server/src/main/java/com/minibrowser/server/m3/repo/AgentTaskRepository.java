package com.minibrowser.server.m3.repo;

import com.minibrowser.server.m3.entity.AgentTaskEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface AgentTaskRepository extends JpaRepository<AgentTaskEntity, String>, JpaSpecificationExecutor<AgentTaskEntity> {
    Optional<AgentTaskEntity> findByIdAndProjectId(String id, String projectId);

    /**
     * 任务列表：LEFT JOIN 当前 run 取状态；status 过滤作用在 run.status 上。
     * keyword 为空表示不过滤；status 为空表示不过滤。只返回本项目数据。
     */
    @Query("""
            select t from AgentTaskEntity t
            left join AgentRunEntity r on r.id = t.currentRunId
            where t.projectId = :projectId
              and (:status is null or r.status = :status)
              and (:keyword is null or lower(t.title) like lower(concat('%', :keyword, '%')))
            order by t.createdAt desc
            """)
    Page<AgentTaskEntity> search(@Param("projectId") String projectId,
                                 @Param("status") String status,
                                 @Param("keyword") String keyword,
                                 Pageable pageable);
}
