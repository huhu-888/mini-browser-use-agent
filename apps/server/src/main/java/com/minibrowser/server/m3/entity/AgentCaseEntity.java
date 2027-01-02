package com.minibrowser.server.m3.entity;
import jakarta.persistence.*;
import java.time.Instant;

// agent_case：只读案例模板，GET /cases 的唯一数据来源。
@Entity @Table(name = "agent_case") @lombok.Getter @lombok.Setter
public class AgentCaseEntity {
    @Id @Column(name = "id", length = 64, nullable = false) private String id;
    @Column(name = "code", length = 64, nullable = false) private String code;
    @Column(name = "title", length = 120, nullable = false) private String title;
    @Column(name = "description", length = 300) private String description;
    @Column(name = "start_url", columnDefinition = "TEXT", nullable = false) private String startUrl;
    @Column(name = "goal_template", columnDefinition = "TEXT", nullable = false) private String goalTemplate;
    @Column(name = "params", length = 4000) private String params;
    @Column(name = "icon", length = 32) private String icon;
    @Column(name = "sort_order", nullable = false) private Integer sortOrder;
    @Column(name = "enabled", nullable = false) private Boolean enabled;
    @Column(name = "created_at", nullable = false) private Instant createdAt;
}
