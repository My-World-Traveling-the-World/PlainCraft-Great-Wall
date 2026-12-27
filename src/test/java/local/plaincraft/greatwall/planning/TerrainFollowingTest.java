package local.plaincraft.greatwall.planning;

import java.util.HashMap;
import java.util.List;
import java.util.function.BiFunction;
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
        var coverage = new CoveragePlanner(3, true).prepareOwners(new PlanWindow(List.of(solved)));
        var key = new CellKey(RECIPE.recipeHash(), RECIPE.dimension(), 15);
        var provider = new PlanningColumnProvider(terrain);
        var fixture = new ImportedProductionPlanTest.Fixture(RECIPE, solved, null,
                provider.columnsFor(coverage.forCell(key)));
        var cell = ImportedProductionPlanTest.planner(RECIPE).resolve(
                ImportedProductionPlanTest.input(fixture, key.arcCell(), List.of()));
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
