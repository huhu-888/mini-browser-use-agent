package com.minibrowser.server.m3.entity;
import jakarta.persistence.*;
import java.time.Instant;

@Entity @Table(name = "agent_task") @lombok.Getter @lombok.Setter
public class AgentTaskEntity {
    @Id @Column(name = "id", length = 36, nullable = false) private String id;
    @Column(name = "project_id", length = 64, nullable = false) private String projectId;
    @Column(name = "title", length = 200, nullable = false) private String title;
    @Column(name = "goal", columnDefinition = "TEXT", nullable = false) private String goal;
    @Column(name = "start_url", columnDefinition = "TEXT", nullable = false) private String startUrl;
    @Column(name = "case_id", length = 64) private String caseId;
    @Column(name = "profile_id", length = 64) private String profileId;
    @Column(name = "profile_version") private Integer profileVersion;
    @Column(name = "source", length = 16, nullable = false) private String source;
    @Column(name = "current_run_id", length = 36) private String currentRunId;
    @Column(name = "created_by", length = 64) private String createdBy;
    @Column(name = "created_at", nullable = false) private Instant createdAt;
}
