package com.minibrowser.server.m3.run;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class RunSchedulerRejectionTest {
    @Test
    void invalidSubmissionAndForeignCancellationCannotLoseCapacity() {
        var pool = mock(ExecutorService.class);
        var first = new RunScheduler(1, 0, id -> {}, pool);
        var second = new RunScheduler(1, 0, id -> {}, pool);
        assertThrows(IllegalArgumentException.class, () -> first.submit("  "));
        assertThat(first.isIdle()).isTrue();
        var slot = first.reserve();
        var other = second.reserve();
        assertThrows(IllegalArgumentException.class, () -> second.cancelReservation(slot));
        assertThat(first.remainingCapacity()).isZero();
        assertThat(second.remainingCapacity()).isZero();
        first.cancelReservation(slot);
        first.cancelReservation(slot);
        second.cancelReservation(other);
        assertThat(first.isIdle() && second.isIdle()).isTrue();
    }

    @Test
    void fatalErrorEscapesWorkerAfterReleasingItsSlot() {
        var pool = mock(ExecutorService.class);
        var worker = new AtomicReference<Runnable>();
        doAnswer(call -> { worker.set(call.getArgument(0)); return null; }).when(pool).execute(any());
        var scheduler = new RunScheduler(1, 0, id -> { throw new InternalError(); }, pool);
        scheduler.submit("fatal");
        assertThrows(InternalError.class, () -> worker.get().run());
        assertThat(scheduler.isIdle()).isTrue();
    }

    @Test
    void directRejectionReleasesSlotAndReportsFailureOnce() {
        var pool = mock(ExecutorService.class);
        doThrow(new RejectedExecutionException()).when(pool).execute(any());
        var rejected = new ArrayList<String>();
        var scheduler = new RunScheduler(1, 1, id -> {}, pool, rejected::add);
        assertThat(scheduler.submit("first")).isFalse();
        assertThat(rejected).containsExactly("first");
        assertThat(scheduler.isIdle()).isTrue();
        assertThat(scheduler.remainingCapacity()).isEqualTo(2);
    }

    @Test
    void rejectedQueuedTaskDoesNotStrandFollowingTasks() {
        var pool = mock(ExecutorService.class);
        var first = new AtomicReference<Runnable>();
        var last = new AtomicReference<Runnable>();
        doAnswer(i -> { first.set(i.getArgument(0)); return null; })
                .doThrow(new RejectedExecutionException())
                .doAnswer(i -> { last.set(i.getArgument(0)); return null; }).when(pool).execute(any());
        var rejected = new ArrayList<String>();
        var ran = new ArrayList<String>();
        var scheduler = new RunScheduler(1, 2, ran::add, pool, rejected::add);
        scheduler.submit("a");
        scheduler.submit("b");
        scheduler.submit("c");
        first.get().run();
        last.get().run();
        assertThat(ran).containsExactly("a", "c");
        assertThat(rejected).containsExactly("b");
        assertThat(scheduler.isIdle()).isTrue();
    }

    @Test
    void cancellingOnlyFreesQueuedCapacityOnceAndPreservesFifo() {
        var pool = mock(ExecutorService.class);
        var workers = new java.util.ArrayDeque<Runnable>();
        doAnswer(i -> { workers.add(i.getArgument(0)); return null; }).when(pool).execute(any());
        var registry = new RunRegistry();
        var ran = new ArrayList<String>();
        var queue = new RunScheduler(1, 2, ran::add, pool, id -> { throw new AssertionError(id); }, registry);
        queue.submit("active");
        queue.submit("cancelled");
        queue.submit("next");
        assertThat(queue.reserve()).isNull();
        registry.cancel("cancelled");
        registry.cancel("cancelled");
        registry.cancel("active");
        assertThat(queue.activeCount()).isOne();
        assertThat(queue.remainingCapacity()).isOne();
        assertThat(queue.queuedCount()).isOne();
        assertThat(queue.submit("replacement")).isTrue();
        assertThat(queue.reserve()).isNull();
        while (!workers.isEmpty()) workers.removeFirst().run();
        assertThat(ran).containsExactly("active", "next", "replacement");
        assertThat(queue.isIdle()).isTrue();
        var reserved = queue.reserve();
        registry.cancel("before-submit");
        queue.submitReserved("before-submit", reserved);
        assertThat(queue.isIdle()).isTrue();
        assertThat(workers).isEmpty();
    }

    @Test
    void shutdownReleasesQueuedAndReservedTasks() {
        var rejected = new ArrayList<String>();
        var scheduler = new RunScheduler(1, 2, id -> {}, mock(ExecutorService.class), rejected::add);
        scheduler.submit("running");
        scheduler.submit("waiting");
        var admission = scheduler.reserve();
        scheduler.shutdown();
        assertThat(scheduler.submitReserved("committed", admission)).isFalse();
        assertThat(rejected).containsExactly("waiting", "committed");
        assertThat(scheduler.reserve()).isNull();
    }
}
