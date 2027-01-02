package com.minibrowser.server.m3.entity;
import jakarta.persistence.*;
import java.time.Instant;

@Entity @Table(name = "agent_run_artifact") @lombok.Getter @lombok.Setter
public class AgentRunArtifactEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) @Column(name = "id") private Long id;
    @Column(name = "run_id", length = 36, nullable = false) private String runId;
    @Column(name = "seq", nullable = false) private Integer seq;
    @Column(name = "kind", length = 16, nullable = false) private String kind;
    @Column(name = "step") private Integer step;
    @Column(name = "artifact_key", length = 512, nullable = false) private String artifactKey;
    @Column(name = "file_name", length = 256, nullable = false) private String fileName;
    @Column(name = "mime_type", length = 64, nullable = false) private String mimeType;
    @Column(name = "size_bytes", nullable = false) private Long sizeBytes;
    @Column(name = "width") private Integer width;
    @Column(name = "height") private Integer height;
    @Column(name = "content_path", length = 512, nullable = false) private String contentPath;
    @Column(name = "ts_utc_ms", nullable = false) private Long tsUtcMs;
    @Column(name = "is_evidence", nullable = false) private Boolean isEvidence;
    @Column(name = "retention_until") private Instant retentionUntil;
}
