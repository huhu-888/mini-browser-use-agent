package com.minibrowser.server.m3.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;

/** agent_run：字段与 RunDetail 对齐（sessionStatus 现查）。version 是 JPA 乐观锁，control_version 是接口 CAS 版本。 */
@Entity
@Table(name = "agent_run")
public class AgentRunEntity {
    @Id
    @Column(name = "id", length = 36, nullable = false)
    private String id;
    @Column(name = "task_id", length = 36, nullable = false)
    private String taskId;
    @Column(name = "project_id", length = 64, nullable = false)
    private String projectId;
    @Column(name = "status", length = 24, nullable = false)
    private String status;
    @Column(name = "session_id", length = 36)
    private String sessionId;
    @Column(name = "control_version", nullable = false)
    private Integer controlVersion;
    @Column(name = "reject_count", nullable = false)
    private Integer rejectCount;
    @Version
    @Column(name = "version", nullable = false)
    private Long version;
    @Column(name = "steps_used", nullable = false)
    private Integer stepsUsed;
    @Column(name = "max_steps", nullable = false)
    private Integer maxSteps;
    @Column(name = "budget_tokens", nullable = false)
    private Integer budgetTokens;
    @Column(name = "tokens_used", nullable = false)
    private Integer tokensUsed;
    @Column(name = "input_tokens", nullable = false)
    private Integer inputTokens;
    @Column(name = "cached_tokens", nullable = false)
    private Integer cachedTokens;
    @Column(name = "output_tokens", nullable = false)
    private Integer outputTokens;
    @Column(name = "duration_ms")
    private Integer durationMs;
    @Column(name = "result", length = 4000)
    private String result;
    @Column(name = "result_truncated", nullable = false)
    private Boolean resultTruncated;
    @Column(name = "result_summary", length = 512)
    private String resultSummary;
    @Column(name = "error_code", length = 32)
    private String errorCode;
    @Column(name = "error_message", length = 512)
    private String errorMessage;
    @Column(name = "failure_seq")
    private Integer failureSeq;
    @Column(name = "resume_action", length = 16)
    private String resumeAction;
    @Column(name = "stop_reason", length = 16)
    private String stopReason;
    @Column(name = "started_at")
    private Instant startedAt;
    @Column(name = "deadline_at")
    private Instant deadlineAt;
    @Column(name = "finished_at")
    private Instant finishedAt;
    @Column(name = "evidence_retention_until")
    private Instant evidenceRetentionUntil;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getTaskId() { return taskId; }
    public void setTaskId(String taskId) { this.taskId = taskId; }
    public String getProjectId() { return projectId; }
    public void setProjectId(String projectId) { this.projectId = projectId; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getSessionId() { return sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }
    public Integer getControlVersion() { return controlVersion; }
    public void setControlVersion(Integer controlVersion) { this.controlVersion = controlVersion; }
    public Integer getRejectCount() { return rejectCount; }
    public void setRejectCount(Integer rejectCount) { this.rejectCount = rejectCount; }
    public Long getVersion() { return version; }
    public void setVersion(Long version) { this.version = version; }
    public Integer getStepsUsed() { return stepsUsed; }
    public void setStepsUsed(Integer stepsUsed) { this.stepsUsed = stepsUsed; }
    public Integer getMaxSteps() { return maxSteps; }
    public void setMaxSteps(Integer maxSteps) { this.maxSteps = maxSteps; }
    public Integer getBudgetTokens() { return budgetTokens; }
    public void setBudgetTokens(Integer budgetTokens) { this.budgetTokens = budgetTokens; }
    public Integer getTokensUsed() { return tokensUsed; }
    public void setTokensUsed(Integer tokensUsed) { this.tokensUsed = tokensUsed; }
    public Integer getInputTokens() { return inputTokens; }
    public void setInputTokens(Integer inputTokens) { this.inputTokens = inputTokens; }
    public Integer getCachedTokens() { return cachedTokens; }
    public void setCachedTokens(Integer cachedTokens) { this.cachedTokens = cachedTokens; }
    public Integer getOutputTokens() { return outputTokens; }
    public void setOutputTokens(Integer outputTokens) { this.outputTokens = outputTokens; }
    public Integer getDurationMs() { return durationMs; }
    public void setDurationMs(Integer durationMs) { this.durationMs = durationMs; }
    public String getResult() { return result; }
    public void setResult(String result) { this.result = result; }
    public Boolean getResultTruncated() { return resultTruncated; }
    public void setResultTruncated(Boolean resultTruncated) { this.resultTruncated = resultTruncated; }
    public String getResultSummary() { return resultSummary; }
    public void setResultSummary(String resultSummary) { this.resultSummary = resultSummary; }
    public String getErrorCode() { return errorCode; }
    public void setErrorCode(String errorCode) { this.errorCode = errorCode; }
    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
    public Integer getFailureSeq() { return failureSeq; }
    public void setFailureSeq(Integer failureSeq) { this.failureSeq = failureSeq; }
    public String getResumeAction() { return resumeAction; }
    public void setResumeAction(String resumeAction) { this.resumeAction = resumeAction; }
    public String getStopReason() { return stopReason; }
    public void setStopReason(String stopReason) { this.stopReason = stopReason; }
    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant startedAt) { this.startedAt = startedAt; }
    public Instant getDeadlineAt() { return deadlineAt; }
    public void setDeadlineAt(Instant deadlineAt) { this.deadlineAt = deadlineAt; }
    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant finishedAt) { this.finishedAt = finishedAt; }
    public Instant getEvidenceRetentionUntil() { return evidenceRetentionUntil; }
    public void setEvidenceRetentionUntil(Instant evidenceRetentionUntil) { this.evidenceRetentionUntil = evidenceRetentionUntil; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
