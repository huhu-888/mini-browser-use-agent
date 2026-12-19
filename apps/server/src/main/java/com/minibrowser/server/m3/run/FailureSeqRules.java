package com.minibrowser.server.m3.run;

import com.minibrowser.server.m3.model.RunFailReason;
import com.minibrowser.server.m3.model.RunStatus;

/**
 * failure_seq 归属规则（设计文档 05 / 任务书）：
 * <ul>
 *   <li>MODEL_ERROR / MODEL_THROTTLED / MODEL_OUTPUT_INVALID → 最后一次失败的 agent.action 的 seq（无则 run.finished）</li>
 *   <li>SESSION_LOST → 最后一个 agent.observe 的 seq（无则 run.finished）</li>
 *   <li>REJECTED_TWICE → 第二个 confirm.resolved 的 seq（无则 run.finished）</li>
 *   <li>LOGIN_REQUIRED → 最后一个 run.waiting_config 的 seq（无则 run.finished）</li>
 *   <li>其余（LIMIT_STEPS / LIMIT_TIME / LIMIT_BUDGET / SESSION_EXPIRED / USER_STOP / PROFILE_DELETED / INTERNAL）→ run.finished 自身 seq</li>
 * </ul>
 * 成功终态（SUCCEEDED）failure_seq 为 null。
 */
public final class FailureSeqRules {

    private FailureSeqRules() {
    }

    /**
     * @param reason                  失败原因（成功/停止场景传 null 或对应原因）
     * @param finalStatus             终态状态
     * @param finishedSeq             run.finished 事件自身的 seq
     * @param lastFailedActionSeq     最后一次失败的 agent.action 的 seq（可为 null）
     * @param lastObserveSeq          最后一个 agent.observe 的 seq（可为 null）
     * @param lastWaitingConfigSeq    最后一个 run.waiting_config 的 seq（可为 null）
     * @param lastConfirmResolvedSeq  最后一个（第二个）confirm.resolved 的 seq（可为 null）
     */
    public static Integer seqFor(RunFailReason reason, RunStatus finalStatus, int finishedSeq,
                                 Integer lastFailedActionSeq, Integer lastObserveSeq,
                                 Integer lastWaitingConfigSeq, Integer lastConfirmResolvedSeq) {
        if (finalStatus == RunStatus.SUCCEEDED) return null;
        if (reason == null) return finishedSeq;
        return switch (reason) {
            case MODEL_ERROR, MODEL_THROTTLED, MODEL_OUTPUT_INVALID ->
                    lastFailedActionSeq != null ? lastFailedActionSeq : finishedSeq;
            case SESSION_LOST -> lastObserveSeq != null ? lastObserveSeq : finishedSeq;
            case REJECTED_TWICE -> lastConfirmResolvedSeq != null ? lastConfirmResolvedSeq : finishedSeq;
            case LOGIN_REQUIRED -> lastWaitingConfigSeq != null ? lastWaitingConfigSeq : finishedSeq;
            case LIMIT_STEPS, LIMIT_TIME, LIMIT_BUDGET, SESSION_EXPIRED, USER_STOP, PROFILE_DELETED, INTERNAL ->
                    finishedSeq;
        };
    }

    /** 该原因是否为"终态本身即失败锚点"（failure_seq = run.finished.seq）。 */
    public static boolean anchorsAtFinished(RunFailReason reason) {
        if (reason == null) return true;
        return switch (reason) {
            case MODEL_ERROR, MODEL_THROTTLED, MODEL_OUTPUT_INVALID, SESSION_LOST, REJECTED_TWICE, LOGIN_REQUIRED -> false;
            default -> true;
        };
    }
}
