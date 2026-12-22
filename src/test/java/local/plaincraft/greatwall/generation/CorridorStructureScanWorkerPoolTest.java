package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class CorridorStructureScanWorkerPoolTest {
    @Test
    void reusesTheSessionPoolAndKeepsSubmissionOrder() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var secondProduced = new CountDownLatch(1);
            var completionOrder = new ConcurrentLinkedQueue<String>();
            var first = CorridorStructureScan.<String>runScanTasks(pool, List.of(
                    () -> {
                        assertTrue(secondProduced.await(5, TimeUnit.SECONDS));
                        completionOrder.add("first");
                        return "first";
                    },
                    () -> {
                        completionOrder.add("second");
                        secondProduced.countDown();
                        return "second";
                    }));
            var second = CorridorStructureScan.<String>runScanTasks(pool, List.of(
                    () -> Thread.currentThread().getName(),
                    () -> Thread.currentThread().getName()));

            assertEquals(List.of("second", "first"), List.copyOf(completionOrder));
            assertEquals(List.of("first", "second"), first);
            assertEquals(2, second.size());
            assertTrue(second.stream().allMatch(name -> name.startsWith("pool-")));
        }
    }

    @Test
    void aFailedScanCancelsItsOtherWorkersAndPreservesTheCause() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var started = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        try {
            var failure = assertThrows(CompletionException.class, () ->
                    CorridorStructureScan.runScanTasks(pool, List.of(
                            () -> {
                                assertTrue(started.await(5, TimeUnit.SECONDS));
                                throw new IllegalStateException("scan failed");
                            },
                            () -> {
                                started.countDown();
                                try { new CountDownLatch(1).await(); }
                                catch (InterruptedException stopped) { cancelled.countDown(); throw stopped; }
                                return null;
                            })));
            assertEquals("scan failed", failure.getCause().getMessage());
            assertTrue(cancelled.await(5, TimeUnit.SECONDS), "扫描失败应中断其他扫描任务");
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void interruptedCollectionRestoresTheInterruptFlag() {
        try (var pool = Executors.newSingleThreadExecutor()) {
            Thread.currentThread().interrupt();
            try {
                assertThrows(CancellationException.class, () -> CorridorStructureScan.runScanTasks(pool,
                        List.of(() -> "unused")));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
    }
}
