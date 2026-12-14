package com.minibrowser.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m2.storage.RedisStorageRefStore;
import com.minibrowser.server.m2.storage.StorageRefStore;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

/**
 * 钉住 Redis 版 ref 存储的两个"改错了也能跑"的细节：key 前缀与 TTL。
 *
 * <p>为什么必须钉：这两个值改了**不会有任何测试红**，也不会有任何报错——
 * <ul>
 *   <li>前缀写成 {@code ref:} 而不是 {@code m2:ref:} → 功能照旧，但和别人的 key 混在一个命名空间里，
 *       将来谁扫一遍 {@code ref:*} 就会读到别人的一次性凭据；</li>
 *   <li>TTL 少写一个 0（600 → 60）→ 功能照旧，只是 worker 偶尔在忙的时候拿到 410，
 *       而这种"偶尔"最难复现。</li>
 * </ul>
 * 契约 {@code StorageRefResponse.expiresAt} 写的就是 TTL 600s，这里跟着它。
 *
 * <p>用 mock 而不是真 Redis：本机没有可用的 Redis 实例，而这两个断言要的只是
 * "发给 Redis 的命令长什么样"，不是"Redis 怎么执行"。真正的原子性由 Redis 保证，
 * 不在被测范围。
 */
class RedisStorageRefStoreTest {

    private static final String REF = "srf_0123456789abcdef0123456789abcdef";
    private static final Duration TTL = Duration.ofSeconds(600);

    @SuppressWarnings("unchecked")
    private static ValueOperations<String, String> opsOf(StringRedisTemplate template) {
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(ops);
        return ops;
    }

    @Test
    @DisplayName("写入用 m2:ref:<ref> 且带 600s TTL，一次 SET 完成，不留永不过期的 ref")
    @SuppressWarnings("unchecked")
    void putUsesPrefixAndTtl() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = opsOf(template);
        RedisStorageRefStore store = new RedisStorageRefStore(template, new ObjectMapper());

        store.put(REF, new StorageRefStore.Payload("prof_01HABC", 3, 7));

        // 前缀 + TTL 都在这一条命令里：分两步（SET 再 EXPIRE）中间进程被杀会留下永不过期的 ref
        verify(ops).set(eq("m2:ref:" + REF), anyString(), eq(TTL));
    }

    @Test
    @DisplayName("抢占用 m2:ref:<ref>:used 做 SETNX，TTL 同为 600s")
    void claimUsesSetIfAbsent() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = opsOf(template);
        when(ops.setIfAbsent("m2:ref:" + REF + ":used", "1", TTL)).thenReturn(true, false);
        RedisStorageRefStore store = new RedisStorageRefStore(template, new ObjectMapper());

        assertThat(store.claim(REF)).isTrue();
        assertThat(store.claim(REF)).as("第二次必须抢不到——这是一次性的全部意义").isFalse();
        verify(ops, org.mockito.Mockito.times(2))
                .setIfAbsent("m2:ref:" + REF + ":used", "1", TTL);
    }

    @Test
    @DisplayName("内容能原样读回三个字段；内容坏掉或不存在都按过期处理，不抛异常")
    void getRoundTripAndCorrupt() throws Exception {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = opsOf(template);
        ObjectMapper json = new ObjectMapper();
        RedisStorageRefStore store = new RedisStorageRefStore(template, json);

        String good = json.writeValueAsString(new StorageRefStore.Payload("prof_01HABC", 3, 7));
        when(ops.get("m2:ref:" + REF)).thenReturn(good, "{not-json", null);

        StorageRefStore.Payload payload = store.get(REF);
        assertThat(payload.profileId()).isEqualTo("prof_01HABC");
        assertThat(payload.profileVersion()).isEqualTo(3L);
        assertThat(payload.keyVersion()).isEqualTo(7);

        assertThat(store.get(REF)).as("内容坏了等价于过期，让调用方返 410 而不是 500").isNull();
        assertThat(store.get(REF)).isNull();
    }
}
