package com.minibrowser.server.m3.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** agent_run_artifact：createSnapshot 返回的 snap-/obs- 对象清单。 */
@Entity
@Table(name = "agent_run_artifact")
public class AgentRunArtifactEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;
    @Column(name = "run_id", length = 36, nullable = false)
    private String runId;
    @Column(name = "seq", nullable = false)
    private Integer seq;
    @Column(name = "kind", length = 16, nullable = false)
    private String kind;
    @Column(name = "step")
    private Integer step;
    @Column(name = "artifact_key", length = 512, nullable = false)
    private String artifactKey;
    @Column(name = "file_name", length = 256, nullable = false)
    private String fileName;
    @Column(name = "mime_type", length = 64, nullable = false)
    private String mimeType;
    @Column(name = "size_bytes", nullable = false)
    private Long sizeBytes;
    @Column(name = "width")
    private Integer width;
    @Column(name = "height")
    private Integer height;
    @Column(name = "content_path", length = 512, nullable = false)
    private String contentPath;
    @Column(name = "ts_utc_ms", nullable = false)
    private Long tsUtcMs;
    @Column(name = "is_evidence", nullable = false)
    private Boolean isEvidence;
    @Column(name = "retention_until")
    private Instant retentionUntil;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getRunId() { return runId; }
    public void setRunId(String runId) { this.runId = runId; }
    public Integer getSeq() { return seq; }
    public void setSeq(Integer seq) { this.seq = seq; }
    public String getKind() { return kind; }
    public void setKind(String kind) { this.kind = kind; }
    public Integer getStep() { return step; }
    public void setStep(Integer step) { this.step = step; }
    public String getArtifactKey() { return artifactKey; }
    public void setArtifactKey(String artifactKey) { this.artifactKey = artifactKey; }
    public String getFileName() { return fileName; }
    public void setFileName(String fileName) { this.fileName = fileName; }
    public String getMimeType() { return mimeType; }
    public void setMimeType(String mimeType) { this.mimeType = mimeType; }
    public Long getSizeBytes() { return sizeBytes; }
    public void setSizeBytes(Long sizeBytes) { this.sizeBytes = sizeBytes; }
    public Integer getWidth() { return width; }
    public void setWidth(Integer width) { this.width = width; }
    public Integer getHeight() { return height; }
    public void setHeight(Integer height) { this.height = height; }
    public String getContentPath() { return contentPath; }
    public void setContentPath(String contentPath) { this.contentPath = contentPath; }
    public Long getTsUtcMs() { return tsUtcMs; }
    public void setTsUtcMs(Long tsUtcMs) { this.tsUtcMs = tsUtcMs; }
    public Boolean getIsEvidence() { return isEvidence; }
    public void setIsEvidence(Boolean isEvidence) { this.isEvidence = isEvidence; }
    public Instant getRetentionUntil() { return retentionUntil; }
    public void setRetentionUntil(Instant retentionUntil) { this.retentionUntil = retentionUntil; }
}
