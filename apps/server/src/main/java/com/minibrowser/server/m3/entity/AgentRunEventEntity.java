package com.minibrowser.server.m3.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** agent_run_event：只追加，同 run 内 (run_id, seq) 唯一。 */
@Entity
@Table(name = "agent_run_event")
public class AgentRunEventEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;
    @Column(name = "run_id", length = 36, nullable = false)
    private String runId;
    @Column(name = "seq", nullable = false)
    private Integer seq;
    @Column(name = "ts_utc_ms", nullable = false)
    private Long tsUtcMs;
    @Column(name = "type", length = 32, nullable = false)
    private String type;
    @Column(name = "actor", length = 16, nullable = false)
    private String actor;
    @Column(name = "step")
    private Integer step;
    @Column(name = "action", length = 4000)
    private String action;
    @Column(name = "status", length = 24)
    private String status;
    @Column(name = "error_code", length = 32)
    private String errorCode;
    @Column(name = "error_message", length = 512)
    private String errorMessage;
    @Column(name = "screenshot_key", length = 512)
    private String screenshotKey;
    @Column(name = "payload", length = 4000)
    private String payload;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getRunId() { return runId; }
    public void setRunId(String runId) { this.runId = runId; }
    public Integer getSeq() { return seq; }
    public void setSeq(Integer seq) { this.seq = seq; }
    public Long getTsUtcMs() { return tsUtcMs; }
    public void setTsUtcMs(Long tsUtcMs) { this.tsUtcMs = tsUtcMs; }
    public String getType() { return type; }
    public void setType(String type) { this.type = type; }
    public String getActor() { return actor; }
    public void setActor(String actor) { this.actor = actor; }
    public Integer getStep() { return step; }
    public void setStep(Integer step) { this.step = step; }
    public String getAction() { return action; }
    public void setAction(String action) { this.action = action; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getErrorCode() { return errorCode; }
    public void setErrorCode(String errorCode) { this.errorCode = errorCode; }
    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
    public String getScreenshotKey() { return screenshotKey; }
    public void setScreenshotKey(String screenshotKey) { this.screenshotKey = screenshotKey; }
    public String getPayload() { return payload; }
    public void setPayload(String payload) { this.payload = payload; }
}
