package com.minibrowser.server.m3.run;
import com.minibrowser.server.m3.config.M3Properties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

// submit 供非事务场景使用（满抛 QueueFullException）。
@Component @lombok.extern.slf4j.Slf4j
public class RunScheduler {
    private final int maxConcurrentRuns, queueCapacity;
    private final Consumer runner;
    private final Consumer rejected;
    private final RunRegistry registry;
    private final Object lock = new Object();
    private final Deque<String> queue = new ArrayDeque<>();
    private final AtomicInteger activeCount = new AtomicInteger(0);
    private int reservedCount = 0;
    private boolean shuttingDown = false;
    private ExecutorService executor;
    private boolean ownExecutor = false;
    @FunctionalInterface public interface Consumer { void accept(String runId); }
    @Autowired public RunScheduler(M3Properties properties, RunExecutor runExecutor, RunRegistry registry) {
        this(properties.getMaxConcurrentRuns(), properties.getQueueCapacity(), runExecutor::execute, null,
                runExecutor::rejectBeforeStart, registry);
    }
    public RunScheduler(int maxConcurrentRuns, int queueCapacity, Consumer runner) {
        this(maxConcurrentRuns, queueCapacity, runner, null);
    }

    public RunScheduler(int maxConcurrentRuns, int queueCapacity, Consumer runner, ExecutorService executor) {
        this(maxConcurrentRuns, queueCapacity, runner, executor, id -> log.warn("m3 dispatch rejected runId={}", id));
    }
    RunScheduler(int maxConcurrentRuns, int queueCapacity, Consumer runner, ExecutorService executor, Consumer rejected) {
        this(maxConcurrentRuns, queueCapacity, runner, executor, rejected, new RunRegistry());
    }
    RunScheduler(int maxConcurrentRuns, int queueCapacity, Consumer runner, ExecutorService executor, Consumer rejected,
                 RunRegistry registry) {
        this.rejected = rejected;
        if (maxConcurrentRuns < 1) throw new IllegalArgumentException("maxConcurrentRuns must be >= 1");
        if (queueCapacity < 0) throw new IllegalArgumentException("queueCapacity must be >= 0");
        this.maxConcurrentRuns = maxConcurrentRuns;
        this.queueCapacity = queueCapacity;
        this.runner = runner;
        this.registry = registry;
        registry.onQueuedCancel(this::removeQueued);
        if (executor != null) { this.executor = executor; } else {
            this.executor = createExecutor();
            this.ownExecutor = true;
        }
    }

    private void removeQueued(String runId) {
        synchronized (lock) { queue.removeFirstOccurrence(runId); }
    }

    private ExecutorService createExecutor() {
        ThreadFactory factory = new ThreadFactory() {
            private final AtomicInteger seq = new AtomicInteger(1);
            @Override public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "m3-run-worker-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        };
        return Executors.newFixedThreadPool(maxConcurrentRuns, factory);
    }
    @PostConstruct public void start() {
        // 构造时已创建 executor；保留钩子给 Spring 初始化顺序
    }
    @PreDestroy public void shutdown() {
        List<String> pending;
        synchronized (lock) {
            shuttingDown = true;
            pending = List.copyOf(queue);
            queue.clear();
        }
        pending.forEach(this::notifyRejected);
        if (ownExecutor && executor != null) executor.shutdownNow();
    }

    public int maxConcurrentRuns() { return maxConcurrentRuns; }
    public int queueCapacity() { return queueCapacity; }
    // 当前还在占位的名额（并发运行中 + 排队 + 已 reserve 未提交）。
    public int remainingCapacity() {
        synchronized (lock) { return Math.max(0, maxConcurrentRuns + queueCapacity - activeCount.get() - queue.size() - reservedCount); }
    }

    public int queuedCount() {
        synchronized (lock) { return queue.size(); }
    }

    public int activeCount() { return activeCount.get(); }
    public boolean isIdle() {
        synchronized (lock) { return activeCount.get() == 0 && queue.isEmpty() && reservedCount == 0; }
    }
    // 占用一个名额（并发槽或队列位置）。
    public Admission reserve() {
        synchronized (lock) {
            if (shuttingDown) return null;
            int inUse = activeCount.get() + queue.size() + reservedCount;
            if (inUse >= maxConcurrentRuns + queueCapacity) return null;
            reservedCount++;
            return new Admission(this);
        }
    }

    private static void requireRunId(String runId) {
        if (runId == null || runId.isBlank()) throw new IllegalArgumentException("runId is required");
    }

    private void requireOwner(Admission admission) {
        if (admission == null || admission.owner != this) throw new IllegalArgumentException("invalid admission");
    }

    // 事务提交后消费预留名额。与取消竞争时，只有成功认领的一方能够归还名额。
    public boolean submitReserved(String runId, Admission admission) {
        requireRunId(runId);
        requireOwner(admission);
        admission.markSubmitted();
        synchronized (lock) {
            reservedCount--;
            // 可发生在创建事务提交与投递之间，已收口的运行无需再次入队。
            if (registry.isCancelled(runId)) return true;
            if (!shuttingDown) {
                if (activeCount.get() >= maxConcurrentRuns) {
                    queue.addLast(runId);
                    return true;
                }
                if (dispatchLocked(runId)) return true;
            }
        }
        notifyRejected(runId);
        return false;
    }
    // 释放未提交的占位（事务回滚/创建失败）。
    public void cancelReservation(Admission admission) {
        if (admission == null) return;
        requireOwner(admission);
        if (admission.releaseIfUnsubmitted()) {
            synchronized (lock) { reservedCount--; }
        }
    }

    public boolean submit(String runId) {
        // 直接提交没有事务回滚回调，参数必须在占用名额前校验。
        requireRunId(runId);
        Admission a = reserve();
        if (a == null) throw new QueueFullException(maxConcurrentRuns + queueCapacity, 1);
        return submitReserved(runId, a);
    }
    // 调用方必须持有 lock。
    private boolean dispatchLocked(String runId) {
        activeCount.incrementAndGet();
        try {
            executor.execute(() -> runWorker(runId));
            return true;
        } catch (RuntimeException e) {
            activeCount.decrementAndGet();
            log.error("m3 scheduler dispatch failed runId={} type={}", runId, e.getClass().getSimpleName());
            return false;
        }
    }
    // 数据库操作不能阻塞队列锁，也不能让单个失败阻止其他待执行任务收尾。
    private void notifyRejected(String id) {
        try { rejected.accept(id); } catch (RuntimeException ex) {
            log.error("m3 failed to close rejected run {}", id, ex);
        }
    }

    private void runWorker(String runId) {
        try {
            runner.accept(runId);
        } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
            throw fatal;
        } catch (Throwable error) {
            log.error("m3 run worker crashed runId={} type={}", runId, error.getClass().getSimpleName());
        } finally {
            List<String> failed = new ArrayList<>();
            synchronized (lock) {
                activeCount.decrementAndGet();
                while (!shuttingDown && activeCount.get() < maxConcurrentRuns && !queue.isEmpty()) {
                    String id = queue.removeFirst();
                    if (!dispatchLocked(id)) failed.add(id);
                }
            }
            failed.forEach(this::notifyRejected);
        }
    }
    public static final class Admission {
        final RunScheduler owner;
        private final AtomicBoolean claimed = new AtomicBoolean(false);
        private final AtomicBoolean submitted = new AtomicBoolean(false);
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        Admission(RunScheduler owner) { this.owner = owner; }
        void markSubmitted() {
            if (submitted.get()) throw new IllegalStateException("admission already submitted");
            if (cancelled.get()) throw new IllegalStateException("admission already cancelled");
            if (!claimed.compareAndSet(false, true)) throw new IllegalStateException("admission already used");
            submitted.set(true);
        }
        boolean releaseIfUnsubmitted() {
            if (submitted.get()) return false;
            if (!claimed.compareAndSet(false, true)) return false;
            cancelled.set(true);
            return true;
        }
        public boolean isSubmitted() { return submitted.get(); }
        public boolean isCancelled() { return cancelled.get(); }
    }
}
