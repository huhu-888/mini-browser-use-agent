package com.minibrowser.server.m1.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * project_members 的 JPA 映射，列与 {@code db/schema.sql} 一一对应。
 *
 * <p>这张表是项目隔离的**唯一判据**：校验「这个 user 是不是这个 project 的成员」
 * 只查这里，不查 users / projects。
 *
 * <p>{@code role} 用 String 而不是 enum，与 M2 的处理一致：schema 里就是
 * VARCHAR 且刻意不加 CHECK，值域（OWNER / MEMBER）由 Service 校验。
 * 用 enum 会让 Hibernate 多一层校验，而真正该拦的地方是「谁能改 role」的业务逻辑。
 *
 * <p>唯一键 {@code (user_id, project_id)} 放在 schema.sql 里，不在实体上声明：
 * 重复插入属于 bug，让数据库在第一时间拒绝，而不是靠 Service 先查一次再插
 * （那中间有竞态窗口，两个人同时插入都能通过预检查）。
 */
@Entity
@Table(name = "project_members")
public class ProjectMemberEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id", nullable = false)
    private Long id;

    /** 逻辑引用 users.id，不建物理外键（schema.sql 头部第 3 条）。 */
    @Column(name = "user_id", nullable = false)
    private Long userId;

    /** 逻辑引用 projects.id。 */
    @Column(name = "project_id", length = 36, nullable = false)
    private String projectId;

    /** OWNER / MEMBER，仅用于界面展示，服务端不据此鉴权。 */
    @Column(name = "role", length = 20, nullable = false)
    private String role;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected ProjectMemberEntity() {
        // JPA 需要无参构造；业务代码一律走 newMember()，别直接 new
    }

    /** 新建一条成员关系骨架；创建项目时同一事务插入 OWNER 行。 */
    public static ProjectMemberEntity newMember() {
        return new ProjectMemberEntity();
    }

    @PrePersist
    void onCreate() {
        this.createdAt = Instant.now();
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getProjectId() {
        return projectId;
    }

    public void setProjectId(String projectId) {
        this.projectId = projectId;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
