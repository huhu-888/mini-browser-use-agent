package com.minibrowser.server.m4.service;

import com.minibrowser.server.contract.model.Recording;
import com.minibrowser.server.contract.model.ReplayStatus;
import com.minibrowser.server.contract.model.RunDetail;
import com.minibrowser.server.contract.model.RunStatus;
import org.springframework.stereotype.Component;

/**
 * ReplayStatus 的唯一判定器。
 *
 * <p>顺序是契约冻结内容，不能被拆成多个分散的 if 或让 M4/M6 各自解释：
 * NO_SESSION → RECORDING → DISABLED → FAILED → EXPIRED → READY。
 * “录制中”看的是 Run 非终态，而不是 Recording.status，避免同一个 Run 在 M4/M6
 * 两个页面出现不同结论。
 */
@Component
public class ReplayStatusResolver {

    public ReplayStatus resolve(RunDetail run, Recording recording, long nowEpochMillis) {
        if (run.getSessionId() == null || run.getSessionId().isBlank()) {
            return ReplayStatus.NO_SESSION;
        }
        if (!isTerminal(run.getStatus())) {
            return ReplayStatus.RECORDING;
        }
        if (recording == null
                || recording.getStatus() == Recording.StatusEnum.DISABLED) {
            return ReplayStatus.DISABLED;
        }
        if (recording.getStatus() == Recording.StatusEnum.FAILED) {
            return ReplayStatus.FAILED;
        }
        Long retentionUntil = recording.getRetentionUntil();
        if (retentionUntil != null && nowEpochMillis > retentionUntil) {
            return ReplayStatus.EXPIRED;
        }
        return ReplayStatus.READY;
    }

    private static boolean isTerminal(RunStatus status) {
        return status == RunStatus.SUCCEEDED
                || status == RunStatus.FAILED
                || status == RunStatus.STOPPED;
    }
}
