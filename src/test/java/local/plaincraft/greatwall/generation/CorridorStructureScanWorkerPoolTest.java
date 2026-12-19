package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class CorridorStructureScanWorkerPoolTest {
    @Test
    void reusesTheSessionPoolAndKeepsSubmissionOrder() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = CorridorStructureScan.<String>runScanTasks(pool, List.of(
                    () -> { Thread.sleep(20); return "first"; },
                    () -> "second"));
            var second = CorridorStructureScan.<String>runScanTasks(pool, List.of(
                    () -> Thread.currentThread().getName(),
                    () -> Thread.currentThread().getName()));

            assertEquals(List.of("first", "second"), first);
            assertEquals(2, second.size());
            assertTrue(second.stream().allMatch(name -> name.startsWith("pool-")));
        }
    }

    @Test
    void aFailedScanCancelsItsOtherWorkersAndPreservesTheCause() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var started = new CountDownLatch(1);
        var cancelled = new AtomicBoolean();
        try {
            var failure = assertThrows(CompletionException.class, () ->
                    CorridorStructureScan.runScanTasks(pool, List.of(
                            () -> {
                                assertTrue(started.await(2, TimeUnit.SECONDS));
                                throw new IllegalStateException("scan failed");
                            },
                            () -> {
                                started.countDown();
                                try { new CountDownLatch(1).await(); }
                                catch (InterruptedException stopped) { cancelled.set(true); throw stopped; }
                                return null;
                            })));
            assertEquals("scan failed", failure.getCause().getMessage());
            for (int attempt = 0; attempt < 20 && !cancelled.get(); attempt++) Thread.sleep(5);
            assertTrue(cancelled.get(), "scan failure cancels sibling tasks");
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(2, TimeUnit.SECONDS));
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
