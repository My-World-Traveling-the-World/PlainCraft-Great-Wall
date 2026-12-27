package local.plaincraft.greatwall.planning;

import java.util.HashMap;
import java.util.List;
import java.util.function.BiFunction;
import local.plaincraft.greatwall.component.ImportedGateAccess;
import local.plaincraft.greatwall.component.ImportedRibbonProjection;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.generation.CoveragePlanner;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** 真实施工入口核对山脚、单侧高地、接缝和楼口。 */
class TerrainFollowingTest {
    private static final WorldRecipe RECIPE = recipe();
    private static final ColumnSample PLAIN = AnalyticTerrainOracle.dry(64);
    private static final ColumnSample PEAK = AnalyticTerrainOracle.dry(230);

    @BeforeAll static void bootstrap() { ImportedProductionPlanTest.bootstrap(); }

    private static WorldRecipe recipe() {
        var r = AdaptiveSiteSearchTest.recipe();
        var c = r.config();
        var config = new GenerationConfig(WallRecipeRules.LAND_FIRST_PLANNING, c.templateVersion(),
                c.segmentBlocks(), c.stationBlocks(), c.columnBudget(), c.carrierAmplitude(),
                c.corridorHalfWidth(), c.segmentBytes(), c.terrainBytes(), c.compiledBytes(), c.parametersHash());
        return new WorldRecipe(r.instance(), r.wallId(), r.seed(), r.dimension(), r.frozenSpawn(),
                r.axis(), new DimensionBounds(-64, 2048, 30_000_000), config, r.terrainHash(),
                r.paletteHash(), r.templatesHash(), r.recipeHash());
    }

    private RouteShape route(int segment, BiFunction<Integer, Integer, ColumnSample> terrain, int slice) {
        var planner = new RidgePlanner(RECIPE, new AnchorField(RECIPE));
        var key = new SegmentKey(RECIPE.recipeHash(), RECIPE.dimension(), segment);
        var origin = RECIPE.axis().origin();
        try (var oracle = new AnalyticTerrainOracle((x, z) ->
                terrain.apply(x - origin.x(), z - origin.z()), true)) {
            var cursor = planner.begin(key, oracle);
            while (planner.advance(cursor, slice) != WorkState.DONE) { }
            assertTrue(cursor.logicalColumns() < RECIPE.config().columnBudget());
            return planner.finish(cursor);
        }
    }

    @ParameterizedTest @ValueSource(ints = {-1, 1})
    void findsALowPassBehindAHighShoulderAndAcceptsAShortRiver(int side) {
        BiFunction<Integer, Integer, ColumnSample> land = (u, v) -> {
            if (u < 848 || u > 1104) return PLAIN;
            if (side * v < 200 || side * v > 316) return PEAK;
            return u < 864 ? AnalyticTerrainOracle.water(63, 48) : PLAIN;
        };
        var result = route(0, land, 1);
        assertEquals(result, route(0, land, 4096));
        for (int u = 848; u <= 1104; u++) {
            int across = FixedMath.floorBlock(result.points().get(u).zQ8()) - RECIPE.axis().origin().z();
            assertTrue(side * across >= 205 && side * across <= 311, "整幅墙须走低山口 u=" + u + " v=" + across);
        }
    }

    @Test void singleHighShoulderMustMoveTheWholeWall() {
        var result = route(0, (u, v) -> u == 864 && v == 4 ? PEAK : PLAIN, 64);
        int across = FixedMath.floorBlock(result.points().get(864).zQ8()) - RECIPE.axis().origin().z();
        assertTrue(Math.abs(across - 4) > 5);
    }

    @Test void seamBypassesAnIsolatedDrySummitFromEitherDirection() {
        BiFunction<Integer, Integer, ColumnSample> hill = (u, v) ->
                Math.abs(u - 2048) < 128 && Math.abs(v) < 160 ? PEAK : PLAIN;
        var right = route(1, hill, 1);
        var left = route(0, hill, 256);
        assertEquals(left.end(), right.start());
        assertEquals(84, right.start().walkY());
        for (var path : List.of(left, right)) for (var point : path.points()) {
            int u = FixedMath.floorBlock(point.xQ8()) - RECIPE.axis().origin().x();
            int v = FixedMath.floorBlock(point.zQ8()) - RECIPE.axis().origin().z();
            if (Math.abs(u - 2048) < 128) assertTrue(Math.abs(v) >= 165, "u=" + u + " v=" + v);
        }
    }

    @Test void aRiverJustBeyondTheCrestCannotHideTheLowPassAtTheSeam() {
        BiFunction<Integer, Integer, ColumnSample> terrain = (u, v) -> {
            int distance = Math.abs(u - 2048);
            if (Math.abs(v) > 105) return PLAIN;
            if (distance >= 88 && distance <= 96) return AnalyticTerrainOracle.water(63, 48);
            return distance >= 28 && distance <= 75 ? PEAK : PLAIN;
        };
        var left = route(0, terrain, 4096);
        var right = route(1, terrain, 1);
        assertEquals(left.end(), right.start());
        assertEquals(84, left.end().walkY());
        for (var path : List.of(left, right)) for (var point : path.points()) {
            int distance = Math.abs(FixedMath.floorBlock(point.xQ8()) - RECIPE.axis().origin().x() - 2048);
            if (distance >= 28 && distance <= 75)
                assertTrue(Math.abs(FixedMath.floorBlock(point.zQ8()) - RECIPE.axis().origin().z()) > 110);
        }
    }

    @Test void elevatedLakeSetsTheFloorAcrossEveryWetColumnAndTheFoundationReachesTheBed() {
        var input = WindowHeightEnvelopeTest.plan(RECIPE, 0);
        var terrain = ImportedProductionBoundaryTest.exactIndex(input, (x, z) ->
                x >= 208 && x < 244 || x == 334 && z == -5 ? AnalyticTerrainOracle.water(87, 20) : PLAIN);
        var solved = WindowHeightEnvelope.solve(RECIPE, List.of(input), terrain).getFirst();
        var projection = new ImportedRibbonProjection(solved.stations().stations(), List.of());
        assertEquals(107, projection.contract(224, 0).walkY());
        assertTrue(projection.contract(334, -5).walkY() >= 107);
        var cell = resolve(solved, terrain, 3);
        assertTrue(cell.breaks().isEmpty());
        var wall = cell.components().stream().filter(c -> c.id().kind() == SiteKind.WALL).findFirst().orElseThrow();
        var solids = new java.util.HashSet<Point3i>();
        for (var voxel : wall.voxels()) if (voxel.kind() == IntentKind.SOLID) solids.add(voxel.pos());
        for (int z = -5; z <= 5; z++) for (int y = 20; y < 107; y++)
            assertTrue(solids.contains(new Point3i(224, y, z)), "河床至马道漏填 y=" + y + " z=" + z);
    }

    @Test void wideOceanHasTwoLevelTwelveBlockArmsAndCertifiedLandingsOnDryLand() {
        var original = WindowHeightEnvelopeTest.plan(RECIPE, 0);
        var g = original.geometry();
        var waters = List.of(water(512, 532, WaterClass.NARROW), water(532, 1136, WaterClass.WIDE),
                water(1136, 1152, WaterClass.NARROW));
        var geometry = new SegmentGeometry(g.key(), g.points(), g.localSQ8(), waters, g.terminal(), g.start(),
                g.end(), g.logicalColumns(), g.degradation(), g.hash());
        var input = new SegmentPlan(geometry, original.prefix(), original.stations(), List.of(), original.hash());
        var terrain = ImportedProductionBoundaryTest.exactIndex(input, (x, z) ->
                x >= 512 && x < 1152 ? AnalyticTerrainOracle.water(63, 27) : PLAIN);
        var solved = WindowHeightEnvelope.solve(RECIPE, List.of(input), terrain).getFirst();
        for (var cell : List.of(resolve(solved, terrain, 8), resolve(solved, terrain, 17))) {
            assertTrue(cell.breaks().stream().anyMatch(b -> b.reason() == BreakReason.RIVER_WIDE
                    && b.range().equals(new ArcInterval(524 * 256L, 1140 * 256L))));
            var cap = cell.components().stream().filter(c -> c.id().kind() == SiteKind.END_CAP).findFirst().orElseThrow();
            var feet = cap.requiredRoutes().getFirst().getFirst();
            assertEquals(64, feet.y());
            assertTrue(feet.x() < 512 || feet.x() >= 1152);
            assertTrue(cap.voxels().stream().anyMatch(v -> v.part() == Part.STAIR && v.walkable()));
            var wall = cell.components().stream().filter(c -> c.id().kind() == SiteKind.WALL).findFirst().orElseThrow();
            var floors = wall.voxels().stream().filter(v -> v.walkable() && v.pos().z() == 0).toList();
            assertEquals(12, floors.size());
            assertEquals(1, floors.stream().map(v -> v.pos().y()).distinct().count());
            assertTrue(floors.getFirst().pos().y() >= 82);
            assertTrue(wall.voxels().stream().anyMatch(v -> v.pos().y() == 27 && v.part() == Part.FOUNDATION));
        }
        assertTrue(resolve(solved, terrain, 12).components().isEmpty());
    }

    private static WaterEvidence water(int from, int to, WaterClass kind) {
        long length = (to - from) * 256L;
        return new WaterEvidence(new ArcInterval(from * 256L, to * 256L), kind, length, length, 63,
                List.of(), List.of(), PlanningFixtures.HASH);
    }

    @Test void gatePrefersAnAdjacentLevelEntranceOverASmallDropAtOneStair() {
        var geometry = WindowHeightEnvelopeTest.plan(RECIPE, 0).geometry();
        var scheduler = new SiteScheduler(RECIPE);
        long nominal = scheduler.gatePositionQ8(1);
        var site = scheduler.at(new SiteId(RECIPE.wallId(), SiteKind.GATE, 1), nominal, geometry, nominal);
        var foot = ImportedGateAccess.entrance(ImportedSiteGeometry.layout(site), false);
        var search = new AdaptiveSiteSearch(RECIPE, scheduler, StructureObstacleIndex.empty(0),
                new GeometryWindow(List.of(geometry), List.of(PrefixSummaryIndex.origin())), 0, 1000 * 256L);
        try (var oracle = new AnalyticTerrainOracle((x, z) ->
                x == foot.x() && z == foot.z() ? AnalyticTerrainOracle.dry(60) : PLAIN, true)) {
            for (int i = 0; i < 200_000 && !search.done(); i++) search.advance(oracle);
        }
        assertTrue(search.done());
        var selected = search.result().stream().filter(s -> s.id().equals(site.id())).findFirst().orElseThrow();
        assertEquals(SiteState.PLANNED, selected.state());
        assertEquals(nominal + 32 * 256L, selected.globalSQ8());
    }

    @Test void gateUsesTheEntranceAndContinuesItsLowerStairToTheGround() {
        var original = WindowHeightEnvelopeTest.plan(RECIPE, 0);
        var site = new SiteScheduler(RECIPE).at(new SiteId(RECIPE.wallId(), SiteKind.GATE, 1),
                1024L * 256, original.geometry(), 1024L * 256);
        var input = new SegmentPlan(original.geometry(), original.prefix(), original.stations(), List.of(site), original.hash());
        var terrain = ImportedProductionBoundaryTest.exactIndex(input, (x, z) -> {
            if (x == 970 && z == -17) return AnalyticTerrainOracle.dry(73);
            if (x >= 968 && x <= 978 && z >= -14 && z <= -6) return AnalyticTerrainOracle.dry(58);
            return PLAIN;
        });
        var solved = WindowHeightEnvelope.solve(RECIPE, List.of(input), terrain).getFirst();
        var gate = solved.sites().getFirst();
        var layout = ImportedSiteGeometry.layout(gate);
        assertEquals(79, gate.frame().walkY());
        assertEquals(64, ImportedGateAccess.entrance(layout, true).y());
        var projection = new ImportedRibbonProjection(solved.stations().stations(), solved.sites());
        assertEquals(79, projection.contract(1081, 0).walkY());
        assertEquals(84, projection.contract(1104, 0).walkY());
        var cell = resolve(solved, terrain, 16);
        var body = cell.components().stream().filter(c -> c.id().equals(gate.id())).findFirst().orElseThrow();
        var stairs = body.voxels().stream().filter(v -> v.part() == Part.STAIR && v.walkable()).toList();
        assertEquals(9 * 9, stairs.size());
        for (int row = 0; row < 9; row++) for (int lane = 0; lane < 9; lane++) {
            var expected = new Point3i(976 - row, 63 - row / 2, -14 + lane);
            String material = row % 2 == 0 ? "minecraft:stone_bricks" : "minecraft:stone_brick_slab";
            assertTrue(stairs.stream().anyMatch(v -> v.pos().equals(expected)
                    && v.state().id().equals(material)), expected.toString());
        }
        assertEquals(58, terrain.at(970, -10).groundTopY());
    }

    private static RealizationCell resolve(SegmentPlan solved, FineHeightIndex terrain, long cell) {
        var coverage = new CoveragePlanner(3, true).prepareOwners(new PlanWindow(List.of(solved)));
        var key = new CellKey(RECIPE.recipeHash(), RECIPE.dimension(), cell);
        var fixture = new ImportedProductionPlanTest.Fixture(RECIPE, solved, null,
                new PlanningColumnProvider(terrain).columnsFor(coverage.forCell(key)));
        return ImportedProductionPlanTest.planner(RECIPE).resolve(ImportedProductionPlanTest.input(fixture, cell, List.of()));
    }

    @Test void ignoresAnOffWallPeakAndProtectsAllFifteenLayersOnTheOuterEdge() {
        var plan = WindowHeightEnvelopeTest.plan(RECIPE, 0);
        var raised = plan.stations().stations().stream().map(s ->
                new Station(s.globalSQ8(), s.point(), 345, 0)).toList();
        var input = new SegmentPlan(plan.geometry(), plan.prefix(), new StationTable(raised, List.of(),
                PlanningFixtures.HASH), List.of(), PlanningFixtures.HASH);
        var terrain = ImportedProductionBoundaryTest.exactIndex(plan, (x, z) -> {
            if (x == 400 && z == 7) return PEAK;
            if (x == 1025 && z == -5) return AnalyticTerrainOracle.dry(130);
            return PLAIN;
        });
        var solved = WindowHeightEnvelope.solve(RECIPE, List.of(input), terrain).getFirst();
        var projection = new ImportedRibbonProjection(solved.stations().stations(), List.of());
        assertEquals(84, projection.contract(400, 0).walkY(), "旧预抬和墙外尖峰均不能再抬高谷地");
        assertTrue(projection.contract(1025, -5).walkY() >= 145);
        assertTrue(projection.contract(900, 0).walkY() <= 88);
        assertEquals(List.of(solved), WindowHeightEnvelope.solve(RECIPE, List.of(solved), terrain));
        for (int x = 1; x < 2046; x++) assertTrue(Math.abs(projection.contract(x + 2, 0).walkY()
                - projection.contract(x, 0).walkY()) <= 1, "逐格投影坡度过陡 x=" + x);
        var cell = resolve(solved, terrain, 15);
        assertTrue(cell.breaks().isEmpty());
        assertTrue(cell.components().stream().flatMap(c -> c.voxels().stream())
                .anyMatch(v -> v.walkable() && v.state().id().endsWith("_stairs")));
    }

    @Test void steepApproachKeepsThePlatformAndItsStraightPortsLevel() {
        var plan = WindowHeightEnvelopeTest.plan(RECIPE, 0);
        var site = new SiteScheduler(RECIPE).at(new SiteId(RECIPE.wallId(), SiteKind.ENEMY_TOWER, 1),
                1024L * 256, plan.geometry(), 1024L * 256);
        var planner = new HeightContractPlanner(RECIPE);
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> x >= 1170 && x <= 1190 ? PEAK : PLAIN;
        var columns = new HashMap<Point2q, ColumnSample>();
        for (var p : planner.samplePoints(plan.geometry(), plan.prefix(), List.of(site)))
            columns.put(p, terrain.apply(FixedMath.floorBlock(p.xQ8()), FixedMath.floorBlock(p.zQ8())));
        var preliminary = planner.solveWithSites(plan.geometry(), plan.prefix(), List.of(site), columns);
        assertTrue(preliminary.stations().breaks().isEmpty());
        var input = new SegmentPlan(plan.geometry(), plan.prefix(), preliminary.stations(),
                new SiteScheduler(RECIPE).bindHeights(preliminary.sites(), preliminary.stations()), PlanningFixtures.HASH);
        var index = ImportedProductionBoundaryTest.exactIndex(input, terrain);
        var result = WindowHeightEnvelope.solve(RECIPE, List.of(input), index).getFirst();
        var tower = result.sites().getFirst();
        assertEquals(SiteState.PLANNED, tower.state());
        assertTrue(tower.frame().walkY() >= 206 && tower.frame().walkY() <= 212);
        for (var station : result.stations().stations()) if (ImportedSiteGeometry.levelAt(tower, station.globalSQ8()))
            assertEquals(tower.frame().walkY(), station.walkY());
    }
}
