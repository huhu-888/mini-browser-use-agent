package com.minibrowser.server.m2.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * {@link StorageRefStore} 的 Redis 实现。
 *
 * <p>key 前缀 {@code m2:ref:} 是 M2 的命名空间：{@code m2:} 表示归属模块，
 * {@code ref} 表示这类对象。将来 M2 要放别的一次性凭据（比如 ws ticket 若改用 Redis），
 * 在 {@code m2:} 下再开一段即可，不会与别人的 key 撞。
 *
 * <p>内容用 JSON 存而不是塞成 {@code id|v|kv} 这样的分隔串：{@code profileId} 今天一定是
 * {@code ^prof_[A-Za-z0-9_]+$}，但把"字段里不会出现分隔符"当成永久前提，等于给以后埋一个
 * 只在换了 id 生成规则时才炸的错。JSON 多花几十字节，换掉这个风险。
 */
@Component
public class RedisStorageRefStore implements StorageRefStore {

    private static final Logger log = LoggerFactory.getLogger(RedisStorageRefStore.class);

    /** M2 的 Redis 命名空间前缀。 */
    static final String KEY_PREFIX = "m2:ref:";

    /** 已消费标记的后缀。{@code m2:ref:<ref>:used}。 */
    static final String CLAIM_SUFFIX = ":used";

    private static final Duration TTL = Duration.ofSeconds(StorageRefStore.TTL_SECONDS);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public RedisStorageRefStore(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    @Override
    public void put(String ref, Payload payload) {
        try {
            // 一条 SET + TTL，不做 put 再 expire 两步：两步之间进程被杀会留下一个永不过期的
            // ref，而那个 ref 指向的密文是能换出登录态的——这个泄漏不该有。
            redis.opsForValue().set(KEY_PREFIX + ref, json.writeValueAsString(payload), TTL);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // payload 只有三个基本类型，序列化失败说明是代码 bug，不该退化成"写个空对象进去"
            throw new IllegalStateException("storageRef 内容序列化失败: " + ref, e);
        }
    }

    @Override
    public boolean claim(String ref) {
        Boolean won = redis.opsForValue().setIfAbsent(KEY_PREFIX + ref + CLAIM_SUFFIX, "1", TTL);
        boolean ok = Boolean.TRUE.equals(won);
        if (!ok) {
            log.debug("storageRef 重复兑换被拦: {}", ref);
        }
        return ok;
    }

    @Override
    public Payload get(String ref) {
        String raw = redis.opsForValue().get(KEY_PREFIX + ref);
        if (raw == null) {
            return null;
        }
        try {
            return json.readValue(raw, Payload.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // 内容坏了等价于过期：调用方拿到 410 会让 worker 重新请求一条 ref，
            // 而抛异常会变成 500，让 worker 以为是服务挂了去重试整条链路。
            log.warn("storageRef 内容无法解析，按过期处理: {}", ref);
            return null;
        }
    }
}
