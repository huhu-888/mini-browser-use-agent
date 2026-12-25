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
 * “录制中”有两个来源：Run 尚未到终态，或者 Run 虽已终态、但 M2 的 Recording
 * 仍处于 RECORDING（收尾写清单前的窗口）。后一种情况如果不判成 RECORDING，
 * 前端会在收到 READY 后停止轮询，而 manifestKey 还没生成，时间轴会永久空着。
 */
@Component
public class ReplayStatusResolver {

    public ReplayStatus resolve(RunDetail run, Recording recording, long nowEpochMillis) {
        if (run.getSessionId() == null || run.getSessionId().isBlank()) {
            return ReplayStatus.NO_SESSION;
        }
        if (!isTerminal(run.getStatus())
                || (recording != null && recording.getStatus() == Recording.StatusEnum.RECORDING)) {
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
