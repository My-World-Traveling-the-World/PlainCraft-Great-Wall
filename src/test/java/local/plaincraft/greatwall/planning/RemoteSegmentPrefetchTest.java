package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongFunction;
import local.plaincraft.greatwall.model.PlanLease;
import local.plaincraft.greatwall.model.WallTypes.*;
import org.junit.jupiter.api.Test;

class RemoteSegmentPrefetchTest {
    @Test void demandFollowsTheAxisAndLooksAheadOneSegment() {
        var axis = PlanningFixtures.recipe(0).axis();
        for (int distance : new int[] {2047, 2048, 2049, 8191, 8192, 8193}) {
            assertEquals(distance / 2048 + 1, RemoteSegmentPrefetch.target(axis, 1000 + distance, 0));
        }
        assertEquals(-1, RemoteSegmentPrefetch.target(axis, 10000, 3000));
        var reverse = new Axis(axis.origin(), 0, -(1 << 30));
        assertEquals(5, RemoteSegmentPrefetch.target(reverse, 1000, -8192));
    }

    @Test void acceptsTheRemoteLateralBoundaryAndRejectsTheNextColumn() {
        var axis = PlanningFixtures.recipe(0).axis();
        int boundary = 512 + 512 + 96 + 512;
        assertEquals(1, RemoteSegmentPrefetch.target(axis, 1000, boundary));
        assertEquals(-1, RemoteSegmentPrefetch.target(axis, 1000, boundary + 1));
    }

    @Test void failedSegmentRetriesBeforeTheNextAndStopsAtTheRequestedLimit() {
        var prefetch = new RemoteSegmentPrefetch(1);
        var state = new HashMap<String, Long>();
        var attempts = new ArrayList<Long>();
        var releases = new AtomicInteger();
        var first = new CompletableFuture<SegmentPlan>();
        LongFunction<PlanLease<SegmentPlan>> request = index -> {
            attempts.add(index);
            var future = attempts.size() == 1 ? first : CompletableFuture.completedFuture(plan(index));
            return new PlanLease<>(UUID.randomUUID(), future, releases::incrementAndGet);
        };
        prefetch.advance(0, i -> true, request, p -> CompletableFuture.completedFuture(null), Runnable::run, state);
        assertTrue(attempts.isEmpty());
        prefetch.advance(2, i -> true, request, p -> CompletableFuture.completedFuture(null), Runnable::run, state);
        prefetch.advance(2, i -> true, request, p -> CompletableFuture.completedFuture(null), Runnable::run, state);
        assertEquals(List.of(1L), attempts);
        first.completeExceptionally(new IllegalStateException("采样中断"));
        assertEquals(1L, state.get("background-retry"));
        for (int i = 0; i < 3; i++) prefetch.advance(2, n -> true, request,
                p -> CompletableFuture.completedFuture(null), Runnable::run, state);
        prefetch.advance(3, i -> false, request, p -> CompletableFuture.completedFuture(null), Runnable::run, state);
        assertEquals(List.of(1L, 1L, 2L), attempts);
        assertEquals(3, releases.get());
        assertFalse(state.containsKey("background-retry"));
        assertEquals(2L, state.get("background-planned"));
    }

    @Test void preparationOwnsTheLeaseAndOnlySuccessfulPersistenceAdvancesTheCursor() {
        var prefetch = new RemoteSegmentPrefetch(2);
        var state = new HashMap<String, Long>();
        var attempts = new ArrayList<Long>();
        var released = new AtomicInteger();
        var preparation = new CompletableFuture<Void>();
        LongFunction<PlanLease<SegmentPlan>> request = index -> {
            attempts.add(index);
            return new PlanLease<>(UUID.randomUUID(), CompletableFuture.completedFuture(plan(index)),
                    released::incrementAndGet);
        };
        prefetch.advance(3, i -> true, request, p -> preparation, Runnable::run, state);
        prefetch.advance(3, i -> true, request, p -> fail("准备中不能领取下一段"), Runnable::run, state);
        assertEquals(List.of(2L), attempts);
        assertEquals(0, released.get());
        assertFalse(state.containsKey("background-prepared"));
        preparation.completeExceptionally(new IllegalStateException("缓存写盘失败"));
        assertEquals(1, released.get());
        assertEquals(2L, state.get("background-retry"));
        prefetch.advance(3, i -> true, request, p -> CompletableFuture.completedFuture(null), Runnable::run, state);
        assertEquals(List.of(2L, 2L), attempts);
        assertEquals(2L, state.get("background-prepared"));
        prefetch.advance(3, i -> true, request, p -> CompletableFuture.completedFuture(null), Runnable::run, state);
        assertEquals(List.of(2L, 2L, 3L), attempts);
        assertEquals(3, released.get());
    }

    @Test void closingPrefetchCancelsActualPreparationAndReturnsItsPlanLease() {
        var prefetch = new RemoteSegmentPrefetch(2);
        var state = new HashMap<String, Long>();
        var released = new AtomicInteger();
        var preparation = new CompletableFuture<Void>();
        prefetch.advance(2, i -> true, index -> new PlanLease<>(UUID.randomUUID(),
                CompletableFuture.completedFuture(plan(index)), released::incrementAndGet),
                plan -> preparation, Runnable::run, state);
        assertEquals(0, released.get());
        prefetch.close();
        assertTrue(preparation.isCancelled());
        assertEquals(1, released.get());
        assertFalse(state.containsKey("background-prepared"));
        assertFalse(state.containsKey("background-planned"));
    }

    private static SegmentPlan plan(long index) {
        var geometry = PlanningFixtures.geometry(PlanningFixtures.recipe(0), index, Optional.empty());
        var prefix = new PrefixSummary(index, index * 2048 * 256, Optional.empty(), PlanningFixtures.HASH);
        return new SegmentPlan(geometry, prefix, new StationTable(List.of(), List.of(), PlanningFixtures.HASH),
                List.of(), PlanningFixtures.HASH);
    }
}
