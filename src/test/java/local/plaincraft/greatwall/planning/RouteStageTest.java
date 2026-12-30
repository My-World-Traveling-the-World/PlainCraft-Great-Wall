package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RouteStageTest {
    private final ArrayDeque<PlannerJob<?>> queue = new ArrayDeque<>();
    private final Set<RidgePlanner.ColumnKey> sampled = new HashSet<>();

    @Test void adjacentSegmentsBorrowShoreEvidenceWithoutChangingTheirRoutesOrBudgets() {
        var recipe = productionRecipe();
        var parameters = local.plaincraft.greatwall.config.GreatWallConfig.parameters();
        var coldPlanner = new RidgePlanner(recipe, new AnchorField(recipe), parameters);
        try (var memo = new ReferenceColumnMemo(65536);
             var cold = AnalyticTerrainOracle.ridge(true); var warm = AnalyticTerrainOracle.ridge(true)) {
            var planner = new RidgePlanner(recipe, new AnchorField(recipe), parameters, memo);
            for (int i = 0; i < 2; i++) {
                var key = new SegmentKey(recipe.recipeHash(), recipe.dimension(), i);
                var baseline = coldPlanner.begin(key, cold);
                var shared = planner.begin(key, warm);
                while (coldPlanner.advance(baseline, 64) != WorkState.DONE) { }
                while (planner.advance(shared, 64) != WorkState.DONE) { }
                assertEquals(coldPlanner.finish(baseline), planner.finish(shared));
                assertEquals(baseline.logicalColumns(), shared.logicalColumns());
            }
            assertTrue(warm.begun() < cold.begun(), "相邻段必须实际省去接缝采样");
        }
    }

    private CompletableFuture<RouteShape> start(int stripes) {
        return start(AdaptiveSiteSearchTest.recipe(), stripes);
    }

    private CompletableFuture<RouteShape> start(WorldRecipe recipe, int stripes) {
        return start(recipe, stripes, null);
    }

    private CompletableFuture<RouteShape> start(WorldRecipe recipe, int stripes, ReferenceColumnMemo memo) {
        var planner = new RidgePlanner(recipe, new AnchorField(recipe),
                local.plaincraft.greatwall.config.GreatWallConfig.parameters(), memo);
        var key = new SegmentKey(recipe.recipeHash(), recipe.dimension(), 0);
        var stage = new RouteStage(key, Priority.PLAYER, planner, Runnable::run, queue::add, new AtomicLong()::getAndIncrement);
        var result = new CompletableFuture<RouteShape>();
        stage.start(stripes, result);
        return result;
    }

    @Test void completedSurveyBeforeCancellationCanBeReusedByDifferentStripeCounts() {
        var recipe = productionRecipe();
        var serial = start(recipe, 1);
        finishLast();
        var expected = Set.copyOf(sampled);
        try (var memo = new ReferenceColumnMemo(65536)) {
            sampled.clear();
            var cancelled = start(recipe, 4, memo);
            while (!queue.isEmpty() && !queue.getLast().phase.equals("ROUTE_CANDIDATES")) finishLast();
            finishLast();
            assertTrue(cancelled.cancel(false));
            assertEquals(3, queue.size());
            while (!queue.isEmpty()) assertTrue(queue.removeLast().result.isCancelled());
            assertFalse(sampled.isEmpty());
            sampled.clear();
            var retry = start(recipe, 16, memo);
            while (!queue.isEmpty()) finishLast();
            assertEquals(serial.join(), retry.join());
            assertTrue(sampled.size() < expected.size());
            assertTrue(memo.isEmpty(), "选线调查不能直接变成正式截面");
        }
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

    @Test void mountainAndBankWingsAreSampledBeforeOrderedScoring() {
        var recipe = productionRecipe();
        int startX = recipe.axis().origin().x();
        var water = AnalyticTerrainOracle.water(63, 45);
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> {
            int station = x - startX;
            if (station >= 550 && station <= 890 && Math.abs(z) <= 96) return water;
            int hill = 180 - Math.abs(station - 1350) - Math.abs(z);
            return AnalyticTerrainOracle.dry(66 + Math.max(hill, 0));
        };
        var serial = start(recipe, 1);
        int serialCalls = sampleLast(terrain);
        for (int stripes : new int[]{2, 4, 16}) {
            int calls = 0, candidateJobs = 0, passJobs = 0, passCalls = 0, largestPass = 0;
            var result = start(recipe, stripes);
            while (!queue.isEmpty()) {
                String phase = queue.getLast().phase;
                int count = sampleLast(terrain);
                calls += count;
                if (phase.equals("ROUTE_GUIDES")) assertEquals(0, count, "岸线归并应复用已采列");
                if (phase.equals("ROUTE_PASS") && count > 0) {
                    passJobs++;
                    passCalls += count;
                    largestPass = Math.max(largestPass, count);
                }
                if (phase.equals("ROUTE_CANDIDATES") && count > 0) candidateJobs++;
                if (phase.equals("ROUTE")) assertEquals(0, count, "非远岸地形的顺序评分必须复用全部精采列");
            }
            assertEquals(stripes, passJobs, "山峰应触发山口粗网分片");
            assertEquals(Math.ceilDiv(passCalls, stripes), largestPass);
            System.out.printf("pass stripes=%d columns=%d largest=%d%n", stripes, passCalls, largestPass);
            assertEquals(stripes, candidateJobs);
            assertEquals(serialCalls, calls, "分片不得引入额外地形请求");
            assertEquals(serial.join(), result.join(), "逐站曲线、接缝、逻辑列计数和摘要必须完全一致");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {20, 50, 100})
    void narrowPassFitsTheWholeWallAndFrozenRoutesKeepTheirAlignment(int rise) {
        int pass = rise == 50 ? -240 : 240;
        var plain = AnalyticTerrainOracle.dry(64);
        var peak = AnalyticTerrainOracle.dry(64 + rise);
        for (int algorithm : new int[]{19, WallRecipeRules.LAND_FIRST_PLANNING}) {
            var recipe = productionRecipe(algorithm);
            var origin = recipe.axis().origin();
            // 平坦山口宽 25 格，左右相距中心 24 格的粗网列都落在崖顶。
            BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> {
                int u = x - origin.x(), v = z - origin.z();
                return u >= 848 && u <= 1104 && Math.abs(v - pass) > 12 ? peak : plain;
            };
            var serial = start(recipe, 1);
            int calls = sampleLast(terrain);
            assertTrue(calls < 5200);
            var parallel = start(recipe, 4);
            int parallelCalls = 0;
            while (!queue.isEmpty()) parallelCalls += sampleLast(terrain);
            assertEquals(calls, parallelCalls);
            assertEquals(serial.join(), parallel.join());
            var route = serial.join();
            for (int u = 848; u <= 1104; u++) {
                int across = FixedMath.floorBlock(route.points().get(u).zQ8()) - origin.z();
                if (algorithm == 19) assertEquals(0, across, "旧配方保留原中轴");
                else assertTrue(Math.abs(across - pass) + 5 <= 12, "墙缘撞上高崖 u=" + u + " v=" + across);
            }
        }
    }

    @Test void farBankKeepsPreviousStationGuidance() {
        var recipe = productionRecipe();
        int startX = recipe.axis().origin().x();
        var water = AnalyticTerrainOracle.water(63, 40);
        var land = AnalyticTerrainOracle.dry(68);
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) ->
                x - startX >= 830 && x - startX < 1160 && z < 620 ? water : land;
        var serial = start(recipe, 1);
        int serialCalls = sampleLast(terrain);
        var parallel = start(recipe, 16);
        int calls = 0;
        while (!queue.isEmpty()) calls += sampleLast(terrain);
        assertEquals(serialCalls, calls);
        assertEquals(serial.join(), parallel.join());
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 1})
    void descendingFromTheLevelTowerExitUsesTheGentlerShoulder(int side) {
        var origin = productionRecipe().axis().origin();
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> {
            int shoulder = Math.clamp(side * (z - origin.z()) - 12, 0, 20);
            int descent = Math.clamp((x - origin.x() - shoulder) / 2, 0, 48);
            return AnalyticTerrainOracle.dry(112 - descent);
        };
        var old = start(productionRecipe(21), 1);
        int oldCalls = sampleLast(terrain);
        var serial = start(productionRecipe(22), 1);
        int calls = sampleLast(terrain);
        var parallel = start(productionRecipe(22), 4);
        int parallelCalls = 0;
        while (!queue.isEmpty()) parallelCalls += sampleLast(terrain);
        assertEquals(serial.join(), parallel.join());
        assertEquals(calls, parallelCalls);
        assertTrue(calls <= oldCalls + 256, "只在澄海楼出口复核两条山肩");
        var route = serial.join();
        assertEquals(old.join().end().point(), route.end().point());
        assertEquals(0, route.degradation());
        // 轴向 96 格处已经离开接楼曲线。按两格一级计算水平楼口强制带来的最低额外填高。
        for (var path : new RouteShape[]{old.join(), route}) {
            var point = path.points().get(96);
            int x = FixedMath.floorBlock(point.xQ8()), z = FixedMath.floorBlock(point.zQ8());
            int available = (int) (path.localSQ8().get(96) / 256) - ImportedSiteGeometry.STRAIGHT;
            int fill = Math.max(0, 112 - available / 2 - terrain.apply(x, z).groundTopY());
            if (path == old.join()) {
                assertEquals(origin.z(), z, "算法 21 仍按原中线下坡");
                assertEquals(12, fill);
            } else {
                assertTrue(side * (z - origin.z()) > 12);
                assertEquals(0, fill);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 4, 32})
    void aShortLakeCompetesWithFlatBanksAndCliffsOnTheSameTerrain(int bankRise) {
        var origin = productionRecipe().axis().origin();
        var plain = AnalyticTerrainOracle.dry(64);
        var bank = AnalyticTerrainOracle.dry(64 + bankRise);
        var water = AnalyticTerrainOracle.water(64, 18);
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> {
            int u = x - origin.x();
            if (u < 896 || u >= 1056) return plain;
            return Math.abs(z - origin.z()) < 60 ? water : bank;
        };
        for (int algorithm : new int[]{20, 21, 22}) {
            var recipe = productionRecipe(algorithm);
            var serial = start(recipe, 1);
            sampleLast(terrain);
            var parallel = start(recipe, 4);
            while (!queue.isEmpty()) sampleLast(terrain);
            assertEquals(serial.join(), parallel.join());
            int wet = 0, highest = 0;
            for (var p : serial.join().points()) {
                var column = terrain.apply(FixedMath.floorBlock(p.xQ8()), FixedMath.floorBlock(p.zQ8()));
                if (column.waterTopY().isPresent()) wet++;
                highest = Math.max(highest, WallGrade.surface(column));
            }
            System.out.printf("water-pass algorithm=%d bankRise=%d wet=%d highest=%d%n", algorithm, bankRise, wet, highest);
            if (algorithm >= 21 && bankRise == 32) {
                assertEquals(160, wet);
                assertEquals(64, highest);
            } else assertEquals(0, wet);
        }
    }

    @Test void longGentleClimbPrefersAReachableLowPassOverASummit() {
        var origin = productionRecipe().axis().origin();
        BiFunction<Integer, Integer, ColumnSample> hill = (x, z) -> {
            int rise = Math.max(0, 40 - Math.abs(x - origin.x() - 1024) / 12);
            int shoulder = Math.max(0, Math.abs(z - origin.z()) - 48) / 2;
            return AnalyticTerrainOracle.dry(68 + Math.max(0, rise - shoulder));
        };
        var old = start(productionRecipe(21), 1);
        sampleLast(hill);
        var serial = start(productionRecipe(22), 1);
        sampleLast(hill);
        var parallel = start(productionRecipe(22), 4);
        while (!queue.isEmpty()) sampleLast(hill);
        assertEquals(serial.join(), parallel.join());
        assertEquals(old.join().end(), serial.join().end());
        var high = old.join().points().get(1024);
        assertEquals(108, hill.apply(FixedMath.floorBlock(high.xQ8()), FixedMath.floorBlock(high.zQ8())).groundTopY());
        int peak = serial.join().points().stream().mapToInt(p ->
                hill.apply(FixedMath.floorBlock(p.xQ8()), FixedMath.floorBlock(p.zQ8())).groundTopY()).max().orElseThrow();
        assertTrue(peak <= 74, "缓坡顶仍应绕行，实际最高点 " + peak);
    }

    @Test void openPlainHasAGentleBendAndStraightSharedEnds() {
        var origin = productionRecipe().axis().origin();
        var result = start(productionRecipe(22), 1);
        sampleLast((x, z) -> AnalyticTerrainOracle.dry(68));
        var points = result.join().points();
        assertEquals(origin.z(), FixedMath.floorBlock(points.get(16).zQ8()));
        assertEquals(origin.z(), FixedMath.floorBlock(points.get(2032).zQ8()));
        assertTrue(Math.abs(origin.z() - FixedMath.floorBlock(points.get(1024).zQ8())) >= 30);
        assertEquals(0, result.join().degradation());
    }

    @Test void cancellingSecondSurveyReleasesAllCandidateJobs() {
        var route = start(4);
        while (!queue.isEmpty() && !queue.getLast().phase.equals("ROUTE_CANDIDATES")) finishLast();
        assertEquals(4, queue.size());
        finishLast();
        route.cancel(false);
        assertEquals(3, queue.size());
        for (var job : queue) assertTrue(job.result.isCancelled());
    }

    @Test void failedPassStripeCancelsTheOtherStripesBeforeScoring() {
        var recipe = productionRecipe(22);
        int origin = recipe.axis().origin().x();
        var result = start(recipe, 4);
        while (!queue.isEmpty() && !queue.getLast().phase.equals("ROUTE_PASS")) {
            sampleLast((x, z) -> AnalyticTerrainOracle.dry(68 + Math.max(0, 180 - Math.abs(x - origin - 800))));
        }
        assertEquals(4, queue.size());
        var failure = new IllegalStateException("山口采样中止");
        queue.removeLast().result.completeExceptionally(failure);
        assertSame(failure, assertThrows(CompletionException.class, result::join).getCause());
        assertEquals(3, queue.size());
        for (var job : queue) assertTrue(job.result.isCancelled());
    }

    private int sampleLast(BiFunction<Integer, Integer, ColumnSample> terrain) {
        var job = queue.removeLast();
        try (var oracle = new AnalyticTerrainOracle(terrain, false)) {
            while (!job.advance(oracle, 7)) { }
            job.complete(job.value());
            return oracle.begun();
        }
    }

    private static WorldRecipe productionRecipe() {
        return productionRecipe(WallRecipeRules.LAND_FIRST_PLANNING);
    }

    private static WorldRecipe productionRecipe(int algorithm) {
        var r = AdaptiveSiteSearchTest.recipe();
        var c = r.config();
        var config = new GenerationConfig(algorithm, c.templateVersion(),
                c.segmentBlocks(), c.stationBlocks(), c.columnBudget(), c.carrierAmplitude(),
                c.corridorHalfWidth(), c.segmentBytes(), c.terrainBytes(), c.compiledBytes(), c.parametersHash());
        return new WorldRecipe(r.instance(), r.wallId(), r.seed(), r.dimension(), r.frozenSpawn(), r.axis(),
                r.bounds(), config, r.terrainHash(), r.paletteHash(), r.templatesHash(), r.recipeHash());
    }
}
