package com.minibrowser.server.m3.run;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 运行中 run 的内存信号表：唤醒（确认放行/接管/交还/驳回后的继续）、取消（停止）、
 * 安全点登记（park：循环确认已停在非 RUNNING 的等待状态，供 ControlService 的 takeover 握手与
 * stop 的 asyncPending 判定）。
 *
 * <p>线程模型：每个 run 一个 {@link RunHandle}；所有状态由 handle 内同一把 ReentrantLock 保护。
 * 未注册的 run 调用 {@link #wake(String)}/{@link #cancel(String)} 是安全的：取消会记入 pendingCancels，
 * 在随后 {@link #register(String)} 时立刻生效，避免 stop 与 worker 启动的竞态。
 */
@Component
public class RunRegistry {

    private static final int MAX_PENDING = 4096;

    private final ConcurrentHashMap<String, RunHandle> handles = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> stateLocks = new ConcurrentHashMap<>();
    private final Object pendingLock = new Object();
    private final Map<String, Boolean> pendingCancels = boundedSet();
    private final Map<String, Boolean> pendingWakes = boundedSet();

    /** 交权确认、终态与截图登记共享同一把运行锁。等待安全点期间不持锁。 */
    public Object stateLock(String runId) {
        return stateLocks.computeIfAbsent(runId, k -> new Object());
    }

    private static Map<String, Boolean> boundedSet() {
        return new LinkedHashMap<>(16, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > MAX_PENDING;
            }
        };
    }

    /** 执行循环线程在开始验证/循环之前注册；返回的 handle 用于 park/cancel 查询。 */
    public RunHandle register(String runId) {
        RunHandle fresh = new RunHandle(runId);
        boolean cancelled;
        boolean awakened;
        synchronized (pendingLock) {
            cancelled = pendingCancels.remove(runId) != null;
            awakened = pendingWakes.remove(runId) != null;
        }
        if (cancelled) fresh.cancel();
        if (awakened) fresh.wake();
        RunHandle prev = handles.put(runId, fresh);
        if (prev != null) prev.retire();
        return fresh;
    }

    /** 执行循环线程退出时（finally）调用。 */
    public void unregister(String runId) {
        RunHandle h = handles.remove(runId);
        if (h != null) h.retire();
    }

    /** 线程安全；重置 parked 等待并通知循环重读 DB。未注册无害。 */
    public void wake(String runId) {
        RunHandle h = handles.get(runId);
        if (h != null) {
            h.wake();
        } else {
            synchronized (pendingLock) {
                pendingWakes.put(runId, Boolean.TRUE);
            }
        }
    }

    /** 线程安全；置 cancelled + 唤醒循环（用于 stop）。未注册时记 pending，随后 register 生效。 */
    public void cancel(String runId) {
        RunHandle h = handles.get(runId);
        if (h != null) {
            h.cancel();
        } else {
            synchronized (pendingLock) {
                pendingCancels.put(runId, Boolean.TRUE);
                pendingWakes.put(runId, Boolean.TRUE);
            }
        }
    }

    public boolean isCancelled(String runId) {
        RunHandle h = handles.get(runId);
        if (h != null) return h.isCancelled();
        synchronized (pendingLock) {
            return pendingCancels.containsKey(runId);
        }
    }

    /** 先等待当前浏览器动作和留证结束。成功后调用方必须在 finally 中解除暂停请求。 */
    public boolean reserveTakeover(String runId, long timeoutMs) {
        RunHandle h = handles.get(runId);
        return h != null && h.reserveTakeover(timeoutMs);
    }

    public void releaseTakeover(String runId) {
        RunHandle h = handles.get(runId);
        if (h != null) h.releaseTakeover();
    }

    public boolean isTakeoverPending(String runId) {
        RunHandle h = handles.get(runId);
        return h != null && h.takeoverPending;
    }

    public boolean isParked(String runId) {
        RunHandle h = handles.get(runId);
        return h != null && h.isParked();
    }

    /** 已注册且循环未退出。 */
    public boolean isActive(String runId) {
        RunHandle h = handles.get(runId);
        return h != null && h.isActive();
    }

    /** !isActive：该 run 的执行循环已不再运行（或尚未注册）。 */
    public boolean isIdle(String runId) {
        return !isActive(runId);
    }

    /**
     * 是否"在步内执行中"：已注册、未取消、未退出、且未停在安全点（park）。
     * 停在 WAITING_HUMAN / WAITING_CONFIRM 的 park 等待时返回 false；调用了 cancel 后也返回 false（循环会在下一个检查点静默退出）。
     * stop 的 asyncPending 语义"当前步尚未跑完"优先用本方法；若只想表达"循环线程仍 active"则用 !isIdle(runId)。
     */
    public boolean isBusy(String runId) {
        RunHandle h = handles.get(runId);
        return h != null && h.isBusy();
    }

    /** 确认被驳回时写入的备注（下一个 prompt 用）；wake 之前调用。 */
    public void setConfirmNote(String runId, String note) {
        RunHandle h = handles.get(runId);
        if (h != null) h.setConfirmNote(note);
    }

    /** 取走并清空确认备注；无则 null。 */
    public String consumeConfirmNote(String runId) {
        RunHandle h = handles.get(runId);
        return h == null ? null : h.consumeConfirmNote();
    }

    /** 某个 run 的信号句柄。 */
    public static final class RunHandle {
        private final String runId;
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition wakeCond = lock.newCondition();
        private final Condition parkedCond = lock.newCondition();
        private volatile boolean cancelled;
        private volatile boolean exited;
        private boolean parked;
        private volatile boolean takeoverPending;
        private boolean deciding;
        private boolean discardDecision;
        private int signals;
        private String confirmNote;

        RunHandle(String runId) {
            this.runId = runId;
        }

        public String runId() {
            return runId;
        }

        public boolean isCancelled() {
            return cancelled;
        }

        public boolean isExited() {
            return exited;
        }

        public boolean isActive() {
            return !exited;
        }

        /** 已注册且未退出、未取消、未 park（即正在执行某一步或步间检查）。 */
        public boolean isBusy() {
            lock.lock();
            try {
                return !exited && !cancelled && !parked;
            } finally {
                lock.unlock();
            }
        }

        public void wake() {
            lock.lock();
            try {
                signals++;
                wakeCond.signalAll();
            } finally {
                lock.unlock();
            }
        }

        public void cancel() {
            lock.lock();
            try {
                cancelled = true;
                signals++;
                wakeCond.signalAll();
                parkedCond.signalAll();
            } finally {
                lock.unlock();
            }
        }

        void retire() {
            lock.lock();
            try {
                exited = true;
                parked = false;
                signals++;
                wakeCond.signalAll();
                parkedCond.signalAll();
            } finally {
                lock.unlock();
            }
        }

        /**
         * 停在安全点等待唤醒信号（确认放行/交还/驳回后继续）或取消。
         * 进入时若已有未消费的唤醒信号（wake-before-park），立即消费并返回 true，不登记 parked。
         *
         * @return true 收到信号/已取消；false 超时或线程被中断（调用方应重读 DB 后再判断）
         */
        public boolean park(long timeoutMs) {
            lock.lock();
            try {
                if (cancelled || exited) return true;
                if (signals > 0) {
                    signals--;
                    return true;
                }
                parked = true;
                parkedCond.signalAll();
                long nanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
                boolean signaled = false;
                try {
                    while (!cancelled && !exited && signals == 0 && nanos > 0) {
                        nanos = wakeCond.awaitNanos(nanos);
                    }
                    signaled = cancelled || exited || signals > 0;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (signals > 0) signals--;
                return signaled;
            } finally {
                parked = false;
                parkedCond.signalAll();
                lock.unlock();
            }
        }

        /** 模型调用本身不操作浏览器，交权时作废在途决策，快速交还也不能复用。 */
        boolean beginDecision() {
            lock.lock();
            try {
                if (cancelled || exited || takeoverPending) return false;
                deciding = true;
                discardDecision = false;
                return true;
            } finally {
                lock.unlock();
            }
        }

        boolean endDecision() {
            lock.lock();
            try {
                deciding = false;
                return !cancelled && !exited && !discardDecision;
            } finally {
                lock.unlock();
            }
        }

        private boolean reserveTakeover(long timeoutMs) {
            lock.lock();
            try {
                if (takeoverPending || cancelled || exited) return false;
                takeoverPending = true;
                long nanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
                while (!parked && !deciding && !cancelled && !exited && nanos > 0) {
                    try {
                        nanos = parkedCond.awaitNanos(nanos);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if (cancelled || exited || (!parked && !deciding)) {
                    takeoverPending = false;
                    return false;
                }
                if (deciding) discardDecision = true;
                return true;
            } finally {
                lock.unlock();
            }
        }

        private void releaseTakeover() {
            lock.lock();
            try {
                takeoverPending = false;
                if (parked) {
                    signals++;
                    wakeCond.signalAll();
                }
            } finally {
                lock.unlock();
            }
        }

        public boolean isParked() {
            lock.lock();
            try {
                return parked;
            } finally {
                lock.unlock();
            }
        }

        void setConfirmNote(String note) {
            lock.lock();
            try {
                this.confirmNote = note;
            } finally {
                lock.unlock();
            }
        }

        String consumeConfirmNote() {
            lock.lock();
            try {
                String n = confirmNote;
                confirmNote = null;
                return n;
            } finally {
                lock.unlock();
            }
        }
    }
}
