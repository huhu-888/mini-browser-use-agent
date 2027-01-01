package com.minibrowser.server.m3.run;
import com.minibrowser.server.m3.model.RunFailReason;
import com.minibrowser.server.m3.model.RunStatus;

public final class FailureSeqRules {
    private FailureSeqRules() {}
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
    public static boolean anchorsAtFinished(RunFailReason reason) {
        if (reason == null) return true;
        return switch (reason) {
            case MODEL_ERROR, MODEL_THROTTLED, MODEL_OUTPUT_INVALID, SESSION_LOST, REJECTED_TWICE, LOGIN_REQUIRED -> false;
            default -> true;
        };
    }
}
