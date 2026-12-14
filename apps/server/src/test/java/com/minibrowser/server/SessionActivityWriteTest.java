package com.minibrowser.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.minibrowser.server.m2.domain.BrowserSessionEntity;
import com.minibrowser.server.m2.domain.BrowserSessionRepository;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;

/**
 * 守住「续期是定向 UPDATE」这件事本身——这一条**必须真连库**才有意义。
 *
 * <p>{@link SessionActControlTest} 把仓库 mock 掉了，它能证明"调了 {@code touchActivity}"，
 * 但证明不了"那条 SQL 带了 {@code status='READY'}"。而这次修的就是这半个条件：
 * {@code act} / {@code createSnapshot} 没有 {@code @Transactional}，实体是游离的，
 * 原来那句 {@code repo.save(e)} 是 {@code merge} → **全字段 UPDATE**。
 * 如果 worker 调用那几百毫秒到十几秒里空闲回收已经把 {@code status} 写成 {@code STOPPING}，
 * 全字段 UPDATE 会把它冲回 {@code READY}——浏览器已经关了、{@code stop_reason} 也没了，
 * 库里却留下一条永远不会更新画面的幽灵会话，调用方随后拿到的是 503 或者一条不动的画面。
 *
 * <p>这种 bug 在 mock 测试里永远是绿的，所以这一层不能省。
 */
@DataJpaTest
class SessionActivityWriteTest {

    private static final String SESSION = "s-write";

    @Autowired
    private BrowserSessionRepository repo;

    private void seed(String status, Instant idleSince) {
        BrowserSessionEntity e = BrowserSessionEntity.newSession();
        e.setId(SESSION);
        e.setProjectId("prj-1");
        e.setStatus(status);
        e.setControlHolder("AGENT");
        e.setControlVersion(3);
        e.setViewportWidth(1280);
        e.setViewportHeight(720);
        // recording_mode 在 DDL 里是 NOT NULL，实体是 String 没有默认值，漏了就是约束冲突
        e.setRecordingMode("KEYFRAMES");
        e.setRecordingEnabled(false);
        e.setIdleTimeoutSeconds(600);
        e.setCreatedAt(Instant.now());
        e.setIdleSince(idleSince);
        e.setLastActiveAt(idleSince);
        repo.saveAndFlush(e);
    }

    /**
     * 基准时间要截到毫秒：H2 的 TIMESTAMP 只到微秒，不截的话纳秒那一截在写库时被抹掉，
     * 读回来就跟内存里那个值差 100ns —— 断言会挂在一个跟业务毫无关系的地方。
     */
    private static Instant baseline() {
        return Instant.now().minusSeconds(300).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    }

    @Test
    @DisplayName("READY 会话续期：命中一行，idle_since / last_active_at 都推到当前时间")
    void readySessionIsRenewed() {
        Instant baseline = baseline();
        seed("READY", baseline);

        int updated = repo.touchActivity(SESSION, Instant.now());

        assertThat(updated).isEqualTo(1);
        BrowserSessionEntity fresh = repo.findById(SESSION).orElseThrow();
        assertThat(fresh.getIdleSince()).isAfter(baseline);
        assertThat(fresh.getLastActiveAt()).isAfter(baseline);
    }

    @Test
    @DisplayName("正在回收的会话（STOPPING）续期必须落空，status / idle_since 一个都不能被改回去")
    void stoppingSessionIsNotResurrected() {
        Instant baseline = baseline();
        seed("READY", baseline);
        // 用真实的抢占用例把它推进 STOPPING，而不是再造一个实体——再造实体会把别的列一起冲掉，
        // 测出来的是测试自己的问题（这一点上一次就踩了）
        assertThat(repo.casClaimStop(SESSION, "IDLE_TIMEOUT")).isEqualTo(1);

        int updated = repo.touchActivity(SESSION, Instant.now());

        assertThat(updated).as("状态已经不是 READY，就不该续期").isZero();
        BrowserSessionEntity fresh = repo.findById(SESSION).orElseThrow();
        assertThat(fresh.getStatus())
                .as("这条就是「幽灵会话」的防线：浏览器已经关了，库里不许复活成 READY")
                .isEqualTo("STOPPING");
        assertThat(fresh.getStopReason()).isEqualTo("IDLE_TIMEOUT");
        assertThat(fresh.getIdleSince()).isEqualTo(baseline);
    }

    @Test
    @DisplayName("current_url 也是定向 UPDATE，同样只认 READY")
    void currentUrlUpdateOnlyTouchesReadySession() {
        seed("READY", baseline());

        assertThat(repo.updateCurrentUrl(SESSION, "https://example.com/login")).isEqualTo(1);
        BrowserSessionEntity fresh = repo.findById(SESSION).orElseThrow();
        assertThat(fresh.getCurrentUrl()).isEqualTo("https://example.com/login");
        assertThat(fresh.getStatus()).isEqualTo("READY");

        assertThat(repo.casClaimStop(SESSION, "IDLE_TIMEOUT")).isEqualTo(1);
        assertThat(repo.updateCurrentUrl(SESSION, "https://example.com/other")).isZero();
        assertThat(repo.findById(SESSION).orElseThrow().getCurrentUrl())
                .as("写不进去，地址也不该被改")
                .isEqualTo("https://example.com/login");
    }
}
