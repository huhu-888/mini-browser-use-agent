package com.minibrowser.server.m2.recording;

import com.minibrowser.server.m2.storage.ObjectStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 谁正在录。给采帧泵 {@link RecordingPump} 用的"活列表"，**不是时间轴的真源**。
 *
 * <p>时间轴的真源是对象存储里那批 key 带 offsetMs 的帧（{@link #frames} 就是列目录重建的）。
 * 所以这个登记表丢了也不会丢数据：进程重启之后
 * <ol>
 *   <li>已经落盘的帧一帧不少（key 自解释）；</li>
 *   <li>清单由 {@code RecordingService.finish} 在会话结束时从目录重算，
 *       用的是磁盘上真实存在的东西，而不是"内存里记着写了哪些"；</li>
 *   <li>恢复靠 {@code RecordingService.recover()} 在启动时对 READY 会话重新 {@link #begin}。</li>
 * </ol>
 *
 * <p>把这三件事拆开是有意的：如果帧列表只活在内存里，"重启"就成了一个会静默吃掉录像的事件，
 * 而静默吃数据是最难被发现的一类 bug——它不报错，只是若干天后有人在答辩现场点开录像。
 */
@Component
public class RecordingRegistry {

    private static final Logger log = LoggerFactory.getLogger(RecordingRegistry.class);

    private final ObjectStore store;
    private final Map<String, RecordingRecorder> active = new ConcurrentHashMap<>();

    public RecordingRegistry(ObjectStore store) {
        this.store = store;
    }

    /**
     * 开始录（或重启后接着录）。默认先列一遍目录接上已有帧。
     *
     * <p><b>新建会话不要走这个重载</b>：会话是新的时候前缀下必然没有帧，这次列目录
     * 一次也扫不出东西，但它是一次全目录 {@code readdir}（root 是平铺目录，条目数随
     * 录像天天涨），而 {@code POST /sessions} 会在请求线程上同步等它。用
     * {@link #begin(String, String, Instant, int, boolean)} 传 {@code false} 跳过。
     */
    public RecordingRecorder begin(String projectId, String sessionId, Instant startedAt, int fps) {
        return begin(projectId, sessionId, startedAt, fps, true);
    }

    /**
     * @param resumeFromStore 是否去对象存储里找"这个会话已经存在的帧"。
     *                         只有重启恢复（{@code RecordingService.recover()}）才需要 {@code true}；
     *                         新建会话传 {@code false}。
     *                         <p>2026-12-22：这个参数是为 {@code POST /sessions} 加的。此前新建会话
     *                         也照列一遍目录，看起来"成本可忽略"，实际在 7.4 万条目的平铺目录上
     *                         是秒级开销，叠上当时 {@code list()} 的逐项 stat 直接变成 52 秒。
     */
    public RecordingRecorder begin(String projectId, String sessionId, Instant startedAt, int fps,
                                   boolean resumeFromStore) {
        RecordingRecorder recorder = new RecordingRecorder(sessionId, projectId, startedAt, fps);
        if (resumeFromStore) {
            List<RecordingManifest.Frame> existing = frames(sessionId);
            if (!existing.isEmpty()) {
                long maxOffset = existing.get(existing.size() - 1).offsetMs();
                recorder.restore(existing.size(), maxOffset);
                log.info("M2 会话 {} 续录：已有 {} 帧，最后一帧 offsetMs={}", sessionId, existing.size(), maxOffset);
            }
        }
        active.put(sessionId, recorder);
        return recorder;
    }

    /** 停止接新帧。返回被摘下来的那个（可能为 null，比如进程重启过）。 */
    public RecordingRecorder close(String sessionId) {
        RecordingRecorder recorder = active.remove(sessionId);
        if (recorder != null) {
            recorder.deactivate();
        }
        return recorder;
    }

    public RecordingRecorder get(String sessionId) {
        return active.get(sessionId);
    }

    public Collection<RecordingRecorder> active() {
        return active.values();
    }

    /**
     * 从对象存储重算时间轴：列前缀 → 反解 offsetMs → 排序。
     *
     * <p>不缓存。清单是 30 天里都可能被读的东西，缓存它等于多一份能和对象存储分叉的副本；
     * 而这里的调用频率（一次 stop、每次 /frames 分页、启动恢复）都不值得为它引入失效逻辑。
     */
    public List<RecordingManifest.Frame> frames(String sessionId) {
        List<String> keys;
        try {
            keys = store.list(RecordingKeys.framePrefix(sessionId));
        } catch (RuntimeException e) {
            // 列不出来按 0 帧处理，但要说清楚原因：否则"录像 0 帧"会被当成"没录"，
            // 而真相是存储读不了。
            log.warn("M2 会话 {} 列录像帧失败，按 0 帧继续: {}", sessionId, e.toString());
            return List.of();
        }
        List<RecordingManifest.Frame> frames = new ArrayList<>(keys.size());
        for (String key : keys) {
            OptionalLong offset = RecordingKeys.parseOffset(sessionId, key);
            if (offset.isPresent()) {
                frames.add(new RecordingManifest.Frame(offset.getAsLong(), key));
            }
        }
        frames.sort(Comparator.comparingLong(RecordingManifest.Frame::offsetMs));
        return frames;
    }
}
