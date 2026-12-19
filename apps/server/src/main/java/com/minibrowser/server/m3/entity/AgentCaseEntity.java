package com.minibrowser.server.m3.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** agent_case：只读案例模板，GET /cases 的唯一数据来源。 */
@Entity
@Table(name = "agent_case")
public class AgentCaseEntity {
    @Id
    @Column(name = "id", length = 64, nullable = false)
    private String id;
    @Column(name = "code", length = 64, nullable = false)
    private String code;
    @Column(name = "title", length = 120, nullable = false)
    private String title;
    @Column(name = "description", length = 300)
    private String description;
    @Column(name = "start_url", columnDefinition = "TEXT", nullable = false)
    private String startUrl;
    @Column(name = "goal_template", columnDefinition = "TEXT", nullable = false)
    private String goalTemplate;
    @Column(name = "params", length = 4000)
    private String params;
    @Column(name = "icon", length = 32)
    private String icon;
    @Column(name = "sort_order", nullable = false)
    private Integer sortOrder;
    @Column(name = "enabled", nullable = false)
    private Boolean enabled;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getStartUrl() { return startUrl; }
    public void setStartUrl(String startUrl) { this.startUrl = startUrl; }
    public String getGoalTemplate() { return goalTemplate; }
    public void setGoalTemplate(String goalTemplate) { this.goalTemplate = goalTemplate; }
    public String getParams() { return params; }
    public void setParams(String params) { this.params = params; }
    public String getIcon() { return icon; }
    public void setIcon(String icon) { this.icon = icon; }
    public Integer getSortOrder() { return sortOrder; }
    public void setSortOrder(Integer sortOrder) { this.sortOrder = sortOrder; }
    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
