package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** 验证启动准备让出属主线程，并在会话关闭后回收排队和在途任务。 */
class StartupBackgroundWorkTest {
    @Test void aThrowingDirectTaskSettlesExactlyOnceAndTheNextTaskStillDrains() {
        var work = new StartupBackgroundWork(Runnable::run, () -> {});
        assertThrows(IllegalStateException.class, () -> work.execute(() -> {
            throw new IllegalStateException("同步任务失败");
        }));
        assertEquals("next", work.submit(() -> "next").join());
        work.close();
        assertTrue(work.drain().isDone(), "同步异常不能把待办减成负数");
    }
    @Test void queuedPreparationLeavesTheOwnerFreeAndInstallsBeforeSampling() {
        var queue = new ArrayDeque<Runnable>();
        var events = new ArrayList<String>();
        var work = new StartupBackgroundWork(queue::add, () -> {});
        var result = work.submit(() -> { events.add("read"); return "cache"; })
                .thenCompose(cache -> {
                    events.add("install:" + cache);
                    events.add("sample");
                    return CompletableFuture.completedFuture("index");
                });
        assertFalse(result.isDone());
        events.add("owner-pump");
        queue.remove().run();
        assertEquals("index", result.join());
        assertEquals(java.util.List.of("owner-pump", "read", "install:cache", "sample"), events);
        work.close();
        assertTrue(work.drain().isDone());
    }

    @Test void closeDiscardsQueuedWorkAndItsLateConsumer() {
        var queue = new ArrayDeque<Runnable>();
        var ran = new AtomicBoolean();
        var delivered = new AtomicBoolean();
        var work = new StartupBackgroundWork(queue::add, () -> {});
        var result = work.submit(() -> { ran.set(true); return "old-world"; });
        result.thenAccept(value -> delivered.set(true));
        work.close();
        assertFalse(work.drain().isDone(), "排队任务尚未回收，不能先关闭共享执行器");
        queue.remove().run();
        assertFalse(ran.get());
        assertFalse(delivered.get());
        assertThrows(CompletionException.class, result::join);
        assertTrue(work.drain().isDone());
        assertTrue(work.submit(() -> "new").isCompletedExceptionally());
    }

    @Test void closeWaitsForAnInFlightResultAndDiscardsIt() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var work = new StartupBackgroundWork(executor, () -> {});
            var delivered = new AtomicBoolean();
            var result = work.submit(() -> {
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                return "old-world";
            });
            result.thenAccept(value -> delivered.set(true));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                work.close();
                assertFalse(work.drain().isDone());
            } finally {
                release.countDown();
            }
            work.drain().get(5, TimeUnit.SECONDS);
            assertFalse(delivered.get());
            assertThrows(CompletionException.class, result::join);
        }
    }

    @Test void cancellingAViewDoesNotDrainTheUnderlyingTaskEarly() {
        var queue = new ArrayDeque<Runnable>();
        var work = new StartupBackgroundWork(queue::add, () -> {});
        var result = work.submit(() -> "cache");
        result.cancel(false);
        work.close();
        assertFalse(work.drain().isDone());
        queue.remove().run();
        assertTrue(work.drain().isDone());
    }

    @Test void rejectedSubmissionStillDrains() {
        var work = new StartupBackgroundWork(task -> { throw new RejectedExecutionException("stopped"); }, () -> {});
        assertTrue(work.submit(() -> "unused").isCompletedExceptionally());
        work.close();
        assertTrue(work.drain().isDone());
    }

    @Test void futureContinuationsAreCountedUntilTheirActualExecutionEnds() {
        var queue = new ArrayDeque<Runnable>();
        var work = new StartupBackgroundWork(queue::add, () -> {});
        var result = CompletableFuture.supplyAsync(() -> "compiled", work);
        work.close();
        assertFalse(work.drain().isDone());
        queue.remove().run();
        assertEquals("compiled", result.join());
        assertTrue(work.drain().isDone());
        assertThrows(RejectedExecutionException.class, () -> work.execute(() -> {}));
    }

    @Test void anOldQueuedSessionCannotPublishIntoItsReplacement() {
        var queue = new ArrayDeque<Runnable>();
        var delivered = new ArrayList<String>();
        var old = new StartupBackgroundWork(queue::add, () -> {});
        var oldResult = old.submit(() -> "old").thenAccept(delivered::add);
        old.close();
        var current = new StartupBackgroundWork(queue::add, () -> {});
        var currentResult = current.submit(() -> "current").thenAccept(delivered::add);
        queue.remove().run();
        queue.remove().run();
        assertTrue(oldResult.isCompletedExceptionally());
        currentResult.join();
        assertEquals(java.util.List.of("current"), delivered);
        current.close();
        assertTrue(old.drain().isDone());
        assertTrue(current.drain().isDone());
    }
}
