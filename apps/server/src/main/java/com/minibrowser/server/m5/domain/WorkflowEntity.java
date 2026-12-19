package com.minibrowser.server.m5.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * 工作流模板表（schema.sql 的 workflow）。
 *
 * <p>一行是一个模板，「怎么跑」的配置全在这里：任务说明模板、起始页模板、参数定义、
 * Profile 引用、默认上限。每次运行产生的历史不在这张表，在 {@link WorkflowRunEntity}。
 *
 * <p>字段与 schema.sql 一一对应，不允许只在实体类加字段——Hibernate 是 validate 模式，
 * 只改实体不改 schema.sql 会在启动时直接报 missing table / missing column。
 */
@Entity
@Table(name = "workflow")
public class WorkflowEntity {

    /** uuid。 */
    @Id
    @Column(name = "id", length = 36, nullable = false)
    private String id;

    /** C1 项目隔离，所有查询都必须带。 */
    @Column(name = "project_id", length = 64, nullable = false)
    private String projectId;

    @Column(name = "name", length = 128, nullable = false)
    private String name;

    @Column(name = "description", length = 512)
    private String description;

    /** 任务说明模板，含 {参数名} 占位符。TEXT：goal 契约上限就 2000，模板只会更长。 */
    @Column(name = "goal_template", columnDefinition = "TEXT", nullable = false)
    private String goalTemplate;

    /** 起始页模板，同样支持占位符。 */
    @Column(name = "start_url_template", columnDefinition = "TEXT", nullable = false)
    private String startUrlTemplate;

    /** 参数定义 JSON：[{name,type,default,required}]，一期参数少，VARCHAR(4000) 够。 */
    @Column(name = "input_params", length = 4000)
    private String inputParams;

    /** C5 Profile 引用（prof_ 前缀），M5 只透传不解析；明文永不出 M6 边界。 */
    @Column(name = "profile_id", length = 64)
    private String profileId;

    /** 与 profileId 成对的版本快照；契约里成对强校验，只存一个每次运行都会 400。 */
    @Column(name = "profile_version")
    private Integer profileVersion;

    @Column(name = "output_format", length = 2000)
    private String outputFormat;

    @Column(name = "max_steps", nullable = false)
    private int maxSteps = 30;

    @Column(name = "deadline_seconds", nullable = false)
    private int deadlineSeconds = 600;

    @Column(name = "budget_tokens", nullable = false)
    private int budgetTokens = 200000;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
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

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getGoalTemplate() {
        return goalTemplate;
    }

    public void setGoalTemplate(String goalTemplate) {
        this.goalTemplate = goalTemplate;
    }

    public String getStartUrlTemplate() {
        return startUrlTemplate;
    }

    public void setStartUrlTemplate(String startUrlTemplate) {
        this.startUrlTemplate = startUrlTemplate;
    }

    public String getInputParams() {
        return inputParams;
    }

    public void setInputParams(String inputParams) {
        this.inputParams = inputParams;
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

    public String getOutputFormat() {
        return outputFormat;
    }

    public void setOutputFormat(String outputFormat) {
        this.outputFormat = outputFormat;
    }

    public int getMaxSteps() {
        return maxSteps;
    }

    public void setMaxSteps(int maxSteps) {
        this.maxSteps = maxSteps;
    }

    public int getDeadlineSeconds() {
        return deadlineSeconds;
    }

    public void setDeadlineSeconds(int deadlineSeconds) {
        this.deadlineSeconds = deadlineSeconds;
    }

    public int getBudgetTokens() {
        return budgetTokens;
    }

    public void setBudgetTokens(int budgetTokens) {
        this.budgetTokens = budgetTokens;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
