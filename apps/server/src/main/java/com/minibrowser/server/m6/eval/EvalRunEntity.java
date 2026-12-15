package com.minibrowser.server.m6.eval;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * C6 评测批次。
 *
 * <p>一次提交一行；配置快照存在这里，保证以后能复现。
 * `task_ids` 以 JSON 字符串保存（H2/PostgreSQL 都走 VARCHAR，不用 jsonb）。
 */
@Entity
@Table(name = "eval_run")
public class EvalRunEntity {

    @Id
    @Column(name = "id", length = 40, nullable = false)
    private String id;

    @Column(name = "project_id", length = 64, nullable = false)
    private String projectId;

    @Column(name = "taskset_version", length = 64, nullable = false)
    private String tasksetVersion;

    @Column(name = "subset_id", length = 64, nullable = false)
    private String subsetId;

    @Column(name = "model_version", length = 64, nullable = false)
    private String modelVersion;

    @Column(name = "prompt_version", length = 64, nullable = false)
    private String promptVersion;

    @Column(name = "profile_id", length = 64)
    private String profileId;

    @Column(name = "profile_version")
    private Integer profileVersion;

    /** dev / formal。 */
    @Column(name = "mode", length = 8, nullable = false)
    private String mode;

    /** QUEUED / RUNNING / SUCCEEDED / FAILED / CANCELLED。 */
    @Column(name = "status", length = 16, nullable = false)
    private String status = "QUEUED";

    @Column(name = "max_steps")
    private Integer maxSteps;

    @Column(name = "max_budget", precision = 12, scale = 4)
    private BigDecimal maxBudget;

    /** 显式任务列表的 JSON；null 表示空/未传=整个 subset。 */
    @Column(name = "task_ids", length = 4000)
    private String taskIds;

    @Column(name = "total_tasks", nullable = false)
    private int totalTasks;

    @Column(name = "finished_tasks", nullable = false)
    private int finishedTasks;

    @Column(name = "created_by", length = 64)
    private String createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = Instant.now();
        }
        if (status == null) {
            status = "QUEUED";
        }
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getProjectId() {
        return projectId;
    }

    public void setProjectId(String projectId) {
        this.projectId = projectId;
    }

    public String getTasksetVersion() {
        return tasksetVersion;
    }

    public void setTasksetVersion(String tasksetVersion) {
        this.tasksetVersion = tasksetVersion;
    }

    public String getSubsetId() {
        return subsetId;
    }

    public void setSubsetId(String subsetId) {
        this.subsetId = subsetId;
    }

    public String getModelVersion() {
        return modelVersion;
    }

    public void setModelVersion(String modelVersion) {
        this.modelVersion = modelVersion;
    }

    public String getPromptVersion() {
        return promptVersion;
    }

    public void setPromptVersion(String promptVersion) {
        this.promptVersion = promptVersion;
    }

    public String getProfileId() {
        return profileId;
    }

    public void setProfileId(String profileId) {
        this.profileId = profileId;
    }

    public Integer getProfileVersion() {
        return profileVersion;
    }

    public void setProfileVersion(Integer profileVersion) {
        this.profileVersion = profileVersion;
    }

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Integer getMaxSteps() {
        return maxSteps;
    }

    public void setMaxSteps(Integer maxSteps) {
        this.maxSteps = maxSteps;
    }

    public BigDecimal getMaxBudget() {
        return maxBudget;
    }

    public void setMaxBudget(BigDecimal maxBudget) {
        this.maxBudget = maxBudget;
    }

    public String getTaskIds() {
        return taskIds;
    }

    public void setTaskIds(String taskIds) {
        this.taskIds = taskIds;
    }

    public int getTotalTasks() {
        return totalTasks;
    }

    public void setTotalTasks(int totalTasks) {
        this.totalTasks = totalTasks;
    }

    public int getFinishedTasks() {
        return finishedTasks;
    }

    public void setFinishedTasks(int finishedTasks) {
        this.finishedTasks = finishedTasks;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Instant startedAt) {
        this.startedAt = startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Instant finishedAt) {
        this.finishedAt = finishedAt;
    }
}
