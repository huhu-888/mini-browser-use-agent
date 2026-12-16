package com.minibrowser.server.m6.profile;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 写 M2 redeem 能读的 storageRef。
 *
 * <p>key 前缀和 JSON 字段名与 M2 {@code RedisStorageRefStore} 对齐：
 * {@code m2:ref:<ref>} -> {profileId, profileVersion, keyVersion}，TTL 600s；
 * 兑换标记为 {@code m2:ref:<ref>:used}。C5 不实现兑换，只签发。
 *
 * <p>默认 redis 模式下 Redis 是唯一后端：读写异常直接抛出，不静默退化到进程内 map。
 * 只有显式配置 {@code app.profile.ref-store=memory}（测试/明确的本机模式）才使用内存。
 */
@Component
public class RedisProfileRefBackend implements ProfileRefBackend {

    private static final String REF_PREFIX = "m2:ref:";
    private static final String USED_SUFFIX = ":used";

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final boolean useRedis;
    private final ConcurrentMap<String, MemoryRef> memoryRefs = new ConcurrentHashMap<>();

    public RedisProfileRefBackend(
            StringRedisTemplate redis,
            ObjectMapper mapper,
            @Value("${app.profile.ref-store:redis}") String mode) {
        this.redis = redis;
        this.mapper = mapper;
        this.useRedis = !"memory".equalsIgnoreCase(mode);
    }

    @Override
    public void putRef(String ref, String profileId, long profileVersion, int keyVersion, long expiresAt) {
        if (!useRedis) {
            memoryRefs.put(ref, new MemoryRef(profileId, profileVersion, keyVersion, expiresAt));
            return;
        }
        String json;
        try {
            json = mapper.writeValueAsString(new RefPayload(profileId, profileVersion, keyVersion));
        } catch (Exception e) {
            throw new IllegalStateException("storageRef payload 序列化失败", e);
        }
        redis.opsForValue().set(REF_PREFIX + ref, json, Duration.ofSeconds(TTL_SECONDS));
    }

    @Override
    public boolean isRefUsable(String ref) {
        if (useRedis) {
            Boolean base = redis.hasKey(REF_PREFIX + ref);
            if (!Boolean.TRUE.equals(base)) {
                return false;
            }
            Boolean used = redis.hasKey(REF_PREFIX + ref + USED_SUFFIX);
            return !Boolean.TRUE.equals(used);
        }
        MemoryRef memory = memoryRefs.get(ref);
        if (memory == null) {
            return false;
        }
        if (memory.expiresAt() <= System.currentTimeMillis()) {
            memoryRefs.remove(ref, memory);
            return false;
        }
        return true;
    }

    @Override
    public void markRefUsed(String ref) {
        if (!useRedis) {
            memoryRefs.remove(ref);
            return;
        }
        redis.opsForValue().set(REF_PREFIX + ref + USED_SUFFIX, "1",
                Duration.ofSeconds(TTL_SECONDS));
    }

    @Override
    public void revokeRef(String ref) {
        if (!useRedis) {
            memoryRefs.remove(ref);
            return;
        }
        // 顺序不能反：先落 :used 标记（让已在途的 redeem 在 claim 阶段失败），
        // 再删 payload（让后续 redeem 直接 410 storage-ref-expired）。
        redis.opsForValue().set(REF_PREFIX + ref + USED_SUFFIX, "1",
                Duration.ofSeconds(TTL_SECONDS));
        redis.delete(REF_PREFIX + ref);
    }

    private record MemoryRef(String profileId, long profileVersion, int keyVersion, long expiresAt) {
    }

    /** 与 M2 StorageRefStore.Payload 字段名保持一致。 */
    public record RefPayload(String profileId, long profileVersion, int keyVersion) {
    }
}
