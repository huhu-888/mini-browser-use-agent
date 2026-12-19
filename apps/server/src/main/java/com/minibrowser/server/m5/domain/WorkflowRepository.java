package com.minibrowser.server.m5.domain;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/**
 * 工作流模板的数据库访问。方法名即查询，Spring Data 自动实现。
 *
 * <p>所有查询都必须带 projectId：跨项目可见性由 C1 保证，这里不做「先查后判断」，
 * 而是直接把 projectId 放进 where，查不到就是 404，不给越权探测留窗口。
 */
public interface WorkflowRepository extends JpaRepository<WorkflowEntity, String> {

    /** 列表：按项目过滤，创建时间倒序（与 idx_wf_project_created 索引一致）。 */
    Page<WorkflowEntity> findByProjectIdOrderByCreatedAtDesc(String projectId, Pageable pageable);

    /** 详情 / 更新 / 运行前的读取：同项目内按 id 取。 */
    Optional<WorkflowEntity> findByIdAndProjectId(String id, String projectId);
}
