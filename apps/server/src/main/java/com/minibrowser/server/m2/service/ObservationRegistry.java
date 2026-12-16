package com.minibrowser.server.m2.service;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 每个会话"最近一次观察"的凭据。契约原话：
 * <blockquote>M2 每会话只保留最近一次（含元素表），旧 ID 直接 409 不执行。
 * act 执行后该 ID 即失效，下一步必须重新观察。</blockquote>
 *
 * <p>所以这里不是缓存，是**状态**：它的存在就是为了让旧 ID 能被判定为旧。
 * 如果做成"能查多少次都行"的缓存，调用方会以为一个 observationId 可以反复用，
 * 直到某天页面变了、act 点到了完全不同的东西——那是最难复盘的一类 bug。
 *
 * <p>**放内存、不放 Redis，是刻意的**：元素表跟着 worker 上那个页面走，worker 重启
 * 或者 server 重启，页面早就不是当初那一帧了。把 observationId 持久化下来，
 * 反而会造出"ID 还有效、但页面已经不是那个页面"的更坏情况。重启即全部失效，这才是对的。
 *
 * <p>一期的内存代价：每条只有一个字符串 + 一个 long，四五个会话封顶，可以忽略。
 */
@Component
public class ObservationRegistry {

    private final Map<String, Latest> latest = new ConcurrentHashMap<>();
    /**
     * 会话级代数：只有全局 {@link #invalidate(String)}（stop/收尾/会话结束）递增。
     * observe 在调 worker 之前取一次代数，put 时用 {@link #putIfEpoch} 比较——如果 stop 的
     * 全局作废发生在"worker 返回"和"put"之间，代数已变，put 被拒，新 observation 不会
     * 落进一个已经结束的会话（关闭"invalidate 之后又 put 进去"的窗口）。
     */
    private final Map<String, Long> epochs = new ConcurrentHashMap<>();

    public record Latest(String observationId, long capturedAtMillis) {
    }

    public void put(String sessionId, String observationId, long capturedAtMillis) {
        latest.put(sessionId, new Latest(observationId, capturedAtMillis));
    }

    /** 当前会话的全局作废代数；从未全局作废过为 0。 */
    public long epoch(String sessionId) {
        return epochs.getOrDefault(sessionId, 0L);
    }

    /**
     * 仅当会话的全局代数仍等于 {@code expectedEpoch} 时写入 latest，返回是否写入。
     * 比较与写入在同一个槽位锁里完成，与 {@link #invalidate(String)} 的"递增 + 移除"
     * 互斥：两者谁先谁后都得到正确结果——要么 put 先（随后被 invalidate 移除），
     * 要么 invalidate 先（代数变了，put 被拒）。
     */
    public boolean putIfEpoch(String sessionId, String observationId, long capturedAtMillis,
                              long expectedEpoch) {
        boolean[] stored = {false};
        epochs.compute(sessionId, (k, cur) -> {
            long current = cur == null ? 0L : cur;
            if (current != expectedEpoch) {
                return cur;
            }
            latest.put(sessionId, new Latest(observationId, capturedAtMillis));
            stored[0] = true;
            return cur;
        });
        return stored[0];
    }

    public Optional<Latest> get(String sessionId) {
        return Optional.ofNullable(latest.get(sessionId));
    }

    /** 会话级作废（停止/收尾）：不管当前是哪一帧，全部清掉，并推进代数阻止在途 observe 回填。 */
    public void invalidate(String sessionId) {
        epochs.merge(sessionId, 1L, Long::sum);
        latest.remove(sessionId);
    }

    /**
     * 条件作废：**仅当当前 latest 的 observationId 与之匹配时才移除**，返回是否由本次调用移除。
     *
     * <p>不能写成无条件 {@code remove(sessionId)}：act 在等 worker 返回的窗口里，可能已经有新的
     * observation 写进注册表（或另一个并发 act 用同一个 observationId 先一步作废）。无条件删除会
     * 把新帧误删，或者让两个 act 都以为自己拿到了执行权、同一观察被双执行。整个"比较 + 删除"在
     * {@link ConcurrentHashMap#computeIfPresent} 的槽位锁里原子完成，只有真正匹配并移除的那一个
     * 调用返回 true；没被移除的调用按 stale-observation 处理。
     */
    public boolean invalidate(String sessionId, String observationId) {
        if (sessionId == null || observationId == null) {
            return false;
        }
        boolean[] removed = {false};
        latest.computeIfPresent(sessionId, (k, cur) -> {
            if (cur.observationId().equals(observationId)) {
                removed[0] = true;
                return null;
            }
            return cur;
        });
        return removed[0];
    }
}
