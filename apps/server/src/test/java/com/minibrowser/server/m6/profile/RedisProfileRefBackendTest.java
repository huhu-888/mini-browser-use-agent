package com.minibrowser.server.m6.profile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.mockito.InOrder;

class RedisProfileRefBackendTest {

    private static final String REF = "srf_0123456789abcdef0123456789abcdef";
    private static final Duration TTL = Duration.ofSeconds(600);

    @SuppressWarnings("unchecked")
    private static ValueOperations<String, String> opsOf(StringRedisTemplate template) {
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(ops);
        return ops;
    }

    @Test
    void redisModeWritesM2CompatibleKeyJsonAndTtl() throws Exception {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(ops);
        RedisProfileRefBackend backend =
                new RedisProfileRefBackend(template, new ObjectMapper(), "redis");

        backend.putRef(REF, "prof_x", 3L, 7, 9999999999999L);

        org.mockito.ArgumentCaptor<String> json = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(ops).set(eq("m2:ref:" + REF), json.capture(), eq(TTL));
        JsonNode payload = new ObjectMapper().readTree(json.getValue());
        assertThat(payload.get("profileId").asText()).isEqualTo("prof_x");
        assertThat(payload.get("profileVersion").asLong()).isEqualTo(3L);
        assertThat(payload.get("keyVersion").asInt()).isEqualTo(7);
        assertThat(payload.size()).isEqualTo(3);
    }

    @Test
    void redisModeChecksBaseAndUsedKeys() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        RedisProfileRefBackend backend =
                new RedisProfileRefBackend(template, new ObjectMapper(), "redis");

        when(template.hasKey("m2:ref:" + REF)).thenReturn(false);
        assertThat(backend.isRefUsable(REF)).isFalse();

        when(template.hasKey("m2:ref:" + REF)).thenReturn(true);
        when(template.hasKey("m2:ref:" + REF + ":used")).thenReturn(false);
        assertThat(backend.isRefUsable(REF)).isTrue();

        when(template.hasKey("m2:ref:" + REF + ":used")).thenReturn(true);
        assertThat(backend.isRefUsable(REF)).isFalse();
    }

    @Test
    void redisModePropagatesFailureInsteadOfFallingBackToMemory() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        when(template.opsForValue()).thenThrow(new IllegalStateException("redis down"));
        RedisProfileRefBackend backend =
                new RedisProfileRefBackend(template, new ObjectMapper(), "redis");

        assertThatThrownBy(() -> backend.putRef(REF, "prof_x", 1L, 1, 1L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("redis down");
    }

    @Test
    void memoryModeIsExplicitAndDoesNotTouchRedis() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        RedisProfileRefBackend backend =
                new RedisProfileRefBackend(template, new ObjectMapper(), "memory");

        backend.putRef(REF, "prof_x", 1L, 1, System.currentTimeMillis() + 600_000L);
        assertThat(backend.isRefUsable(REF)).isTrue();
        backend.markRefUsed(REF);
        assertThat(backend.isRefUsable(REF)).isFalse();
        verifyNoInteractions(template);
    }

    @Test
    void redisRevokeMarksUsedBeforeDeletingPayload() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = opsOf(template);
        RedisProfileRefBackend backend =
                new RedisProfileRefBackend(template, new ObjectMapper(), "redis");

        backend.revokeRef(REF);

        // 先写 :used 让在途 redeem 的 claim 失败，再删 payload 让后续 redeem 410 expired。
        InOrder order = inOrder(ops, template);
        order.verify(ops).set("m2:ref:" + REF + ":used", "1", TTL);
        order.verify(template).delete("m2:ref:" + REF);
    }

    @Test
    void memoryRevokeMakesRefUnusableWithoutTouchingRedis() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        RedisProfileRefBackend backend =
                new RedisProfileRefBackend(template, new ObjectMapper(), "memory");

        backend.putRef(REF, "prof_x", 1L, 1, System.currentTimeMillis() + 600_000L);
        assertThat(backend.isRefUsable(REF)).isTrue();
        backend.revokeRef(REF);
        assertThat(backend.isRefUsable(REF)).isFalse();
        // 对不存在的 ref 再吊销一次是幂等的。
        backend.revokeRef(REF);
        verifyNoInteractions(template);
    }
}
