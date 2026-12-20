package com.minibrowser.server.m5.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * 工作流运行记录表（schema.sql 的 workflow_run）。
 *
 * <p>一行是「某个模板跑过一次」的留痕。**刻意不存 run 状态**：状态真源在 M3，
 * 这里再存一份就要维护同步，一期不值得。要看状态就带 runId 跳 M3 任务详情。
 *
 * <p>渲染后的 goal / startUrl 原样留痕：模板日后被改了，历史仍然是当时实际跑的字面值。
 */
@Entity
@Table(name = "workflow_run")
public class WorkflowRunEntity {

    /** 内部流水主键，IDENTITY 自增。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id", nullable = false)
    private Long id;

    /** 冗余存一份：运行历史按项目过滤，不 join workflow。 */
    @Column(name = "project_id", length = 64, nullable = false)
    private String projectId;

    /** 逻辑引用 workflow.id，不建物理外键（schema.sql 头部约束）。 */
    @Column(name = "workflow_id", length = 36, nullable = false)
    private String workflowId;

    /** M3 返回的 taskId。 */
    @Column(name = "task_id", length = 36, nullable = false)
    private String taskId;

    /** M3 返回的 runId，追溯 / 跳转的唯一键。 */
    @Column(name = "run_id", length = 36, nullable = false)
    private String runId;

    @Column(name = "rendered_goal", columnDefinition = "TEXT", nullable = false)
    private String renderedGoal;

    @Column(name = "rendered_start_url", columnDefinition = "TEXT", nullable = false)
    private String renderedStartUrl;

    /** 本次实际填的参数值快照 JSON。 */
    @Column(name = "params_snapshot", length = 4000)
    private String paramsSnapshot;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getProjectId() {
        return projectId;
    }

    public void setProjectId(String projectId) {
        this.projectId = projectId;
    }

    public String getWorkflowId() {
        return workflowId;
    }

    public void setWorkflowId(String workflowId) {
        this.workflowId = workflowId;
    }

    public String getTaskId() {
        return taskId;
    }

    public void setTaskId(String taskId) {
        this.taskId = taskId;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getRenderedGoal() {
        return renderedGoal;
    }

    public void setRenderedGoal(String renderedGoal) {
        this.renderedGoal = renderedGoal;
    }

    public String getRenderedStartUrl() {
        return renderedStartUrl;
    }

    public void setRenderedStartUrl(String renderedStartUrl) {
        this.renderedStartUrl = renderedStartUrl;
    }

    public String getParamsSnapshot() {
        return paramsSnapshot;
    }

    public void setParamsSnapshot(String paramsSnapshot) {
        this.paramsSnapshot = paramsSnapshot;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
