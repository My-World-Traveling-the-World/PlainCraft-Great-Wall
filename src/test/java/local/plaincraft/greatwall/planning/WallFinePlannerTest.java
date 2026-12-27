package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;

class WallFinePlannerTest {
    @Test void borrowedSurveyColumnsEnterTheFinalFootprintAndCacheOnce(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var path = route(PlanningFixtures.recipe(9282026));
        var file = FineSampleCache.load(dir.resolve("columns.bin"), PlanningFixtures.HASH);
        try (var oracle = AnalyticTerrainOracle.ridge(true)) {
            var cold = WallFinePlanner.begin(path, oracle, 0, 2, file, null,
                    new java.util.HashMap<>(), new java.util.HashSet<>());
            while (WallFinePlanner.advance(cold, 64) != WorkState.DONE) { }
            var expected = WallFinePlanner.probed(cold);
            assertFalse(expected.isEmpty());
            try (var memo = new ReferenceColumnMemo(expected.size())) {
                for (var c : expected) memo.rememberSurvey(key(c.x(), c.z()), c.sample());
                var claims = new java.util.HashSet<Long>();
                var cancelled = WallFinePlanner.begin(path, oracle, 0, 2, file, null, memo, claims);
                WallFinePlanner.advance(cancelled, 8);
                assertFalse(WallFinePlanner.probed(cancelled).isEmpty());
                WallFinePlanner.abandon(cancelled);
                assertTrue(claims.isEmpty());
                var warm = WallFinePlanner.begin(path, oracle, 0, 2, file, null, memo, claims);
                while (WallFinePlanner.advance(warm, 64) != WorkState.DONE) { }
                assertEquals(0, WallFinePlanner.probedColumns(warm));
                assertEquals(WallFinePlanner.finish(cold), WallFinePlanner.finish(warm));
                assertEquals(expected, WallFinePlanner.probed(warm));
                memo.finishSurvey();
                assertEquals(expected.size(), memo.size());
            }
        }
    }

    @Test void abandonedSliceReleasesOnlyItsOwnClaimsAndCanBeResampled() {
        var path = route(PlanningFixtures.recipe(9282026));
        var claims = new java.util.HashSet<Long>();
        long foreign = Long.MIN_VALUE;
        claims.add(foreign);
        try (var oracle = AnalyticTerrainOracle.ridge(true)) {
            var cursor = WallFinePlanner.begin(path, oracle, 0, 2, FineSampleCache.none(), null,
                    new java.util.HashMap<>(), claims);
            WallFinePlanner.advance(cursor, 1);
            assertTrue(claims.size() > 1);
            WallFinePlanner.abandon(cursor);
            assertEquals(java.util.Set.of(foreign), claims);
            var retry = WallFinePlanner.begin(path, oracle, 0, 2, FineSampleCache.none(), null,
                    new java.util.HashMap<>(), claims);
            while (WallFinePlanner.advance(retry, 64) != WorkState.DONE) { }
            assertFalse(WallFinePlanner.finish(retry).isEmpty());
        }
    }

    private static RouteShape route(WorldRecipe recipe) {
        var planner = new RidgePlanner(recipe, new AnchorField(recipe));
        try (var oracle = AnalyticTerrainOracle.ridge(true)) {
            var cursor = planner.begin(new SegmentKey(recipe.recipeHash(), recipe.dimension(), 0), oracle);
            while (planner.advance(cursor, 64) != WorkState.DONE) { }
            return planner.finish(cursor);
        }
    }

    @Test void samplesFullWidthPerRoutePoint() {
        var recipe = PlanningFixtures.recipe(9282026);
        var route = route(recipe);
        try (var oracle = AnalyticTerrainOracle.ridge(true)) {
            var cursor = WallFinePlanner.begin(route, oracle);
            while (WallFinePlanner.advance(cursor, 1) != WorkState.DONE) { }
            var columns = WallFinePlanner.finish(cursor);
            // 每个中心点最多发出 105 列，路线端部另有裙边断面，重叠列在输出前去重。
            assertTrue(columns.size() >= route.points().size(),
                    "at least one column per centre point, got " + columns.size());
            long widest = (long) (route.points().size() + 2 * WallFinePlanner.APRON_BLOCKS)
                    * (2 * WallFinePlanner.LATERAL + 1);
            assertTrue(columns.size() <= widest,
                    "at most full width per centre point, got " + columns.size() + " > " + widest);
        }
    }

    @Test void lateralBandSpansFullWidth() {
        var recipe = PlanningFixtures.recipe(9282026);
        var route = route(recipe);
        try (var oracle = AnalyticTerrainOracle.ridge(true)) {
            var cursor = WallFinePlanner.begin(route, oracle);
            while (WallFinePlanner.advance(cursor, 64) != WorkState.DONE) { }
            var columns = WallFinePlanner.finish(cursor);
            boolean sawCentre = false, sawMinus5 = false, sawPlus5 = false;
            for (var c : columns) {
                if (c.lateral() == 0) sawCentre = true;
                if (c.lateral() == -WallFinePlanner.LATERAL) sawMinus5 = true;
                if (c.lateral() == WallFinePlanner.LATERAL) sawPlus5 = true;
            }
            assertTrue(sawCentre, "centre column sampled");
            assertTrue(sawMinus5, "-5 lateral column sampled");
            assertTrue(sawPlus5, "+5 lateral column sampled");
        }
    }

    @Test void theSampledBandCoversARotatedFootprintAtBothEnds() {
        // 采样带应覆盖最宽模板及栅格化边缘，包含路线端点之后的构件占地。
        var recipe = PlanningFixtures.recipe(9282026);
        var route = route(recipe);
        try (var oracle = AnalyticTerrainOracle.ridge(true)) {
            var cursor = WallFinePlanner.begin(route, oracle);
            while (WallFinePlanner.advance(cursor, 64) != WorkState.DONE) { }
            var sampled = new java.util.HashSet<Long>();
            for (var c : WallFinePlanner.finish(cursor)) {
                sampled.add(((long) c.x() << 32) ^ (c.z() & 0xffffffffL));
            }
            // 阶梯状断面之间的缺列通过邻域回填覆盖，实测列保持原值。
            var dilated = new java.util.HashSet<Long>(sampled);
            for (long key : sampled) {
                int x = (int) (key >> 32), z = (int) key;
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        dilated.add(((long) (x + dx) << 32) ^ ((z + dz) & 0xffffffffL));
                    }
                }
            }
            for (int end : new int[] {0, route.points().size() - 1}) {
                var centre = route.points().get(end);
                int cx = local.plaincraft.greatwall.geometry.FixedMath.floorBlock(centre.xQ8());
                int cz = local.plaincraft.greatwall.geometry.FixedMath.floorBlock(centre.zQ8());
                var missing = new java.util.ArrayList<String>();
                for (int x = cx - 25; x <= cx + 25; x++) {
                    for (int z = cz - 25; z <= cz + 25; z++) {
                        if (!dilated.contains(((long) x << 32) ^ (z & 0xffffffffL))) missing.add(x + "," + z);
                    }
                }
                assertTrue(missing.isEmpty(), "end " + end + " centre " + cx + "," + cz + ": "
                        + missing.size() + " of 2601 columns unsampled even after dilation, e.g. "
                        + missing.subList(0, Math.min(5, missing.size())));
            }
        }
    }

    @Test void skippingRedundantSectionsNeverDropsAColumn() {
        // 遍历全部应采断面，确认跳过重复断面后仍完整覆盖其列集合。
        var recipe = PlanningFixtures.recipe(9282026);
        var route = route(recipe);
        try (var oracle = AnalyticTerrainOracle.ridge(true)) {
            var cursor = WallFinePlanner.begin(route, oracle);
            while (WallFinePlanner.advance(cursor, 64) != WorkState.DONE) { }
            var emitted = new java.util.HashSet<Long>();
            for (var c : WallFinePlanner.finish(cursor)) emitted.add(key(c.x(), c.z()));
            var missing = new java.util.ArrayList<String>();
            for (int i = 0; i < route.points().size(); i++) {
                var centre = route.points().get(i);
                for (var target : WallFinePlanner.crossSection(route.points(), i,
                        local.plaincraft.greatwall.geometry.FixedMath.floorBlock(centre.xQ8()),
                        local.plaincraft.greatwall.geometry.FixedMath.floorBlock(centre.zQ8()))) {
                    if (!emitted.contains(key(target.x(), target.z()))) {
                        missing.add(target.x() + "," + target.z());
                    }
                }
            }
            assertTrue(missing.isEmpty(), "skipping lost " + missing.size()
                    + " centre columns, e.g. " + missing.subList(0, Math.min(5, missing.size())));
        }
    }

    private static long key(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    /** 采样输出中每个坐标最多出现一次。 */
    @Test void everyColumnIsEmittedExactlyOnce() {
        var recipe = PlanningFixtures.recipe(9282026);
        var route = route(recipe);
        try (var oracle = AnalyticTerrainOracle.ridge(true)) {
            var cursor = WallFinePlanner.begin(route, oracle);
            while (WallFinePlanner.advance(cursor, 64) != WorkState.DONE) { }
            var columns = WallFinePlanner.finish(cursor);
            var seen = new java.util.HashSet<Long>();
            var duplicated = new java.util.ArrayList<String>();
            for (var c : columns) {
                if (!seen.add(key(c.x(), c.z()))) duplicated.add(c.x() + "," + c.z());
            }
            assertTrue(duplicated.isEmpty(), columns.size() + " columns, " + duplicated.size()
                    + " emitted more than once, e.g. "
                    + duplicated.subList(0, Math.min(5, duplicated.size())));
        }
    }

    /** 同时抽稀纵向断面和横向列，以全分辨率输入核对每个原列均有回填半径内的实测点。 */
    @Test void aSamplingGridThinsTheWalkAndStillLeavesEveryColumnAProbeWithinTheFillRadius() {
        var recipe = PlanningFixtures.recipe(9282026);
        var route = route(recipe);
        var full = columns(route, 1);
        var grid = columns(route, 2);
        assertFalse(full.isEmpty(), "the full-resolution walk produced no columns at all");
        assertFalse(grid.isEmpty(), "grid step 2 produced no columns at all");
        var fullSet = new java.util.HashSet<Long>();
        for (var c : full) fullSet.add(key(c.x(), c.z()));
        for (var c : grid) {
            assertEquals(0, Math.floorMod(c.lateral(), 2),
                    "grid step 2 emitted an off-grid lateral " + c.lateral());
            assertTrue(fullSet.contains(key(c.x(), c.z())),
                    "grid step 2 emitted a column the full walk never saw: " + c.x() + "," + c.z());
        }
        int radius = 3; // 步长为 2 时，回填半径为 max(FILL_RADIUS, 2)。
        var probes = new java.util.HashSet<Long>();
        for (var c : grid) probes.add(key(c.x(), c.z()));
        int worst = 0;
        var orphan = new java.util.ArrayList<String>();
        for (var c : full) {
            int best = Integer.MAX_VALUE;
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (probes.contains(key(c.x() + dx, c.z() + dz))) {
                        best = Math.min(best, Math.max(Math.abs(dx), Math.abs(dz)));
                    }
                }
            }
            if (best == Integer.MAX_VALUE) orphan.add(c.x() + "," + c.z());
            else worst = Math.max(worst, best);
        }
        assertTrue(orphan.isEmpty(), orphan.size() + " columns of the full walk have no grid probe within "
                + radius + " blocks, e.g. " + orphan.subList(0, Math.min(5, orphan.size())));
        assertTrue(worst <= radius, "worst column to probe distance " + worst + " exceeds the fill radius");
        assertTrue(grid.size() < full.size(), "grid step 2 walked " + grid.size()
                + " columns, the same walk with the grid off " + full.size() + ": the grid did not thin");
    }

    /** 在会话缓存预置哨兵高度，验证重复列优先复用已有采样。 */
    @Test void aWalkedColumnIsAnsweredFromTheSessionMemoWithoutProbingAgain() {
        var recipe = PlanningFixtures.recipe(9282026);
        var route = route(recipe);
        var points = route.points();
        var centre = points.get(0);
        int cx = local.plaincraft.greatwall.geometry.FixedMath.floorBlock(centre.xQ8());
        int cz = local.plaincraft.greatwall.geometry.FixedMath.floorBlock(centre.zQ8());
        // 中心列在各网格步长下均被采样。
        var centreTarget = WallFinePlanner.crossSection(points, 0, cx, cz).stream()
                .filter(target -> target.lateral() == 0).findFirst().orElseThrow();
        int sentinelGround = 999;
        var memo = new java.util.concurrent.ConcurrentHashMap<Long, ColumnSample>();
        memo.put(key(centreTarget.x(), centreTarget.z()), new ColumnSample(sentinelGround,
                OptionalInt.empty(), OptionalInt.empty(), "minecraft:plains", Quality.REFERENCE, false));
        try (var oracle = AnalyticTerrainOracle.ridge(true)) {
            var cursor = WallFinePlanner.begin(route, oracle, 0, points.size(), FineSampleCache.none(), null, memo);
            while (WallFinePlanner.advance(cursor, 64) != WorkState.DONE) { }
            var emitted = WallFinePlanner.finish(cursor).stream()
                    .filter(c -> c.x() == centreTarget.x() && c.z() == centreTarget.z())
                    .findFirst().orElseThrow();
            assertEquals(sentinelGround, emitted.sample().groundTopY(),
                    "memo 里的采样没有被复用：这一列仍然走了 oracle");
        }
    }

    /** 按指定网格步长采样，并在结束后恢复原参数快照。 */
    private static java.util.List<WallFinePlanner.FineColumn> columns(RouteShape route, int gridStep) {
        var config = local.plaincraft.greatwall.config.GreatWallConfig.get();
        int saved = config.fineSampleGridStep();
        try {
            config.setFineSampleGridStep(gridStep);
            // 就地冻结内存参数，避免重新加载玩家配置。
            local.plaincraft.greatwall.config.GreatWallConfig.freezeParameters();
            try (var oracle = AnalyticTerrainOracle.ridge(true)) {
                var cursor = WallFinePlanner.begin(route, oracle);
                while (WallFinePlanner.advance(cursor, 64) != WorkState.DONE) { }
                return WallFinePlanner.finish(cursor);
            }
        } finally {
            config.setFineSampleGridStep(saved);
            local.plaincraft.greatwall.config.GreatWallConfig.reload();
        }
    }

    @Test void unfinishableAndOwnerConfined() {
        var recipe = PlanningFixtures.recipe(9282026);
        var route = route(recipe);
        var oracle = AnalyticTerrainOracle.ridge(false);
        var cursor = WallFinePlanner.begin(route, oracle);
        assertThrows(IllegalStateException.class, () -> WallFinePlanner.finish(cursor));
        assertThrows(IllegalArgumentException.class, () -> WallFinePlanner.advance(cursor, 0));
        oracle.close();
        assertThrows(IllegalStateException.class, () -> WallFinePlanner.advance(cursor, 1));
    }

    /** 比较路线与持久化几何的同一切片，核对坐标、采样证据和切片顺序键一致。 */
    @Test void aSegmentGeometrySamplesExactlyTheColumnsItsRouteDoes() {
        var recipe = PlanningFixtures.recipe(9282026);
        var route = route(recipe);
        var geometry = new SegmentGeometry(route.key(), route.points(), route.localSQ8(),
                java.util.List.of(), java.util.Optional.empty(), route.start(), route.end(),
                route.searchColumns() + route.boundaryColumns(), route.degradation(), "0".repeat(64));
        // 使用包含 64 个点的单切片进行对照。
        var fromRoute = slice(route, 0, 64);
        var fromGeometry = slice(geometry, 0, 64);
        assertEquals(fromRoute.size(), fromGeometry.size(), "column counts differ");
        for (int i = 0; i < fromRoute.size(); i++) {
            var expected = fromRoute.get(i);
            var actual = fromGeometry.get(i);
            assertEquals(expected.x(), actual.x(), "x at " + i);
            assertEquals(expected.z(), actual.z(), "z at " + i);
            assertEquals(expected.lateral(), actual.lateral(), "lateral at " + i);
            assertEquals(expected.globalSQ8(), actual.globalSQ8(), "globalSQ8 at " + i);
            assertEquals(expected.sample(), actual.sample(), "sample at " + i);
        }
        assertEquals(WallFinePlanner.sampleOrder(route, 0, 64), WallFinePlanner.sampleOrder(geometry, 0, 64),
                "the slice order key must not depend on which view supplied the polyline");
    }

    @Test void importedSlicesOnlyWalkTheirOwnRangeAndKeepBothEndAprons() {
        var key = route(PlanningFixtures.recipe(9282026)).key();
        var arcs = java.util.stream.LongStream.range(0, 192).map(i -> i * 256L).boxed().toList();
        var path = new ImportedSamplePath(key, arcs.stream().map(x -> new Point2q(x, 0)).toList(), arcs);
        var head = slice(path, 0, 64);
        var middle = slice(path, 64, 128);
        var tail = slice(path, 128, 192);

        // 不让共享去重掩盖前缀重复。中片必须真的采满自己的区间，且不能走到相邻切片。
        assertFalse(middle.isEmpty());
        assertEquals(64L * 256, middle.getFirst().globalSQ8());
        assertTrue(middle.stream().allMatch(c -> c.globalSQ8() >= 64L * 256 && c.globalSQ8() < 128L * 256));
        assertTrue(head.getFirst().globalSQ8() < 0, "起点外的裙边仍要采样");
        assertTrue(tail.getLast().globalSQ8() > arcs.getLast(), "终点外的裙边仍要采样");
        // 直线地形按站对拍，确保切片没有少采站或改变网格相位。
        var partitioned = java.util.stream.Stream.of(head, middle, tail).flatMap(java.util.List::stream)
                .map(WallFinePlanner.FineColumn::globalSQ8).toList();
        assertEquals(slice(path, 0, 192).stream().map(WallFinePlanner.FineColumn::globalSQ8).toList(), partitioned);
    }

    /** 按精采任务的方式采样折线上的指定点范围。 */
    private static java.util.List<WallFinePlanner.FineColumn> slice(RoutePath path, int from, int to) {
        try (var oracle = AnalyticTerrainOracle.ridge(true)) {
            var cursor = WallFinePlanner.begin(path, oracle, from, to);
            while (WallFinePlanner.advance(cursor, 64) != WorkState.DONE) { }
            return WallFinePlanner.finish(cursor);
        }
    }
}
