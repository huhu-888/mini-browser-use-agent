package com.minibrowser.server.m4.service;

import com.minibrowser.server.contract.model.Recording;
import com.minibrowser.server.contract.model.ReplayStatus;
import com.minibrowser.server.contract.model.RunDetail;
import com.minibrowser.server.contract.model.RunStatus;
import org.springframework.stereotype.Component;

/**
 * ReplayStatus 的唯一判定器，以 C2 {@link Recording} 的真实状态为准。
 *
 * <p>契约（openapi v0.1，components.schemas.ReplayStatus / Recording）：
 * <ul>
 *   <li>NO_SESSION：Run 尚无 sessionId，与 Recording 无关，最先判；</li>
 *   <li>DISABLED：录像未启用——C2 不返回 recording 对象（recording enabled=false），或
 *       Recording.status=DISABLED；</li>
 *   <li>FAILED：Recording 生成失败——Recording.status=FAILED；以及 Run 已结束（终态
 *       SUCCEEDED/FAILED/STOPPED，或准终态 WAITING_CONFIG、不可能再恢复执行）但 C2 仍报
 *       Recording.status=RECORDING 的“已结束却未封口”情形——录像不会再产出，也不可播放，
 *       按明确的不可回放终态 FAILED 返回；Recording.status 缺失（畸形响应）同样绝不判 READY；</li>
 *   <li>EXPIRED：Recording 已过 retentionUntil——只要 recording 给出了 retentionUntil 且 now 晚于它，
 *       C2 就不再签地址/取帧（M2 用 isAfter 语义，now 恰好等于截止时刻仍可读）；</li>
 *   <li>RECORDING：关键帧仍在生成——仅当 Recording.status=RECORDING、未过留存期，且 Run 尚未结束
 *       （CREATED/QUEUED/RUNNING/WAITING_HUMAN/WAITING_CONFIRM，仍可能继续产出）；</li>
 *   <li>READY：Recording 可播放——只有 Recording.status=READY（已封口并写出清单）且未过留存期才成立。
 *       Run 终态不代表录像已封口，Run 非终态也不代表录像不可播（M2 允许运行期封口已有分段）。</li>
 * </ul>
 *
 * <p>判定优先级：NO_SESSION → DISABLED → FAILED → EXPIRED → READY → RECORDING/未封口→FAILED。
 * DISABLED/FAILED 先于过期（失败/停用的录像即使过了留存期也仍报 FAILED/DISABLED）；
 * 过期先于 RECORDING/READY。
 *
 * <p>“录制已结束”的信号是 Run 进入终态或准终态 WAITING_CONFIG（契约：WAITING_CONFIG 不可自恢复，
 * 只能由 M3 置 STOPPED，不会有新帧）。此时 C2 若仍停在 RECORDING，说明 M2 的封口尚未完成
 * （正常路径下 stop 同步 finish，异常窗口由 M2 启动恢复 finish 补齐）；M4 不伪造 READY，
 * 也不再让它无限停留在 RECORDING，而是给出明确的终态 FAILED，待 M2 封口后重查即变为 READY。
 */
@Component
public class ReplayStatusResolver {

    public ReplayStatus resolve(RunDetail run, Recording recording, long nowEpochMillis) {
        if (run.getSessionId() == null || run.getSessionId().isBlank()) {
            return ReplayStatus.NO_SESSION;
        }
        if (recording == null) {
            return ReplayStatus.DISABLED;
        }
        Recording.StatusEnum status = recording.getStatus();
        if (status == Recording.StatusEnum.DISABLED) {
            return ReplayStatus.DISABLED;
        }
        if (status == Recording.StatusEnum.FAILED) {
            return ReplayStatus.FAILED;
        }
        Long retentionUntil = recording.getRetentionUntil();
        if (retentionUntil != null && nowEpochMillis > retentionUntil) {
            // M2 在 retentionUntil 之后对 /recording 与帧接口统一返回 404，即使 C2 内部字段
            // 还停在 RECORDING/READY，对调用方也已经是 EXPIRED。
            return ReplayStatus.EXPIRED;
        }
        if (status == Recording.StatusEnum.READY) {
            return ReplayStatus.READY;
        }
        if (status == Recording.StatusEnum.RECORDING) {
            // Run 已结束（终态或准终态）仍未封口：不可播放，也不再是“录制中”。
            return recordingCannotProgress(run.getStatus())
                    ? ReplayStatus.FAILED
                    : ReplayStatus.RECORDING;
        }
        // status 为 null（或未来新增的未知枚举）时不可回放，绝不落进 READY。
        return ReplayStatus.FAILED;
    }

    /**
     * Run 已经不可能再产出新帧的状态：三个终态，加上契约明确“不可自恢复、只能由 M3 置 STOPPED”的
     * 准终态 WAITING_CONFIG。WAITING_HUMAN / WAITING_CONFIRM 只是暂停，确认或人工接管后可恢复执行，
     * 录像仍可能继续产出，因此不算结束。
     */
    private static boolean recordingCannotProgress(RunStatus status) {
        return status == null
                || status == RunStatus.WAITING_CONFIG
                || status == RunStatus.SUCCEEDED
                || status == RunStatus.FAILED
                || status == RunStatus.STOPPED;
    }
}
