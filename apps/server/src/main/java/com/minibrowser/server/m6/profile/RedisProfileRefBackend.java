package com.minibrowser.server.m6.profile;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 写 M2 redeem 能读的 storageRef；没有 Redis 时保留一份同进程降级副本。
 *
 * <p>key 前缀和 JSON 字段名与 M2 {@code RedisStorageRefStore} 对齐：
 * {@code m2:ref:<ref>} -> {profileId, profileVersion, keyVersion}，TTL 600s；
 * 兑换标记为 {@code m2:ref:<ref>:used}。C5 不实现兑换，只签发。
 */
@Component
public class RedisProfileRefBackend implements ProfileRefBackend {

    private static final Logger log = LoggerFactory.getLogger(RedisProfileRefBackend.class);
    private static final String REF_PREFIX = "m2:ref:";
    private static final String USED_SUFFIX = ":used";

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final boolean useRedis;
    private final ConcurrentMap<String, MemoryRef> memoryRefs = new ConcurrentHashMap<>();
    private final AtomicBoolean warnOnce = new AtomicBoolean(false);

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
        // 总是留一份内存副本：Redis 不可用时测试/本地仍可工作。Redis 正常时它只是兜底。
        memoryRefs.put(ref, new MemoryRef(profileId, profileVersion, keyVersion, expiresAt));
        if (!useRedis) {
            return;
        }
        try {
            String json = mapper.writeValueAsString(new RefPayload(profileId, profileVersion, keyVersion));
            redis.opsForValue().set(REF_PREFIX + ref, json, Duration.ofSeconds(TTL_SECONDS));
        } catch (Exception e) {
            warnOnce(e);
        }
    }

    @Override
    public boolean isRefUsable(String ref) {
        if (useRedis) {
            try {
                Boolean base = redis.hasKey(REF_PREFIX + ref);
                if (Boolean.TRUE.equals(base)) {
                    Boolean used = redis.hasKey(REF_PREFIX + ref + USED_SUFFIX);
                    return !Boolean.TRUE.equals(used);
                }
            } catch (Exception e) {
                warnOnce(e);
            }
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
        memoryRefs.remove(ref);
        if (!useRedis) {
            return;
        }
        try {
            redis.opsForValue().set(REF_PREFIX + ref + USED_SUFFIX, "1",
                    Duration.ofSeconds(TTL_SECONDS));
        } catch (Exception e) {
            warnOnce(e);
        }
    }

    private void warnOnce(Exception e) {
        if (warnOnce.compareAndSet(false, true)) {
            log.warn("storageRef Redis 暂不可用，降级为进程内短期存储: {}", e.getMessage());
        }
    }

    private record MemoryRef(String profileId, long profileVersion, int keyVersion, long expiresAt) {
    }

    /** 与 M2 StorageRefStore.Payload 字段名保持一致。 */
    public record RefPayload(String profileId, long profileVersion, int keyVersion) {
    }
}
