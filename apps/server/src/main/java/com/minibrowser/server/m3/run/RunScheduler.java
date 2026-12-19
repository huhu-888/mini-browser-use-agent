package com.minibrowser.server.m3.run;

import com.minibrowser.server.m3.config.M3Properties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * M3 内嵌 FIFO 运行调度器（任务书 T3-01）。
 *
 * <p>容量语义：总计 maxConcurrentRuns + queueCapacity 个名额。reserve() 原子占位（满返回 null，
 * HTTP 层映射 429 queue-full）；submitReserved 在创建 run 的事务 afterCommit 里调用（不会因队满失败）；
 * 事务回滚则 cancelReservation。submit 供非事务场景使用（满抛 QueueFullException）。
 * 空闲并发槽立即异步启动 worker，其余进 FIFO 队列；worker 结束（含异常）先归还并发槽再拉起队首。
 */
@Component
public class RunScheduler {

    private static final Logger log = LoggerFactory.getLogger(RunScheduler.class);

    private final int maxConcurrentRuns;
    private final int queueCapacity;
    private final Consumer runner;
    private final Object lock = new Object();
    private final Deque<String> queue = new ArrayDeque<>();
    private final AtomicInteger activeCount = new AtomicInteger(0);
    private int reservedCount = 0;
    private boolean shuttingDown = false;
    private ExecutorService executor;
    private boolean ownExecutor = false;

    /** 提交后实际执行 run 的回调（生产为 RunExecutor::execute）。 */
    @FunctionalInterface
    public interface Consumer {
        void accept(String runId);
    }

    @Autowired
    public RunScheduler(M3Properties properties, RunExecutor runExecutor) {
        this(properties.getMaxConcurrentRuns(), properties.getQueueCapacity(), runExecutor::execute, null);
    }

    /** 测试/手动构造：maxConcurrentRuns>=1，queueCapacity>=0。 */
    public RunScheduler(int maxConcurrentRuns, int queueCapacity, Consumer runner) {
        this(maxConcurrentRuns, queueCapacity, runner, null);
    }

    public RunScheduler(int maxConcurrentRuns, int queueCapacity, Consumer runner, ExecutorService executor) {
        if (maxConcurrentRuns < 1) throw new IllegalArgumentException("maxConcurrentRuns must be >= 1");
        if (queueCapacity < 0) throw new IllegalArgumentException("queueCapacity must be >= 0");
        this.maxConcurrentRuns = maxConcurrentRuns;
        this.queueCapacity = queueCapacity;
        this.runner = runner;
        if (executor != null) {
            this.executor = executor;
        } else {
            this.executor = createExecutor();
            this.ownExecutor = true;
        }
    }

    private ExecutorService createExecutor() {
        ThreadFactory factory = new ThreadFactory() {
            private final AtomicInteger seq = new AtomicInteger(1);

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "m3-run-worker-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        };
        return Executors.newFixedThreadPool(maxConcurrentRuns, factory);
    }

    @PostConstruct
    public void start() {
        // 构造时已创建 executor；保留钩子给 Spring 初始化顺序
    }

    @PreDestroy
    public void shutdown() {
        synchronized (lock) {
            shuttingDown = true;
            queue.clear();
        }
        if (ownExecutor && executor != null) {
            executor.shutdownNow();
        }
    }

    public int maxConcurrentRuns() {
        return maxConcurrentRuns;
    }

    public int queueCapacity() {
        return queueCapacity;
    }

    /** 当前还在占位的名额（并发运行中 + 排队 + 已 reserve 未提交）。 */
    public int remainingCapacity() {
        synchronized (lock) {
            return Math.max(0, maxConcurrentRuns + queueCapacity - activeCount.get() - queue.size() - reservedCount);
        }
    }

    public int queuedCount() {
        synchronized (lock) {
            return queue.size();
        }
    }

    public int activeCount() {
        return activeCount.get();
    }

    /** 已无运行中 worker、无排队、无待提交占位。 */
    public boolean isIdle() {
        synchronized (lock) {
            return activeCount.get() == 0 && queue.isEmpty() && reservedCount == 0;
        }
    }

    /** 占用一个名额（并发槽或队列位置）。满（或已关闭）返回 null。 */
    public Admission reserve() {
        synchronized (lock) {
            if (shuttingDown) return null;
            int inUse = activeCount.get() + queue.size() + reservedCount;
            if (inUse >= maxConcurrentRuns + queueCapacity) return null;
            reservedCount++;
            return new Admission(this);
        }
    }

    /**
     * 把已 reserve 的名额转成真实提交（run 创建事务 afterCommit 调用）。返回值仅表示已受理；
     * 正常情况恒为 true（不会因队满失败）。
     */
    public boolean submitReserved(String runId, Admission admission) {
        if (runId == null || runId.isBlank()) throw new IllegalArgumentException("runId is required");
        if (admission == null || admission.owner != this) throw new IllegalArgumentException("invalid admission");
        admission.markSubmitted();
        synchronized (lock) {
            reservedCount = Math.max(0, reservedCount - 1);
            if (shuttingDown) return false;
            if (activeCount.get() < maxConcurrentRuns) {
                activeCount.incrementAndGet();
                dispatchLocked(runId);
            } else {
                queue.addLast(runId);
            }
            return true;
        }
    }

    /** 释放未提交的占位（事务回滚/创建失败）。已提交或已取消时幂等忽略。 */
    public void cancelReservation(Admission admission) {
        if (admission == null) return;
        if (admission.releaseIfUnsubmitted()) {
            synchronized (lock) {
                reservedCount = Math.max(0, reservedCount - 1);
            }
        }
    }

    /** 便捷提交：reserve + submitReserved；满抛 QueueFullException。 */
    public boolean submit(String runId) {
        Admission a = reserve();
        if (a == null) {
            throw new QueueFullException(maxConcurrentRuns + queueCapacity, 1);
        }
        return submitReserved(runId, a);
    }

    /** 调用方必须持有 lock。 */
    private void dispatchLocked(String runId) {
        try {
            executor.execute(() -> runWorker(runId));
        } catch (RuntimeException e) {
            activeCount.decrementAndGet();
            if (!shuttingDown) {
                queue.addFirst(runId);
            }
            log.error("m3 scheduler dispatch failed for run {}: {}", runId, e.toString());
        }
    }

    private void runWorker(String runId) {
        try {
            runner.accept(runId);
        } catch (Throwable t) {
            log.error("m3 run worker crashed for run {}: {}", runId, t.toString());
        } finally {
            List<String> next = new ArrayList<>();
            synchronized (lock) {
                activeCount.decrementAndGet();
                if (!shuttingDown) {
                    while (activeCount.get() < maxConcurrentRuns && !queue.isEmpty()) {
                        String id = queue.pollFirst();
                        activeCount.incrementAndGet();
                        next.add(id);
                    }
                    for (String id : next) {
                        dispatchLocked(id);
                    }
                }
            }
        }
    }

    /** reserve() 返回的占位凭证；一次性使用。 */
    public static final class Admission {
        final RunScheduler owner;
        private final AtomicBoolean claimed = new AtomicBoolean(false);
        private final AtomicBoolean submitted = new AtomicBoolean(false);
        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        Admission(RunScheduler owner) {
            this.owner = owner;
        }

        void markSubmitted() {
            if (submitted.get()) throw new IllegalStateException("admission already submitted");
            if (cancelled.get()) throw new IllegalStateException("admission already cancelled");
            if (!claimed.compareAndSet(false, true)) {
                throw new IllegalStateException("admission already used");
            }
            submitted.set(true);
        }

        boolean releaseIfUnsubmitted() {
            if (submitted.get()) return false;
            if (!claimed.compareAndSet(false, true)) return false;
            cancelled.set(true);
            return true;
        }

        public boolean isSubmitted() {
            return submitted.get();
        }

        public boolean isCancelled() {
            return cancelled.get();
        }
    }
}
