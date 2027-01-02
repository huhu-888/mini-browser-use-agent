package com.minibrowser.server.m3.run;
import com.minibrowser.server.m3.support.RunLocks;
import org.springframework.stereotype.Component;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

@Component
public class RunRegistry {
    private static final int MAX_PENDING = 4096;
    private final ConcurrentHashMap<String, RunHandle> handles = new ConcurrentHashMap<>();
    private final RunLocks stateLocks = new RunLocks();
    private volatile java.util.function.Consumer<String> dequeue = id -> {};
    void onQueuedCancel(java.util.function.Consumer<String> listener) { this.dequeue = listener; }
    private final Object pendingLock = new Object();
    private final Map<String, Boolean> pendingCancels = boundedSet();
    private final Map<String, Boolean> pendingWakes = boundedSet();
    // 交权确认、终态与截图登记共享同一把运行锁。
    public Object stateLock(String runId) { return stateLocks.forRun(runId); }
    private static Map<String, Boolean> boundedSet() {
        return new LinkedHashMap<>(16, 0.75f, false) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) { return size() > MAX_PENDING; }
        };
    }
    public RunHandle register(String runId) {
        RunHandle fresh = new RunHandle(runId);
        RunHandle prev;
        synchronized (pendingLock) {
            if (pendingCancels.remove(runId) != null) fresh.cancel();
            if (pendingWakes.remove(runId) != null) fresh.wake();
            prev = handles.put(runId, fresh);
        }
        if (prev != null) prev.retire();
        return fresh;
    }
    public void unregister(String runId) {
        RunHandle h = handles.remove(runId);
        if (h != null) h.retire();
    }
    public void wake(String runId) {
        RunHandle h;
        synchronized (pendingLock) {
            h = handles.get(runId);
            if (h == null) pendingWakes.put(runId, Boolean.TRUE);
        }
        if (h != null) h.wake();
    }
    public void cancel(String runId) {
        RunHandle h;
        synchronized (pendingLock) {
            h = handles.get(runId);
            if (h == null) {
                pendingCancels.put(runId, Boolean.TRUE);
                pendingWakes.put(runId, Boolean.TRUE);
            }
        }
        // 不能持有 pendingLock 再申请调度锁。
        if (h == null) dequeue.accept(runId);
        else h.cancel();
    }

    public boolean isCancelled(String runId) {
        RunHandle h = handles.get(runId);
        if (h != null) return h.isCancelled();
        synchronized (pendingLock) { return pendingCancels.containsKey(runId); }
    }
    // 成功后调用方必须在 finally 中解除暂停请求。
    public boolean reserveTakeover(String runId, long timeoutMs) {
        RunHandle h = handles.get(runId);
        return h != null && h.reserveTakeover(timeoutMs);
    }
    public void releaseTakeover(String runId) {
        RunHandle h = handles.get(runId);
        if (h != null) h.releaseTakeover();
    }

    public boolean isTakeoverPending(String runId) { RunHandle h = handles.get(runId); return h != null && h.takeoverPending; }

    public boolean isParked(String runId) { RunHandle h = handles.get(runId); return h != null && h.isParked(); }
    public boolean isActive(String runId) { RunHandle h = handles.get(runId); return h != null && h.isActive(); }
    // !isActive：该 run 的执行循环已不再运行（或尚未注册）。
    public boolean isIdle(String runId) { return !isActive(runId); }
    // 是否"在步内执行中"：已注册、未取消、未退出、且未停在安全点（park）。
    public boolean isBusy(String runId) { RunHandle h = handles.get(runId); return h != null && h.isBusy(); }
    public void setConfirmNote(String runId, String note) {
        RunHandle h = handles.get(runId);
        if (h != null) h.setConfirmNote(note);
    }
    public String consumeConfirmNote(String runId) { RunHandle h = handles.get(runId); return h == null ? null : h.consumeConfirmNote(); }

    public record Approval(int seq, int version) {}
    public void recordApproval(String runId, int seq, int version) {
        RunHandle handle = handles.get(runId);
        if (handle != null) handle.approval.set(new Approval(seq, version));
    }
    public static final class RunHandle {
        private final String runId;
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition wakeCond = lock.newCondition(), parkedCond = lock.newCondition();
        private volatile boolean cancelled, exited;
        private boolean parked;
        private volatile boolean takeoverPending;
        private boolean deciding, discardDecision;
        private final java.util.concurrent.atomic.AtomicReference<Approval> approval = new java.util.concurrent.atomic.AtomicReference<>();
        Approval consumeApproval() { return approval.getAndSet(null); }
        private int signals;
        private String confirmNote;
        RunHandle(String runId) { this.runId = runId; }
        public String runId() { return runId; }
        public boolean isCancelled() { return cancelled; }
        public boolean isExited() { return exited; }
        public boolean isActive() { return !exited; }
        // 已注册且未退出、未取消、未 park（即正在执行某一步或步间检查）。
        private <T> T locked(java.util.function.Supplier<T> body) {
            lock.lock();
            try { return body.get(); } finally { lock.unlock(); }
        }
        public boolean isBusy() { return locked(() -> !exited && !cancelled && !parked); }
        private void signalWake() { signals++; wakeCond.signalAll(); }
        public void wake() { locked(() -> { signalWake(); return null; }); }
        public void cancel() { terminate(false); }
        void retire() { terminate(true); }
        private void terminate(boolean retiring) {
            lock.lock();
            try {
                if (retiring) { exited = true; parked = false; }
                else cancelled = true;
                signalWake();
                parkedCond.signalAll();
            } finally { lock.unlock(); }
        }
        // 停在安全点等待唤醒信号（确认放行/交还/驳回后继续）或取消。
        public boolean park(long timeoutMs) {
            lock.lock();
            try {
                if (cancelled || exited) return true;
                if (signals > 0) { signals--; return true; }
                parked = true;
                parkedCond.signalAll();
                long nanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
                boolean signaled = false;
                try {
                    while (!cancelled && !exited && signals == 0 && nanos > 0) nanos = wakeCond.awaitNanos(nanos);
                    signaled = cancelled || exited || signals > 0;
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                if (signals > 0) signals--;
                return signaled;
            } finally {
                parked = false;
                parkedCond.signalAll();
                lock.unlock();
            }
        }
        // 模型调用本身不操作浏览器，交权时作废在途决策，快速交还也不能复用。
        boolean beginDecision() {
            lock.lock();
            try {
                if (cancelled || exited || takeoverPending) return false;
                deciding = true;
                discardDecision = false;
                return true;
            } finally { lock.unlock(); }
        }
        boolean decisionActive() { return locked(() -> deciding && !cancelled && !exited && !discardDecision && !takeoverPending); }
        boolean endDecision() { return locked(() -> { deciding = false; return !cancelled && !exited && !discardDecision; }); }
        private boolean reserveTakeover(long timeoutMs) {
            lock.lock();
            try {
                if (takeoverPending || cancelled || exited) return false;
                takeoverPending = true;
                long nanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
                while (!parked && !deciding && !cancelled && !exited && nanos > 0) {
                    try { nanos = parkedCond.awaitNanos(nanos); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if (cancelled || exited || (!parked && !deciding)) { takeoverPending = false; return false; }
                if (deciding) discardDecision = true;
                return true;
            } finally { lock.unlock(); }
        }
        private void releaseTakeover() {
            lock.lock();
            try {
                takeoverPending = false;
                if (parked) signalWake();
            } finally { lock.unlock(); }
        }
        public boolean isParked() { return locked(() -> parked); }
        void setConfirmNote(String note) { locked(() -> confirmNote = note); }
        String consumeConfirmNote() { return locked(() -> { String note = confirmNote; confirmNote = null; return note; }); }
    }
}
