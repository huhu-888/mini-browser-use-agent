package com.minibrowser.server.m3.entity;
import jakarta.persistence.*;
import java.time.Instant;

// version 是 JPA 乐观锁，control_version 是接口 CAS 版本。
@Entity @Table(name = "agent_run") @lombok.Getter @lombok.Setter
public class AgentRunEntity {
    @Id @Column(name = "id", length = 36, nullable = false) private String id;
    @Column(name = "task_id", length = 36, nullable = false) private String taskId;
    @Column(name = "project_id", length = 64, nullable = false) private String projectId;
    @Column(name = "status", length = 24, nullable = false) private String status;
    @Column(name = "session_id", length = 36) private String sessionId;
    @Column(name = "control_version", nullable = false) private Integer controlVersion;
    @Column(name = "reject_count", nullable = false) private Integer rejectCount;
    @Version @Column(name = "version", nullable = false) private Long version;
    @Column(name = "steps_used", nullable = false) private Integer stepsUsed;
    @Column(name = "max_steps", nullable = false) private Integer maxSteps;
    @Column(name = "budget_tokens", nullable = false) private Integer budgetTokens;
    @Column(name = "tokens_used", nullable = false) private Integer tokensUsed;
    @Column(name = "input_tokens", nullable = false) private Integer inputTokens;
    @Column(name = "cached_tokens", nullable = false) private Integer cachedTokens;
    @Column(name = "output_tokens", nullable = false) private Integer outputTokens;
    @Column(name = "duration_ms") private Integer durationMs;
    @Column(name = "result", length = 4000) private String result;
    @Column(name = "result_truncated", nullable = false) private Boolean resultTruncated;
    @Column(name = "result_summary", length = 512) private String resultSummary;
    @Column(name = "error_code", length = 32) private String errorCode;
    @Column(name = "error_message", length = 512) private String errorMessage;
    @Column(name = "failure_seq") private Integer failureSeq;
    @Column(name = "resume_action", length = 16) private String resumeAction;
    @Column(name = "stop_reason", length = 16) private String stopReason;
    @Column(name = "started_at") private Instant startedAt;
    @Column(name = "deadline_at") private Instant deadlineAt;
    @Column(name = "finished_at") private Instant finishedAt;
    @Column(name = "evidence_retention_until") private Instant evidenceRetentionUntil;
    @Column(name = "created_at", nullable = false) private Instant createdAt;
}
