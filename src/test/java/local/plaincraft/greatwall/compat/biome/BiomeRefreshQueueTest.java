package local.plaincraft.greatwall.compat.biome;

import static org.junit.jupiter.api.Assertions.*;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** 验证提前加载的外圈会补刷、每刻限量、换版重查和卸载实例隔离。 */
class BiomeRefreshQueueTest {
    @Test void earlyAndLateLoadsAreProcessedOncePerCoverageRevisionWithFourChunkSlices() {
        var queue = new BiomeRefreshQueue<String>();
        var refreshed = new ArrayList<String>();
        for (int i = 0; i < 10; i++) queue.loaded(i, "early-" + i);
        assertEquals(4, queue.advance(0, () -> false, refreshed::add));
        assertEquals(4, queue.advance(0, () -> false, refreshed::add));
        assertEquals(2, queue.advance(0, () -> false, refreshed::add));
        assertEquals(0, queue.advance(0, () -> false, refreshed::add));
        assertEquals(10, refreshed.stream().distinct().count());
        refreshed.clear();
        queue.loaded(10, "late");
        assertEquals(1, queue.advance(0, () -> false, refreshed::add));
        assertEquals(java.util.List.of("late"), refreshed);
        refreshed.clear();
        for (int slice = 0; slice < 3; slice++) queue.advance(1, () -> false, refreshed::add);
        assertEquals(11, refreshed.size());
        assertEquals(11, refreshed.stream().distinct().count());
    }

    @Test void budgetYieldAndChunkReplacementNeverProcessAnUnloadedInstance() {
        var queue = new BiomeRefreshQueue<Object>();
        var old = new Object();
        var current = new Object();
        queue.loaded(1, old);
        queue.loaded(1, current);
        queue.unloaded(1, old);
        var refreshed = new ArrayList<Object>();
        assertEquals(0, queue.advance(1, () -> true, refreshed::add));
        assertEquals(1, queue.advance(1, () -> false, refreshed::add));
        assertEquals(java.util.List.of(current), refreshed);
        queue.unloaded(1, current);
        assertEquals(0, queue.advance(2, () -> false, refreshed::add));
    }

    @Test void unloadedAndReplacedArrivalsDoNotSpendTheNextTicksBudget() {
        var queue = new BiomeRefreshQueue<Object>();
        for (int i = 0; i < 10_000; i++) {
            var old = new Object();
            queue.loaded(i, old);
            queue.unloaded(i, old);
            queue.loaded(-1, new Object());
        }
        var current = new Object();
        queue.loaded(-1, current);
        assertFalse(queue.isLoaded(0));
        assertTrue(queue.isLoaded(-1));
        var checks = new AtomicInteger();
        var refreshed = new ArrayList<Object>();
        assertEquals(1, queue.advance(1, () -> checks.incrementAndGet() > 1, refreshed::add));
        assertEquals(java.util.List.of(current), refreshed);
        assertEquals(0, queue.advance(1, () -> false, refreshed::add));
    }

    @Test void failureKeepsTheChunkRetryableAndDoesNotConsumeTheNextChunk() {
        var queue = new BiomeRefreshQueue<String>();
        queue.loaded(1, "failed");
        queue.loaded(2, "next");
        assertThrows(IllegalStateException.class, () -> queue.advance(1, () -> false,
                chunk -> { throw new IllegalStateException("模拟群系同步失败"); }));
        var refreshed = new ArrayList<String>();
        assertEquals(2, queue.advance(1, () -> false, refreshed::add));
        assertEquals(java.util.Set.of("failed", "next"), java.util.Set.copyOf(refreshed));
    }

    @Test void timeBudgetIsCheckedBetweenChunks() {
        var queue = new BiomeRefreshQueue<Integer>();
        for (int i = 0; i < 10; i++) queue.loaded(i, i);
        var checked = new AtomicInteger();
        assertEquals(1, queue.advance(1, () -> checked.get() >= 1, ignored -> checked.incrementAndGet()));
    }
}
