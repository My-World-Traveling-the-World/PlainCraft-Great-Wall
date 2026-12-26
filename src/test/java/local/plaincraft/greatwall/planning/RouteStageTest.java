package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import org.junit.jupiter.api.Test;

class RouteStageTest {
    private final ArrayDeque<PlannerJob<?>> queue = new ArrayDeque<>();
    private final Set<RidgePlanner.ColumnKey> sampled = new HashSet<>();

    private CompletableFuture<RouteShape> start(int stripes) {
        var recipe = AdaptiveSiteSearchTest.recipe();
        var planner = new RidgePlanner(recipe, new AnchorField(recipe));
        var key = new SegmentKey(recipe.recipeHash(), recipe.dimension(), 0);
        var stage = new RouteStage(key, Priority.PLAYER, planner, Runnable::run, queue::add, new AtomicLong()::getAndIncrement);
        var result = new CompletableFuture<RouteShape>();
        stage.start(stripes, result);
        return result;
    }

    private void finishLast() {
        var job = queue.removeLast();
        try (var oracle = new AnalyticTerrainOracle((x, z) -> {
            sampled.add(new RidgePlanner.ColumnKey(x, z));
            int shore = Math.floorMod(x + 2 * z, 740);
            return shore < 115 ? AnalyticTerrainOracle.water(63, 52) : AnalyticTerrainOracle.dry(66 + shore / 50);
        }, true)) {
            while (!job.advance(oracle, 64)) { }
            job.complete(job.value());
        }
    }

    @Test void reverseCompletionPreservesColumnsRouteAndSeams() {
        var sequential = start(1);
        finishLast();
        var expected = Set.copyOf(sampled);
        assertFalse(expected.isEmpty());
        for (int stripes : new int[]{2, 3, 4, 16}) {
            sampled.clear();
            var parallel = start(stripes);
            finishLast();
            assertEquals(stripes, queue.size());
            while (!queue.isEmpty()) finishLast();
            assertEquals(sequential.join(), parallel.join());
            assertEquals(expected, sampled);
        }
    }

    @Test void oneFailedSurveyReleasesSiblingsBeforeScoring() {
        var result = start(4);
        finishLast();
        var failure = new IllegalStateException("取证失败");
        queue.removeLast().result.completeExceptionally(failure);
        assertSame(failure, assertThrows(CompletionException.class, result::join).getCause());
        assertEquals(3, queue.size());
        for (var pending : queue) assertTrue(pending.result.isCancelled());
    }
}
