package com.minibrowser.server.m3.entity;
import jakarta.persistence.*;

@Entity @Table(name = "agent_run_event") @lombok.Getter @lombok.Setter
public class AgentRunEventEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) @Column(name = "id") private Long id;
    @Column(name = "run_id", length = 36, nullable = false) private String runId;
    @Column(name = "seq", nullable = false) private Integer seq;
    @Column(name = "ts_utc_ms", nullable = false) private Long tsUtcMs;
    @Column(name = "type", length = 32, nullable = false) private String type;
    @Column(name = "actor", length = 16, nullable = false) private String actor;
    @Column(name = "step") private Integer step;
    @Column(name = "action", length = 4000) private String action;
    @Column(name = "status", length = 24) private String status;
    @Column(name = "error_code", length = 32) private String errorCode;
    @Column(name = "error_message", length = 512) private String errorMessage;
    @Column(name = "screenshot_key", length = 512) private String screenshotKey;
    @Column(name = "payload", length = 4000) private String payload;
}
