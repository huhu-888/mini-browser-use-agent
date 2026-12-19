package com.minibrowser.server.m3.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** agent_task：任务容器；状态取自 current_run，不冗余。 */
@Entity
@Table(name = "agent_task")
public class AgentTaskEntity {
    @Id
    @Column(name = "id", length = 36, nullable = false)
    private String id;
    @Column(name = "project_id", length = 64, nullable = false)
    private String projectId;
    @Column(name = "title", length = 200, nullable = false)
    private String title;
    @Column(name = "goal", columnDefinition = "TEXT", nullable = false)
    private String goal;
    @Column(name = "start_url", columnDefinition = "TEXT", nullable = false)
    private String startUrl;
    @Column(name = "case_id", length = 64)
    private String caseId;
    @Column(name = "profile_id", length = 64)
    private String profileId;
    @Column(name = "profile_version")
    private Integer profileVersion;
    @Column(name = "source", length = 16, nullable = false)
    private String source;
    @Column(name = "current_run_id", length = 36)
    private String currentRunId;
    @Column(name = "created_by", length = 64)
    private String createdBy;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getProjectId() { return projectId; }
    public void setProjectId(String projectId) { this.projectId = projectId; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getGoal() { return goal; }
    public void setGoal(String goal) { this.goal = goal; }
    public String getStartUrl() { return startUrl; }
    public void setStartUrl(String startUrl) { this.startUrl = startUrl; }
    public String getCaseId() { return caseId; }
    public void setCaseId(String caseId) { this.caseId = caseId; }
    public String getProfileId() { return profileId; }
    public void setProfileId(String profileId) { this.profileId = profileId; }
    public Integer getProfileVersion() { return profileVersion; }
    public void setProfileVersion(Integer profileVersion) { this.profileVersion = profileVersion; }
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
    public String getCurrentRunId() { return currentRunId; }
    public void setCurrentRunId(String currentRunId) { this.currentRunId = currentRunId; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
