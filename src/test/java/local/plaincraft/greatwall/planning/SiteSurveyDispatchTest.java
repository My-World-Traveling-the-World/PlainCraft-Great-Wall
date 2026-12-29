package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.Point2q;
import local.plaincraft.greatwall.model.WallTypes.Quality;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import local.plaincraft.greatwall.terrain.OracleLane;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class SiteSurveyDispatchTest {
    private static final Point2q A = new Point2q(-128, 128);
    private static final Point2q ALSO_A = new Point2q(-1, 1);
    private static final Point2q B = new Point2q(128, 128);
    private static final Point2q C = new Point2q(384, 128);
    private final ArrayDeque<Runnable> pump = new ArrayDeque<>();
    private final ReferenceColumnMemo memo = new ReferenceColumnMemo(8);
    private final SiteProbeBatch.Dispatch dispatch = new SiteProbeBatch.Dispatch(pump::addLast, memo);

    @Test void uncoordinatedLanesBothBeginBeforeTheSameColumnCanBeReused() throws Exception {
        var session = UUID.randomUUID();
        var first = slice(A);
        var next = slice(ALSO_A);
        try (var left = new OracleLane(session, 0, PlanningFixtures.HASH, () -> AnalyticTerrainOracle.ridge(true));
             var right = new OracleLane(session, 1, PlanningFixtures.HASH, () -> AnalyticTerrainOracle.ridge(true))) {
            // 对照组直接推进两个游标，均只开列，任一游标交付前另一条通道已进入同一方块。
            var a = left.submit(oracle -> first.advance(oracle, 1, memo, FineSampleCache.none()));
            var b = right.submit(oracle -> next.advance(oracle, 1, memo, FineSampleCache.none()));
            assertFalse(a.get(5, TimeUnit.SECONDS));
            assertFalse(b.get(5, TimeUnit.SECONDS));
            assertNull(memo.surveyed(FineSampleCache.pack(-1, 0)));
            CompletableFuture.allOf(finishOn(left, first), finishOn(right, next)).get(5, TimeUnit.SECONDS);
            assertEquals(2, first.sampled() + next.sampled());
        }
    }

    enum OwnerExit { SUCCESS, FAILURE, CANCEL }

    @ParameterizedTest
    @EnumSource(OwnerExit.class)
    void adjacentSurveysShareOnlyFinishedColumnsAcrossOracleLanes(OwnerExit exit) throws Exception {
        var session = UUID.randomUUID();
        var first = slice(A, B);
        var adjacent = new SiteProbeBatch(List.of(ALSO_A, B), true, 4, 1);
        var next = adjacent.slices().getFirst();
        var reads = new AtomicInteger();
        var failure = new IllegalStateException("第二列取证失败");
        var request = new PlanningRequest<Void>();
        var resume = new CompletableFuture<Void>();
        try (var planner = new PlannerPump(Thread::new);
             var left = new OracleLane(session, 0, PlanningFixtures.HASH, () -> new AnalyticTerrainOracle((x, z) -> {
                 assertFalse(Thread.holdsLock(memo));
                 reads.incrementAndGet();
                 if (exit == OwnerExit.FAILURE && x == 0) throw failure;
                 return AnalyticTerrainOracle.dry(75);
             }, true));
             var right = new OracleLane(session, 1, PlanningFixtures.HASH, () -> new AnalyticTerrainOracle((x, z) -> {
                 assertFalse(Thread.holdsLock(memo));
                 reads.incrementAndGet();
                 return AnalyticTerrainOracle.dry(75);
             }, true))) {
            var shared = new SiteProbeBatch.Dispatch(planner, memo);
            // 首列切片让出预算，续跑由推进线程调度，两个采样通道都无需等待对方。
            var owner = planner.submit(() -> shared.submit(first, request, cursor ->
                    request.track(resume.thenCompose(ignored -> finishOn(left, cursor))))).get(5, TimeUnit.SECONDS);
            assertFalse(left.submit(oracle -> first.advance(oracle, 1, memo, FineSampleCache.none()))
                    .get(5, TimeUnit.SECONDS));
            var waiting = planner.submit(() -> shared.submit(next, new PlanningRequest<>(),
                    cursor -> finishOn(right, cursor))).get(5, TimeUnit.SECONDS);
            assertFalse(waiting.isDone());
            assertEquals(0, right.submit(oracle -> ((AnalyticTerrainOracle) oracle).begun()).get(5, TimeUnit.SECONDS));
            if (exit == OwnerExit.CANCEL) {
                assertTrue(request.cancel(false));
                left.submit(oracle -> { first.abandon(oracle); return null; }).get(5, TimeUnit.SECONDS);
            }
            resume.complete(null);
            if (exit == OwnerExit.SUCCESS) {
                owner.get(5, TimeUnit.SECONDS);
            } else {
                var error = assertThrows(CompletionException.class, () -> owner.orTimeout(5, TimeUnit.SECONDS).join());
                if (exit == OwnerExit.FAILURE) assertSame(failure, error.getCause());
                else assertInstanceOf(CancellationException.class, error.getCause());
            }
            waiting.get(5, TimeUnit.SECONDS);
            assertEquals(exit == OwnerExit.SUCCESS ? 2 : 3, reads.get());
            assertEquals(first.sampled(), next.reused());
            assertEquals(2, first.sampled() + next.sampled());
            var columns = new HashMap<Point2q, ColumnSample>();
            adjacent.copyInto(columns);
            assertEquals(2, columns.size());
            assertSame(memo.surveyed(FineSampleCache.pack(-1, 0)), columns.get(ALSO_A));
            assertSame(memo.surveyed(FineSampleCache.pack(0, 0)), columns.get(B));
            assertTrue(memo.isEmpty(), "调查证据须由获选后的精采步骤提交");
        }
    }

    private CompletableFuture<Void> finishOn(OracleLane lane, SiteProbeBatch.Cursor cursor) {
        return lane.submit(oracle -> {
            assertTrue(cursor.advance(oracle, 16, memo, FineSampleCache.none()));
            return null;
        });
    }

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
