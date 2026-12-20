package com.minibrowser.server.m5.domain;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 工作流运行记录的数据库访问。
 *
 * <p>查询一律同时带 workflowId 与 projectId：只用 workflowId 会让「知道别人 id 就能翻别人历史」
 * 成为可能，而 M5 的运行历史不在 C1 的项目成员校验范围之外。
 */
public interface WorkflowRunRepository extends JpaRepository<WorkflowRunEntity, Long> {

    /** 运行历史：按模板 + 项目过滤，发起时间倒序（与 idx_wfr_workflow_created 一致）。 */
    Page<WorkflowRunEntity> findByWorkflowIdAndProjectIdOrderByCreatedAtDesc(
            String workflowId, String projectId, Pageable pageable);
}
