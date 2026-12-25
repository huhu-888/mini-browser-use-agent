package com.minibrowser.server.m2.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.minibrowser.server.m2.domain.BrowserSessionEntity;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * C2 会话的出入参。字段与 {@code openapi/v0.1.json} 一一对应，改契约要先改这里，
 * 反过来也一样——Java 侧没有生成器（README 里写了 Week1 才补 openapi-generator），
 * 所以这份手写 DTO 是唯一的副本，别在别处再抄第三份。
 *
 * <p>{@code @JsonInclude(NON_NULL)} 是必须的：契约里这些字段是「没传就没有这个字段」，
 * 不是「值为 null」。M6 那边按 {@code 'correlationId' in obj} 判断，多一个 null 就会误判。
 */
public final class SessionDtos {

    private SessionDtos() {
    }

    public record CreateRequest(
            String profileRef,
            String correlationId,
            String purpose,
            Viewport viewport,
            List<String> allowedDomains,
            RecordingOptions recording,
            Integer idleTimeoutSeconds) {

        public record Viewport(Integer width, Integer height) {
        }

        /** mode 一期只支持 KEYFRAMES；VIDEO 是 Week4 的预留，传了要 400。 */
        public record RecordingOptions(Boolean enabled, String mode, Integer fps) {
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SessionResponse(
            String sessionId,
            String projectId,
            String correlationId,
            String status,
            Control control,
            Viewport viewport,
            Recording recording,
            FailReason failReason,
            Long createdAt,
            Long readyAt,
            Long stoppedAt,
            Long lastFrameAt,
            Long lastActiveAt,
            Integer idleTimeoutSeconds) {

        public static SessionResponse from(BrowserSessionEntity e) {
            return from(e, Recording.from(e));
        }

        /**
         * 带录像字段的版本。为什么需要重载而不是让 DTO 自己去查存储：
         * {@code Recording} 里有两个东西不在实体上——{@code manifestUrl}（要签名，得知道 TTL）
         * 和 {@code retentionUntil}（要保留天数，是配置）。DTO 一旦去读配置和存储，
         * 它就不再是"实体的投影"，而成了第二个服务层。
         */
        public static SessionResponse from(BrowserSessionEntity e, Recording recording) {
            return new SessionResponse(
                    e.getId(),
                    e.getProjectId(),
                    e.getCorrelationId(),
                    e.getStatus(),
                    new Control(e.getControlHolder(), e.getControlVersion(), millis(e.getControlChangedAt())),
                    new Viewport(e.getViewportWidth(), e.getViewportHeight()),
                    recording,
                    e.getFailCode() == null ? null : new FailReason(e.getFailCode(), e.getFailMessage()),
                    millis(e.getCreatedAt()),
                    millis(e.getReadyAt()),
                    millis(e.getStoppedAt()),
                    millis(e.getLastFrameAt()),
                    millis(e.getLastActiveAt()),
                    e.getIdleTimeoutSeconds());
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SessionListItem(
            String sessionId,
            String projectId,
            String correlationId,
            String status,
            Control control,
            String currentUrl,
            Long idleSeconds,
            Long createdAt,
            Long lastFrameAt) {

        public static SessionListItem from(BrowserSessionEntity e, Instant now) {
            // idleSeconds 只给管理页显示"将被回收"，不参与任何判断。
            // 判据永远是 lastActiveAt + idleTimeoutSeconds，不是这个派生值。
            Long idle = e.getLastActiveAt() == null
                    ? null
                    : Math.max(0, Duration.between(e.getLastActiveAt(), now).toSeconds());
            return new SessionListItem(
                    e.getId(), e.getProjectId(), e.getCorrelationId(), e.getStatus(),
                    new Control(e.getControlHolder(), e.getControlVersion(), millis(e.getControlChangedAt())),
                    e.getCurrentUrl(), idle, millis(e.getCreatedAt()), millis(e.getLastFrameAt()));
        }
    }

    public record SessionList(List<SessionListItem> items, int page, int size, long total) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Control(String holder, int version, Long changedAt) {
    }

    public record Viewport(int width, int height) {
    }

    /**
     * 录像状态。字段与契约 {@code Recording} 一一对应，包括三个**必填但可空**的坑：
     *
     * <ul>
     *   <li>{@code retentionUntil} 是 {@code required} 且 {@code nullable}——必须**出现**、
     *       值可以是 null。所以它单独标了 {@code ALWAYS}：类上的 NON_NULL 会把它整个抹掉，
     *       而生成器按 required 解析时会报"字段缺失"。</li>
     *   <li>{@code startedAt} 与 {@code readyAt} 在一期**取值相同**：录像从"会话可用"那一刻起录，
     *       时间轴零点就是 readyAt。两个字段都留着，因为契约要的是两个语义，
     *       而 M4 对齐事件 ts 时用的是 startedAt（它不知道 readyAt 是什么）。</li>
     *   <li>{@code mode} 恒为 KEYFRAMES；{@code videoKey} 恒为 null（VIDEO 是 Week4 的预留）。</li>
     * </ul>
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Recording(
            String mode,
            String status,
            String manifestKey,
            Integer frameCount,
            Long startedAt,
            Long durationMs,
            Long readyAt,
            String videoKey,
            String manifestUrl,
            String errorMessage,
            @JsonInclude(JsonInclude.Include.ALWAYS) Long retentionUntil) {

        /**
         * 没有录像能力时不返回这个对象，而不是返回一个 {@code status=DISABLED} 的空壳：
         * 空壳会让 M4 以为"录像功能存在但没开"，两者排查方向完全不同。
         */
        public static Recording from(BrowserSessionEntity e) {
            return of(e, e.getRecordingFrameCount(), null, null, null);
        }

        /**
         * @param liveFrameCount RECORDING 期间的实时帧数。契约对它的要求是"实时递增"，
         *                       而实体上那个数只在 stop 时落一次，所以运行期由调用方传活值
         */
        public static Recording of(BrowserSessionEntity e, Integer liveFrameCount, Instant retentionUntil,
                                    String manifestUrl, String errorMessage) {
            if (!e.isRecordingEnabled()) {
                return null;
            }
            return new Recording(
                    e.getRecordingMode(),
                    e.getRecordingStatus(),
                    e.getRecordingManifestKey(),
                    liveFrameCount,
                    millis(e.getReadyAt()),
                    e.getRecordingDurationMs(),
                    millis(e.getReadyAt()),
                    e.getRecordingVideoKey(),
                    manifestUrl,
                    errorMessage,
                    millis(retentionUntil));
        }
    }

    /**
     * 会话登录态的**密文**。字段名与契约 {@code UpdateStorageRefRequest} 的三个必填项
     * 逐一对应，是为了让调用方（M6）拿到就能原样转发给 C5，中间不用做字段改名。
     *
     * <p>**这里没有明文，也不会有**：{@code PROFILE_KEY_V1} 只注入 browser-worker，
     * server 手里没有密钥，连解密这件事都做不了。所以"导出登录态"这条能力只能在
     * worker 里完成，本类只是把结果搬出来。
     *
     * <p>不做 {@code @JsonInclude(NON_NULL)}：三个字段全是必填，缺一个 C5 就拒收，
     * 静默省略会让调用方以为是"这次没有"而不是"这次坏了"。
     */
    public record StorageStateResponse(String storageStateCipher, int keyVersion, String sha256) {
    }

    public record FailReason(String code, String message) {
    }

    private static Long millis(Instant t) {
        return t == null ? null : t.toEpochMilli();
    }
}
