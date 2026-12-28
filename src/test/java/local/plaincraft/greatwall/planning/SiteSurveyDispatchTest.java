package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.Point2q;
import local.plaincraft.greatwall.model.WallTypes.Quality;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import org.junit.jupiter.api.Test;

class SiteSurveyDispatchTest {
    private static final Point2q A = new Point2q(-128, 128);
    private static final Point2q B = new Point2q(128, 128);
    private static final Point2q C = new Point2q(384, 128);
    private final ArrayDeque<Runnable> pump = new ArrayDeque<>();
    private final ReferenceColumnMemo memo = new ReferenceColumnMemo(8);
    private final SiteProbeBatch.Dispatch dispatch = new SiteProbeBatch.Dispatch(pump::addLast, memo);

    @Test void overlappingSlicesWaitWithoutClaimingOtherColumnsOrLanes() {
        var first = slice(A, B);
        var next = slice(B, C);
        var other = slice(C);
        try (var terrain = AnalyticTerrainOracle.ridge(true)) {
            var owner = new CompletableFuture<Void>();
            dispatch.submit(first, new PlanningRequest<>(), cursor -> {
                assertFalse(cursor.advance(terrain, 1, memo, FineSampleCache.none()));
                return owner;
            });
            var waiting = dispatch.submit(next, new PlanningRequest<>(), cursor -> fail("命中整片时无需申请通道"));
            var independent = dispatch.submit(other, new PlanningRequest<>(), cursor -> finish(cursor, terrain));
            drain();
            assertTrue(independent.isDone());
            assertFalse(waiting.isDone());
            assertEquals(2, terrain.begun());
            finish(first, terrain);
            owner.complete(null);
            drain();
            assertTrue(waiting.isDone());
            assertDoesNotThrow(() -> waiting.join());
            assertEquals(3, terrain.begun());
            assertEquals(2, next.reused());
        }
    }

    @Test void cancellingWaiterLeavesOwnerRunningAndOwnerFailureRetriesOnlyUnfinishedColumns() {
        try (var terrain = AnalyticTerrainOracle.ridge(true)) {
            var first = slice(A, B);
            var owner = new CompletableFuture<Void>();
            dispatch.submit(first, new PlanningRequest<>(), cursor -> {
                assertFalse(cursor.advance(terrain, 4, memo, FineSampleCache.none()));
                return owner;
            });
            var cancel = new PlanningRequest<>();
            var abandoned = dispatch.submit(slice(B), cancel, cursor -> fail("取消后不能重排"));
            cancel.cancel(false);
            assertTrue(abandoned.isCompletedExceptionally());
            assertFalse(owner.isDone());
            var retry = slice(A, B);
            var waiting = dispatch.submit(retry, new PlanningRequest<>(), cursor -> finish(cursor, terrain));
            assertFalse(waiting.isDone());
            first.abandon(terrain);
            owner.completeExceptionally(new IllegalStateException("前批中止"));
            drain();
            assertTrue(waiting.isDone());
            assertDoesNotThrow(() -> waiting.join());
            assertEquals(1, retry.reused());
            assertEquals(1, retry.sampled());
            assertEquals(3, terrain.begun());
        }
    }

    @Test void rejectedOwnerCannotPassCensoredEvidenceOrSuppressAnotherCandidatesMissingColumns() {
        var clipped = new ColumnSample(80, OptionalInt.empty(), OptionalInt.empty(),
                "minecraft:plains", Quality.REFERENCE, true);
        var next = new SiteProbeBatch(List.of(A, B), true, 4, 1);
        try (var terrain = new AnalyticTerrainOracle((x, z) -> clipped, true);
             var retry = AnalyticTerrainOracle.ridge(true)) {
            var first = slice(A, B);
            var owner = new CompletableFuture<Void>();
            dispatch.submit(first, new PlanningRequest<>(), cursor -> owner);
            var waiting = dispatch.submit(next.slices().getFirst(), new PlanningRequest<>(), cursor -> finish(cursor, retry));
            finish(first, terrain);
            owner.complete(null);
            drain();
            assertTrue(waiting.isDone());
            assertDoesNotThrow(() -> waiting.join());
            assertEquals(1, terrain.begun());
            assertEquals(2, retry.begun());
            var columns = new HashMap<Point2q, ColumnSample>();
            next.copyInto(columns);
            assertEquals(2, columns.size());
            assertTrue(columns.values().stream().allMatch(ImportedSiteHeightPolicy::usableColumn));
        }
    }

    @Test void sharedWaterStillRejectsItsOwnCandidateInSurveyOrder() {
        var deepWater = AnalyticTerrainOracle.water(75, 67);
        memo.rememberSurvey(FineSampleCache.pack(0, 0), deepWater);
        var batch = new SiteProbeBatch(List.of(A, B, C), true, 1, 3);
        try (var terrain = AnalyticTerrainOracle.ridge(true)) {
            for (int i : List.of(1, 2, 0)) {
                dispatch.submit(batch.slices().get(i), new PlanningRequest<>(), cursor -> finish(cursor, terrain));
            }
            drain();
            var columns = new HashMap<Point2q, ColumnSample>();
            batch.copyInto(columns);
            assertEquals(1, terrain.begun());
            assertNotNull(columns.get(A));
            assertSame(deepWater, columns.get(B));
            assertFalse(columns.containsKey(C));
        }
    }

    private static SiteProbeBatch.Cursor slice(Point2q... points) {
        return new SiteProbeBatch(List.of(points), false, 4, 1).slices().getFirst();
    }

    private CompletableFuture<Void> finish(SiteProbeBatch.Cursor cursor, AnalyticTerrainOracle terrain) {
        assertTrue(cursor.advance(terrain, 16, memo, FineSampleCache.none()));
        return CompletableFuture.completedFuture(null);
    }

    private void drain() {
        while (!pump.isEmpty()) pump.removeFirst().run();
    }
}
