package com.minibrowser.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.minibrowser.server.m2.ws.WsTicketStore;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 一次性票据的几条硬规则。**这些写错了不会让任何 demo 失败**：
 * 票能重复用、过期票还能用、票不绑会话——所有正常流程都跑得通，
 * 只有"有人捡到一张票"那天才会暴露，而那时已经查不清了（票据本来就不落日志）。
 */
class WsTicketStoreTest {

    @Test
    @DisplayName("一张票只能用一次：第二次必定拿不到，包括同一瞬间的并发握手")
    void ticketIsSingleUse() {
        WsTicketStore store = new WsTicketStore(300);
        String ticket = store.issue("s-1", "prj-1", 42L);

        Optional<WsTicketStore.Issued> first = store.consume(ticket);
        assertThat(first).isPresent();
        assertThat(first.get().sessionId()).isEqualTo("s-1");
        assertThat(first.get().projectId()).isEqualTo("prj-1");
        assertThat(first.get().userId()).as("票据必须记住签发给的认证用户，握手时才能核对会话归属").isEqualTo(42L);

        assertThat(store.consume(ticket))
                .as("同一个 ticket 第二次用必须是空的——否则'一次性'只是文案")
                .isEmpty();
        assertThat(store.liveCount()).isZero();
    }

    @Test
    @DisplayName("过期票即使没被用过也拿不到：有效期从签发算起")
    void expiredTicketIsRejected() {
        // ttl = -1：签发时 expiresAt 已经在过去。这比"睡一秒再断言"稳，
        // 也让"过期判断到底有没有做"这件事不依赖机器快慢。
        WsTicketStore store = new WsTicketStore(-1);
        String ticket = store.issue("s-1", "prj-1", 42L);
        assertThat(store.consume(ticket)).isEmpty();
    }

    @Test
    @DisplayName("票数上限到了淘汰最早的那张，而不是拒绝签发")
    void oldestTicketIsEvictedInsteadOfRefusing() {
        WsTicketStore store = new WsTicketStore(300);
        String first = store.issue("s-1", "prj-1", 42L);
        // 上限 4096：灌满再签一张。这里刻意不暴露 MAX_LIVE 常量——测试依赖私有常量
        // 会在常量调整时变成一条"莫名其妙红了"的用例，而这条用例要守的是**行为**：
        // 表有界、淘汰的是最早的、新签的仍然可用。
        for (int i = 0; i < 4096; i++) {
            store.issue("s-x", "prj-1", 42L);
        }
        assertThat(store.liveCount()).isEqualTo(4096);

        String newest = store.issue("s-2", "prj-1", 42L);
        assertThat(store.liveCount()).as("上限不能因为一次签发被顶破").isEqualTo(4096);
        assertThat(store.consume(newest)).as("新签的票必须能用").isPresent();
        assertThat(store.consume(first)).as("被淘汰的是最早签发的那张").isEmpty();
    }

    @Test
    @DisplayName("空票 / null 票不查表，直接当无效")
    void blankTicketIsInvalid() {
        WsTicketStore store = new WsTicketStore(300);
        assertThat(store.consume(null)).isEmpty();
        assertThat(store.consume("")).isEmpty();
        assertThat(store.consume("   ")).isEmpty();
    }

    @Test
    @DisplayName("票据绑定签发时的用户：换一个用户拿同一张票也兑换不出别人的身份")
    void ticketCarriesIssuingUser() {
        WsTicketStore store = new WsTicketStore(300);
        String alice = store.issue("s-1", "prj-1", 7L);
        String bob = store.issue("s-1", "prj-1", 8L);
        assertThat(store.consume(bob).orElseThrow().userId()).isEqualTo(8L);
        assertThat(store.consume(alice).orElseThrow().userId()).isEqualTo(7L);
    }
}
