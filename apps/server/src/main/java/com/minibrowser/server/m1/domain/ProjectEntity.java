package com.minibrowser.server.m1.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * projects 的 JPA 映射，列与 {@code db/schema.sql} 一一对应。
 *
 * <p>主键是 {@code VARCHAR(36)} 的 UUID v4，**不是自增整数**：
 * 自增会让 {@code /projects/1} 能逐个猜出别人的项目。UUID 由应用层
 * {@code UUID.randomUUID().toString()} 生成，不用数据库生成——
 * 因为创建项目时要在**同一个事务**里拿这个 id 去插 project_members，
 * 等数据库回填 id 就要多一次往返，失败了还会留下「有项目没成员」的孤儿行。
 */
@Entity
@Table(name = "projects")
public class ProjectEntity {

    @Id
    @Column(name = "id", length = 36, nullable = false)
    private String id;

    /** 契约 1–100，去首尾空格后非空，由 Service 校验。 */
    @Column(name = "name", length = 100, nullable = false)
    private String name;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected ProjectEntity() {
        // JPA 需要无参构造；业务代码一律走 newProject()，别直接 new
    }

    /** 新建一个还没落库的项目骨架，id 由 Service 生成后 set 进来。 */
    public static ProjectEntity newProject() {
        return new ProjectEntity();
    }

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        this.updatedAt = Instant.now();
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
