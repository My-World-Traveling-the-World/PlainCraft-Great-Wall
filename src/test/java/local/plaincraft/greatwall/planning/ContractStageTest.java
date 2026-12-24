package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import local.plaincraft.greatwall.model.WallTypes.JobProgress;
import local.plaincraft.greatwall.model.WallTypes.Priority;
import local.plaincraft.greatwall.model.WallTypes.SegmentPlan;
import org.junit.jupiter.api.Test;

/** 用确定的阻塞点检查 CPU 队列，避免把主机快慢当成正确性条件。 */
class ContractStageTest {
    @Test void queuedPromotionIsRespectedWhileThePumpRemainsAvailable() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var order = new ArrayList<Long>();
        try (var run = new Run(release)) {
            var first = run.submit(0, Priority.BACKGROUND, () -> {
                assertTrue(Thread.currentThread().getName().startsWith(ContractStage.THREAD_PREFIX));
                entered.countDown();
                await(release);
                return null;
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var earlier = run.submit(1, Priority.PLAYER_PREFETCH, () -> { order.add(1L); return null; });
            var promoted = run.submit(2, Priority.BACKGROUND, () -> { order.add(2L); return null; });
            run.onPump(() -> run.stage.promote(2, Priority.PLAYER));
            assertEquals(2L, run.state.get("contract-queued"));
            assertFalse(earlier.isDone());
            assertFalse(promoted.isDone());
            release.countDown();
            CompletableFuture.allOf(first, earlier, promoted).get(5, TimeUnit.SECONDS);
            assertEquals(List.of(2L, 1L), order);
            assertEquals(3L, run.state.get("contract-completed"));
            assertTrue(run.progress.isEmpty());
        }
    }

    @Test void oneFailedContractPreservesItsCauseAndTheNextTaskStillRuns() throws Exception {
        var expected = new IllegalStateException("单段高度求解失败");
        try (var run = new Run(new CountDownLatch(0))) {
            var failed = run.submit(0, Priority.PLAYER, () -> { throw expected; });
            assertSame(expected, assertThrows(ExecutionException.class,
                    () -> failed.get(5, TimeUnit.SECONDS)).getCause());
            assertNull(run.submit(1, Priority.PLAYER, () -> null).get(5, TimeUnit.SECONDS));
            assertEquals(List.of(expected), run.failures);
            assertEquals(1L, run.state.get("contract-failures"));
            assertEquals(1L, run.state.get("contract-completed"));
        }
    }

    @Test void aCancelledQueuedContractDoesNotComputeOrDelayTheNextOne() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var computed = new AtomicInteger();
        try (var run = new Run(release)) {
            var first = run.submit(0, Priority.PLAYER, () -> {
                entered.countDown();
                await(release);
                return null;
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var cancelled = run.submit(1, Priority.PLAYER, () -> { computed.incrementAndGet(); return null; });
            assertTrue(cancelled.cancel(false));
            var next = run.submit(2, Priority.PLAYER, () -> null);
            release.countDown();
            CompletableFuture.allOf(first, next).get(5, TimeUnit.SECONDS);
            assertEquals(0, computed.get());
            assertEquals(1L, run.state.get("contract-cancelled"));
            assertTrue(run.progress.isEmpty());
        }
    }

    @Test void closingEndsQueuedAndActiveResultsButDrainsOnlyAfterTheWorkerReturns() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var computed = new AtomicInteger();
        try (var run = new Run(release)) {
            var active = run.submit(0, Priority.PLAYER, () -> {
                entered.countDown();
                await(release);
                return null;
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var queued = run.submit(1, Priority.PLAYER, () -> { computed.incrementAndGet(); return null; });
            run.onPump(run.stage::close);
            assertTrue(active.isCompletedExceptionally());
            assertTrue(queued.isCompletedExceptionally());
            assertTrue(run.submit(2, Priority.PLAYER, () -> null).isCompletedExceptionally());
            assertFalse(run.stage.drain().isDone(), "实际线程仍在计算时不能提前宣告排空");
            assertTrue(run.progress.isEmpty());
            release.countDown();
            run.stage.drain().get(5, TimeUnit.SECONDS);
            run.onPump(() -> {});
            assertTrue(active.isCompletedExceptionally(), "迟到结果不能覆盖关闭错误");
            assertEquals(0, computed.get());
            assertEquals(0L, run.state.getOrDefault("contract-completed", 0L));
        }
    }

    @Test void cancellingAnActiveContractKeepsItsWorkerOccupiedUntilItActuallyReturns() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var computed = new AtomicInteger();
        try (var run = new Run(release)) {
            var active = run.submit(0, Priority.PLAYER, () -> {
                entered.countDown();
                await(release);
                return null;
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(active.cancel(false));
            var next = run.submit(1, Priority.PLAYER, () -> { computed.incrementAndGet(); return null; });
            assertEquals(1L, run.state.get("contract-active"));
            assertEquals(1L, run.state.get("contract-queued"));
            assertEquals(0, computed.get());
            release.countDown();
            next.get(5, TimeUnit.SECONDS);
            assertEquals(1, computed.get());
            assertEquals(1L, run.state.get("contract-cancelled"));
            assertTrue(run.progress.isEmpty());
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new AssertionError("测试阻塞点未归还");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static final class Run implements AutoCloseable {
        final PlannerPump pump = new PlannerPump(action -> {
            var thread = new Thread(action, "contract-test-pump");
            thread.setDaemon(true);
            return thread;
        });
        final ConcurrentHashMap<String, Long> state = new ConcurrentHashMap<>();
        final ConcurrentHashMap<UUID, JobProgress> progress = new ConcurrentHashMap<>();
        final List<Throwable> failures = new ArrayList<>();
        final ContractStage stage = new ContractStage(pump, UUID.randomUUID(), state, progress,
                (segment, failure) -> failures.add(failure), () -> new IllegalStateException("会话关闭"));
        final CountDownLatch release;

        Run(CountDownLatch release) { this.release = release; }

        CompletableFuture<SegmentPlan> submit(long segment, Priority priority, Supplier<SegmentPlan> compute)
                throws Exception {
            var result = new CompletableFuture<SegmentPlan>();
            onPump(() -> stage.submit(segment, priority, result, compute));
            return result;
        }

        void onPump(Runnable action) throws Exception { pump.submit(action).get(5, TimeUnit.SECONDS); }

        @Override public void close() throws Exception {
            release.countDown();
            onPump(stage::close);
            stage.drain().get(5, TimeUnit.SECONDS);
            pump.shutdown();
            assertTrue(pump.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
