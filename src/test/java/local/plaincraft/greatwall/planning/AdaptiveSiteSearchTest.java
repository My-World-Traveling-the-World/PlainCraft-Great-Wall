package local.plaincraft.greatwall.planning;

import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class AdaptiveSiteSearchTest {
    private static final String H = PlanningFixtures.HASH;

    @Test void overlappingWindowsReuseFullColumnsAndDistributeDryRowsAcrossFreeLanes() {
        var recipe = recipe();
        var scheduler = new SiteScheduler(recipe);
        var window = new GeometryWindow(List.of(straight(recipe)), List.of(PrefixSummaryIndex.origin()));
        var first = new AdaptiveSiteSearch(recipe, scheduler, StructureObstacleIndex.empty(0), window, 0, 500L * 256);
        var next = new AdaptiveSiteSearch(recipe, scheduler, StructureObstacleIndex.empty(0), window, 500L * 256, 1000L * 256);
        try (var terrain = new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(70), true);
             var memo = new ReferenceColumnMemo(65536)) {
            int serial = surveyBatches(first, terrain, memo, 1);
            int sampled = terrain.begun();
            int parallel = surveyBatches(next, terrain, memo, 16);
            assertTrue(sampled > 0);
            assertEquals(sampled, terrain.begun(), "同一段内两个重叠调查窗的完整列只取一次");
            assertEquals(first.result(), next.result());
            var verified = new HashMap<Point2q, ColumnSample>();
            next.reuseVerified(next.result(), verified);
            assertFalse(verified.isEmpty());
            assertTrue(serial > 0);
            assertEquals(0, parallel, "整窗复用时不派发空批次");
        }
    }

    static int surveyBatches(AdaptiveSiteSearch search, AnalyticTerrainOracle terrain,
                             ReferenceColumnMemo memo, int lanes) {
        int batches = 0;
        while (!search.done()) {
            search.advance();
            if (!search.needsColumns() || search.reuseRequested(memo)) continue;
            var batch = search.batch(8, lanes);
            for (var slice : batch.slices().reversed()) {
                while (!slice.advance(terrain, slice.reservation(32), memo, FineSampleCache.none())) { }
            }
            search.provide(batch);
            batches++;
        }
        return batches;
    }

    @Test void cancelledSurveySharesOnlyFinishedColumnsWithTheNextBatch() {
        var points = List.of(new Point2q(-128, 128), new Point2q(128, 128));
        try (var terrain = AnalyticTerrainOracle.ridge(true); var memo = new ReferenceColumnMemo(4)) {
            var first = new SiteProbeBatch(points, false, 4, 1).slices().getFirst();
            assertFalse(first.advance(terrain, 4, memo, FineSampleCache.none()));
            first.abandon(terrain);
            assertEquals(2, terrain.begun());
            assertNotNull(memo.surveyed(FineSampleCache.pack(-1, 0)));
            assertNull(memo.surveyed(FineSampleCache.pack(0, 0)));
            assertTrue(memo.isEmpty());

            var retry = new SiteProbeBatch(points, true, 4, 2);
            for (var slice : retry.slices().reversed()) {
                while (!slice.advance(terrain, 1, memo, FineSampleCache.none())) { }
            }
            assertEquals(3, terrain.begun());
            var output = new HashMap<Point2q, ColumnSample>();
            retry.copyInto(output);
            assertEquals(java.util.Set.copyOf(points), output.keySet());
            assertTrue(memo.isEmpty());
        }
    }

    @ParameterizedTest @ValueSource(ints = {4, 8, 12, 16})
    void reverseBatchCompletionKeepsSerialSitesAndEveryFootprintColumn(int width) {
        var recipe = recipe();
        var scheduler = new SiteScheduler(recipe);
        var segment = straight(recipe);
        var window = new GeometryWindow(List.of(segment), List.of(PrefixSummaryIndex.origin()));
        var serial = new AdaptiveSiteSearch(recipe, scheduler, StructureObstacleIndex.empty(0), window, 0, 1000L * 256);
        var parallel = new AdaptiveSiteSearch(recipe, scheduler, StructureObstacleIndex.empty(0), window, 0, 1000L * 256);
        var tower = scheduler.at(new SiteId(recipe.wallId(), SiteKind.ENEMY_TOWER, 1), 300L * 256, segment, 300L * 256);
        var wet = AnalyticTerrainOracle.water(63, 55);
        try (var terrain = new AnalyticTerrainOracle((x, z) -> {
            if (x == tower.bounds().minX() + 1 && z == tower.bounds().minZ() + 1) return wet;
            if (x >= 760 && z == -50) return wet;
            return AnalyticTerrainOracle.dry(x < 480 ? 64 : 80 + Math.floorMod(x + z, 21));
        }, true); var memo = new ReferenceColumnMemo(512)) {
            for (int i = 0; i < 500_000 && !serial.done(); i++) serial.advance(terrain);
            assertTrue(serial.done());
            int peak = 0;
            for (int i = 0; i < 500_000 && !parallel.done(); i++) {
                parallel.advance();
                if (!parallel.needsColumns()) continue;
                var batch = parallel.batch(width, 16);
                peak = Math.max(peak, batch.slices().size());
                for (var slice : batch.slices().reversed()) {
                    while (!slice.advance(terrain, 1, memo, FineSampleCache.none())) { }
                }
                parallel.provide(batch);
            }
            assertTrue(peak > 1);
            assertTrue(parallel.done());
            assertEquals(serial.result(), parallel.result());
            var verified = new HashMap<Point2q, ColumnSample>();
            var actual = new HashMap<Point2q, ColumnSample>();
            serial.reuseVerified(serial.result(), verified);
            parallel.reuseVerified(parallel.result(), actual);
            assertFalse(verified.isEmpty());
            assertEquals(verified, actual);
        }
    }

    @Test void negativeCellsStayTogetherAndAnEarlyRejectionStopsLaterColumns() {
        var points = List.of(-13, -12, -1, 0, 12).stream()
                .map(x -> new Point2q(x * 256L + 128, -50L * 256 + 128)).toList();
        var batch = new SiteProbeBatch(points, true, 12, 16);
        assertEquals(4, batch.slices().size(), "负坐标按实际单元宽度向下取整");
        assertEquals(3, batch.slices().getFirst().reservation(256));
        assertEquals(1, batch.slices().getFirst().reservation(1));
        try (var terrain = new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.water(63, 55), false);
             var memo = new ReferenceColumnMemo(4)) {
            memo.putIfAbsent(FineSampleCache.pack(-13, -50), AnalyticTerrainOracle.dry(64));
            for (var slice : batch.slices()) {
                while (!slice.advance(terrain, 1, memo, FineSampleCache.none())) { }
            }
            assertEquals(1, terrain.begun(), "第一列命中缓存，第二列不合格后其余列停止发起");
            var output = new HashMap<Point2q, ColumnSample>();
            batch.copyInto(output);
            assertEquals(java.util.Set.copyOf(points.subList(0, 2)), output.keySet());
        }
    }

    @Test void oneLayerOfShallowWaterKeepsTheNominalTowerAndItsCapturedBed() {
        var recipe = recipe(); var segment = straight(recipe);
        var scheduler = new SiteScheduler(recipe);
        var id = new SiteId(recipe.wallId(), SiteKind.ENEMY_TOWER, 1);
        var original = scheduler.at(id, 300L * 256, segment, 300L * 256);
        int wetX = original.bounds().minX() + 1, wetZ = original.bounds().minZ() + 1;
        var shallow = AnalyticTerrainOracle.water(64, 63);
        var search = new AdaptiveSiteSearch(recipe, scheduler, StructureObstacleIndex.empty(0),
                new GeometryWindow(List.of(segment), List.of(PrefixSummaryIndex.origin())), 0, 1000L * 256);
        try (var oracle = new AnalyticTerrainOracle((x, z) -> x == wetX && z == wetZ
                ? shallow : AnalyticTerrainOracle.dry(64), true)) {
            for (int i = 0; i < 200000 && !search.done(); i++) search.advance(oracle);
        }
        assertTrue(search.done());
        var tower = search.result().stream().filter(site -> site.id().equals(id)).findFirst().orElseThrow();
        assertEquals(SiteState.PLANNED, tower.state());
        assertEquals(300L * 256, tower.globalSQ8(), "连续承重的一层浅水不应挪走整座敌楼");
        var verified = new HashMap<Point2q, ColumnSample>();
        search.reuseVerified(List.of(tower), verified);
        assertSame(shallow, verified.get(new Point2q(wetX * 256L + 128, wetZ * 256L + 128)));
        var height = new HeightContractPlanner(recipe);
        for (var p : height.samplePoints(segment, PrefixSummaryIndex.origin(), List.of(tower)))
            verified.putIfAbsent(p, AnalyticTerrainOracle.dry(64));
        assertEquals(SiteState.PLANNED, height.solveWithSites(segment, PrefixSummaryIndex.origin(),
                List.of(tower), verified).sites().getFirst().state());
        var unknown = new ColumnSample(63, shallow.waterTopY(), shallow.bedTopY(),
                shallow.biomeKey(), Quality.REFERENCE, false);
        verified.put(new Point2q(wetX * 256L + 128, wetZ * 256L + 128), unknown);
        assertEquals(SiteState.SUPPRESSED, height.solveWithSites(segment, PrefixSummaryIndex.origin(),
                List.of(tower), verified).sites().getFirst().state(), "同一浅水缺少原始支撑时仍须拒绝");
    }

    static WorldRecipe recipe() {
        var r = ImportedSiteScheduleTest.recipe(3);
        var c = r.config();
        return new WorldRecipe(r.instance(), r.wallId(), r.seed(), r.dimension(), r.frozenSpawn(), r.axis(), r.bounds(),
                new GenerationConfig(2, c.templateVersion(), c.segmentBlocks(), c.stationBlocks(), c.columnBudget(),
                        c.carrierAmplitude(), c.corridorHalfWidth(), c.segmentBytes(),
                        c.terrainBytes(), c.compiledBytes(), c.parametersHash()), r.terrainHash(), r.paletteHash(),
                r.templatesHash(), r.recipeHash());
    }

    @ParameterizedTest @ValueSource(ints = {-1, 1})
    void movesAnEnemyTowerToTheDrySide(int direction) {
        var recipe = recipe();
        var scheduler = new SiteScheduler(recipe);
        var segment = straight(recipe);
        var prefix = PrefixSummaryIndex.origin();
        var search = new AdaptiveSiteSearch(recipe, scheduler, StructureObstacleIndex.empty(0),
                new GeometryWindow(List.of(segment), List.of(prefix)), 0, 1000L * 256);
        // 不是给名义点周围补一点假水：整座敌楼必须退出湿地，墙线两侧接引也得落在干地。
        try (var oracle = new AnalyticTerrainOracle((x, z) -> direction * (x - 300) < -10 && x >= 100 && x <= 500
                ? AnalyticTerrainOracle.water(63, 58) : AnalyticTerrainOracle.dry(64), true)) {
            for (int i = 0; i < 100000 && !search.done(); i++) search.advance(oracle);
        }
        assertTrue(search.done());
        var tower = search.result().stream().filter(s -> s.id().kind() == SiteKind.ENEMY_TOWER
                && s.id().ordinal() == 1).findFirst().orElseThrow();
        assertEquals(SiteState.PLANNED, tower.state());
        assertTrue(direction * (tower.globalSQ8() - 300L * 256) >= 32L * 256, tower.toString());
        var b = ImportedSiteGeometry.bounds(tower);
        assertTrue(direction > 0 ? b.minX() >= 290 : b.maxXExclusive() <= 311, b.toString());
    }

    @Test void singleWetColumnBetweenRoughSamplesMovesTheSameTowerAndHandsOffItsRealColumns() {
        var recipe = recipe(); var segment = straight(recipe);
        var scheduler = new SiteScheduler(recipe); var prefix = PrefixSummaryIndex.origin();
        var id = new SiteId(recipe.wallId(), SiteKind.ENEMY_TOWER, 1);
        var original = scheduler.at(id, 300L * 256, segment, 300L * 256);
        int wetX = original.bounds().minX() + 1, wetZ = original.bounds().minZ() + 1;
        var search = new AdaptiveSiteSearch(recipe, scheduler, StructureObstacleIndex.empty(0),
                new GeometryWindow(List.of(segment), List.of(prefix)), 0, 1000L * 256);
        var reads = new HashMap<Point2q, ColumnSample>();
        try (var oracle = new AnalyticTerrainOracle((x,z) -> {
            var value = x == wetX && z == wetZ ? AnalyticTerrainOracle.water(63,58) : AnalyticTerrainOracle.dry(64);
            reads.put(new Point2q(x * 256L + 128, z * 256L + 128), value); return value;
        }, true)) {
            for (int i = 0; i < 200000 && !search.done(); i++) search.advance(oracle);
        }
        assertTrue(search.done());
        var tower = search.result().stream().filter(site -> site.id().equals(id)).findFirst().orElseThrow();
        // 名义楼脚的一格窄水只会被整面命中；向前第一个备选整面干燥，应保留同一座楼。
        assertEquals(SiteState.PLANNED, tower.state());
        assertEquals(332L * 256, tower.globalSQ8());
        var verified = new HashMap<Point2q, ColumnSample>();
        search.reuseVerified(List.of(tower), verified);
        var box = tower.bounds();
        assertEquals((box.maxXExclusive() - box.minX()) * (box.maxZExclusive() - box.minZ()), verified.size());
        for (var entry : verified.entrySet()) {
            assertSame(reads.get(entry.getKey()), entry.getValue(), "必须移交采到的原列而不是合成地形");
            assertTrue(entry.getValue().waterTopY().isEmpty());
        }
        var height = new HeightContractPlanner(recipe);
        for (var p : height.samplePoints(segment, prefix, List.of(tower))) verified.putIfAbsent(p, AnalyticTerrainOracle.dry(64));
        assertEquals(SiteState.PLANNED, height.solveWithSites(segment, prefix, List.of(tower), verified).sites().getFirst().state());
    }

    @Test void submergedInteriorColumnRejectsThePlatformWithoutCuttingTheWall() {
        var recipe = recipe();
        var segment = straight(recipe);
        var prefix = PrefixSummaryIndex.origin();
        var site = new SiteScheduler(recipe).at(new SiteId(recipe.wallId(), SiteKind.ENEMY_TOWER, 1),
                300L * 256, segment, 300L * 256);
        var height = new HeightContractPlanner(recipe);
        var columns = new HashMap<Point2q, ColumnSample>();
        for (var p : height.samplePoints(segment, prefix, List.of(site))) columns.put(p, AnalyticTerrainOracle.dry(64));
        var b = site.bounds();
        var interior = new Point2q((b.minX() + 17L) * 256 + 128, (b.minZ() + 5L) * 256 + 128);
        assertNotNull(columns.get(interior));
        var flat = height.solveWithSites(segment, prefix, List.of(site), columns);
        assertEquals(SiteState.PLANNED, flat.sites().getFirst().state());
        columns.put(interior, AnalyticTerrainOracle.water(63, 58));
        var wet = height.solveWithSites(segment, prefix, List.of(site), columns);
        assertEquals(SiteState.SUPPRESSED, wet.sites().getFirst().state());
        assertEquals(Optional.of(BreakReason.NO_SUPPORT), wet.sites().getFirst().reason());
        assertTrue(wet.stations().breaks().isEmpty());
        assertTrue(wet.stations().stations().size() > 200);
    }

    @Test void removingTheEarlySlopeCheckStillRejectsWaterAtTheOriginalApproachProbe() {
        var recipe = recipe();
        var segment = straight(recipe);
        var id = new SiteId(recipe.wallId(), SiteKind.ENEMY_TOWER, 1);
        int wetX = 300 - ImportedSiteGeometry.reach(id);
        var search = new AdaptiveSiteSearch(recipe, new SiteScheduler(recipe), StructureObstacleIndex.empty(0),
                new GeometryWindow(List.of(segment), List.of(PrefixSummaryIndex.origin())), 0, 1000L * 256);
        try (var oracle = new AnalyticTerrainOracle((x, z) -> x == wetX && z == -50
                ? AnalyticTerrainOracle.water(63, 58) : AnalyticTerrainOracle.dry(64), true)) {
            for (int i = 0; i < 300000 && !search.done(); i++) search.advance(oracle);
        }
        assertTrue(search.done());
        var tower = search.result().stream().filter(site -> site.id().equals(id)).findFirst().orElseThrow();
        assertEquals(SiteState.PLANNED, tower.state());
        assertEquals(332L * 256, tower.globalSQ8(), "延期坡度裁决仍须保留原两侧接引的真实水体拒绝");
    }

    @Test void aHighPlateauKeepsItsNominalTowerUntilTheWholeWindowRaisesItsApproaches() {
        ImportedProductionPlanTest.bootstrap();
        var recipe = recipe();
        var segment = straight(recipe);
        var prefix = PrefixSummaryIndex.origin();
        var id = new SiteId(recipe.wallId(), SiteKind.ENEMY_TOWER, 1);
        var search = new AdaptiveSiteSearch(recipe, new SiteScheduler(recipe), StructureObstacleIndex.empty(0),
                new GeometryWindow(List.of(segment), List.of(prefix)), 0, 1000L * 256);
        try (var oracle = new AnalyticTerrainOracle((x,z) -> AnalyticTerrainOracle.dry(200), true)) {
            for (int i = 0; i < 300000 && !search.done(); i++) search.advance(oracle);
        }
        assertTrue(search.done());
        var tower = search.result().stream().filter(site -> site.id().equals(id)).findFirst().orElseThrow();
        assertEquals(SiteState.PLANNED, tower.state());
        assertEquals(300L * 256, tower.globalSQ8(), "旧段缝高度仍可被全窗抬升，不能提前挪走名义楼址");
        var columns = new HashMap<Point2q, ColumnSample>();
        search.reuseVerified(List.of(tower), columns);
        var height = new HeightContractPlanner(recipe);
        for (var point : height.samplePoints(segment, prefix, List.of(tower)))
            columns.putIfAbsent(point, AnalyticTerrainOracle.dry(200));
        var provisional = height.solveWithSites(segment, prefix, List.of(tower), columns);
        var plan = new SegmentPlan(segment, prefix, provisional.stations(), provisional.sites(), H);
        var terrain = ImportedProductionBoundaryTest.exactIndex(plan, (x,z) -> AnalyticTerrainOracle.dry(200));
        var solved = WindowHeightEnvelope.solve(recipe, List.of(plan), terrain).getFirst();
        assertEquals(SiteState.PLANNED, solved.sites().getFirst().state());
        assertTrue(solved.stations().breaks().isEmpty(), "全窗缓坡应实际消除旧硬高度的坡度缺口");
        assertTrue(solved.stations().stations().getFirst().walkY() >= 220);
        for (int i = 1; i < solved.stations().stations().size(); i++) {
            var before = solved.stations().stations().get(i - 1);
            var after = solved.stations().stations().get(i);
            assertTrue(Math.abs(after.walkY() - before.walkY()) <=
                    (after.globalSQ8() - before.globalSQ8()) / 1024);
        }
        var raised = solved.sites().getFirst();
        var cell = new CellKey(recipe.recipeHash(), recipe.dimension(), raised.globalSQ8() / (64 * 256));
        var owners = new local.plaincraft.greatwall.generation.CoveragePlanner(2, true)
                .realizationOwners(cell, new PlanWindow(List.of(solved)));
        var fixture = new ImportedProductionPlanTest.Fixture(recipe, solved, raised,
                new PlanningColumnProvider(terrain).columnsFor(owners));
        var body = ImportedProductionPlanTest.planner(recipe)
                .resolve(ImportedProductionPlanTest.input(fixture, cell.arcCell(), List.of())).components().stream()
                .filter(component -> component.id().equals(id)).findFirst().orElseThrow();
        assertFalse(body.voxels().isEmpty(), "名义楼址须经实际模板追加后仍有完整楼体");
        assertTrue(body.voxels().stream().anyMatch(voxel -> voxel.part() == Part.FOUNDATION && voxel.pos().y() == 200),
                "正式楼基应实际填到高台天然地面");
    }

    private static SegmentGeometry straight(WorldRecipe recipe) {
        var a = new Point2q(128, -50L * 256 + 128);
        var b = new Point2q(1000L * 256 + 128, a.zQ8());
        return new SegmentGeometry(new SegmentKey(recipe.recipeHash(), recipe.dimension(), 0), List.of(a, b),
                List.of(0L, 1000L * 256), List.of(), Optional.empty(), new Boundary(0, a, 84, H),
                new Boundary(1, b, 84, H), 0, 0, H);
    }
}
