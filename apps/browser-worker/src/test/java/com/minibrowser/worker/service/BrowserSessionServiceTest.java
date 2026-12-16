package com.minibrowser.worker.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link BrowserSessionService} 中不依赖 Chromium 的并发/生命周期工具测试（H1）。
 *
 * <p>用普通 ExecutorService + Future 验证 {@code awaitCancellingOnTimeout} 的语义：
 * 超时会真正取消任务（不让它在会话线程上继续跑），排队中尚未执行的任务被取消后永远不会执行，
 * 调用线程被中断时也会取消任务并恢复中断标记。真正的 Playwright 启动/关闭路径不在单测覆盖范围内。
 */
class BrowserSessionServiceTest {

    @Test
    @DisplayName("正常完成：原样返回结果")
    void returnsResultWhenCompleted() throws Exception {
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> future = exec.submit(() -> 42);
            assertThat(BrowserSessionService.awaitCancellingOnTimeout(future, 5, TimeUnit.SECONDS))
                    .isEqualTo(42);
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    @DisplayName("超时：抛 TimeoutException，且正在执行的任务被 cancel(true) 中断")
    void timeoutCancelsRunningTaskAndInterruptsIt() throws Exception {
        ExecutorService exec = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean(false);
        try {
            Future<String> future = exec.submit(() -> {
                started.countDown();
                try {
                    Thread.sleep(30_000);
                    return "completed";
                } catch (InterruptedException e) {
                    interrupted.set(true);
                    return "interrupted";
                }
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() ->
                    BrowserSessionService.awaitCancellingOnTimeout(future, 100, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);

            // mayInterruptIfRunning=true：Future 进入取消态，运行中的任务收到中断
            assertThat(future.isCancelled()).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!interrupted.get() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(interrupted).as("超时后任务应被中断，而不是继续在后台运行").isTrue();
        } finally {
            exec.shutdownNow();
            exec.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("超时：仍在队列中排队的任务被取消，之后轮到了也不会执行")
    void timeoutCancelsQueuedTaskBeforeItRuns() throws Exception {
        ExecutorService exec = Executors.newSingleThreadExecutor();
        CountDownLatch blockerStarted = new CountDownLatch(1);
        AtomicBoolean queuedRan = new AtomicBoolean(false);
        try {
            exec.submit(() -> {
                blockerStarted.countDown();
                try {
                    Thread.sleep(30_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(blockerStarted.await(5, TimeUnit.SECONDS)).isTrue();
            Future<String> queued = exec.submit(() -> {
                queuedRan.set(true);
                return "ran";
            });

            assertThatThrownBy(() ->
                    BrowserSessionService.awaitCancellingOnTimeout(queued, 100, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);
            assertThat(queued.isCancelled()).isTrue();
            assertThatThrownBy(() -> queued.get(2, TimeUnit.SECONDS))
                    .isInstanceOf(CancellationException.class);
        } finally {
            exec.shutdownNow();
            exec.awaitTermination(2, TimeUnit.SECONDS);
        }
        assertThat(queuedRan).as("已取消的排队任务不应在阻塞任务结束后被执行").isFalse();
    }

    @Test
    @DisplayName("任务异常：以 ExecutionException 原样传播 cause")
    void propagatesTaskFailure() throws Exception {
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<String> future = exec.submit(() -> {
                throw new IllegalStateException("boom");
            });
            assertThatThrownBy(() ->
                    BrowserSessionService.awaitCancellingOnTimeout(future, 5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("boom");
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    @DisplayName("等待线程被中断：取消任务、恢复中断标记并抛出 InterruptedException")
    void interruptionCancelsTaskAndRestoresFlag() throws Exception {
        FutureTask<String> never = new FutureTask<>(() -> {
            Thread.sleep(30_000);
            return "done";
        });
        CountDownLatch callerStarted = new CountDownLatch(1);
        AtomicBoolean interruptedFlagKept = new AtomicBoolean(false);
        AtomicReference<Throwable> unexpected = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            callerStarted.countDown();
            try {
                BrowserSessionService.awaitCancellingOnTimeout(never, 30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                // 恢复中断标记的检查要在 catch 内、清除标记前完成
                interruptedFlagKept.set(Thread.currentThread().isInterrupted());
            } catch (Throwable t) {
                unexpected.set(t);
            }
        }, "await-caller");
        try {
            caller.start();
            assertThat(callerStarted.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(100);
            caller.interrupt();
            caller.join(5_000);
            assertThat(caller.isAlive()).isFalse();
            assertThat(unexpected.get()).isNull();
            assertThat(never.isCancelled()).as("等待线程被中断时也应取消底层任务").isTrue();
            assertThat(interruptedFlagKept).as("InterruptedException 抛出前应恢复中断标记").isTrue();
        } finally {
            if (caller.isAlive()) {
                caller.interrupt();
                caller.join(1_000);
            }
        }
    }
}
