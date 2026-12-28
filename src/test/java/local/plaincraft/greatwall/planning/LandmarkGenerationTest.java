package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.component.ImportedWallTemplate.Asset;
import local.plaincraft.greatwall.generation.CoveragePlanner;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class LandmarkGenerationTest {
    private static final WorldRecipe RECIPE = AuthoredAccessTest.recipe(WallRecipeRules.LANDMARKS);
    private static final String H = PlanningFixtures.HASH;

    @BeforeAll static void bootstrap() { ImportedProductionPlanTest.bootstrap(); }

    @Test void aCompleteDryPatrolUsesAllLandBuildingsAndClosesAtTheLastColumn() {
        var first = WindowHeightEnvelopeTest.plan(RECIPE, 0).geometry();
        var second = WindowHeightEnvelopeTest.plan(RECIPE, 1).geometry();
        var end = new Terminal(1, 2048L * 256, TerminalKind.WORLD_LIMIT);
        var last = new SegmentGeometry(second.key(), second.points(), second.localSQ8(), List.of(),
                Optional.of(end), second.start(), second.end(), 0, 0, H);
        var window = new GeometryWindow(List.of(first, last), List.of(PrefixSummaryIndex.origin(),
                PrefixSummaryIndex.reduce(PrefixSummaryIndex.origin(), first)));
        var sites = survey(window, 4096, false);
        var assets = new HashSet<Asset>();
        for (var site : sites) {
            if (site.state() == SiteState.PLANNED) assets.add(ImportedSiteGeometry.asset(site.id()));
        }
        var expected = java.util.EnumSet.allOf(Asset.class);
        expected.remove(Asset.WATER);
        assertEquals(expected, assets);
        var coast = sites.stream().filter(s -> s.id().kind() == SiteKind.COAST).findFirst().orElseThrow();
        assertEquals(4096, coast.bounds().maxXExclusive());
        assertEquals(4049, coast.bounds().minX());
    }

    private static List<SiteRecord> survey(GeometryWindow window, int length, boolean wet) {
        var scheduler = new SiteScheduler(RECIPE);
        var search = new AdaptiveSiteSearch(RECIPE, scheduler, StructureObstacleIndex.empty(0),
                window, 0, length * 256L);
        try (var terrain = new AnalyticTerrainOracle((x, z) -> wet ? water(x) : AnalyticTerrainOracle.dry(64), true)) {
            while (!search.done()) search.advance(terrain);
        }
        return scheduler.select(search.result(), 0, length * 256L);
    }

    private static ColumnSample water(int x) {
        return x >= 512 && x < 1152 ? AnalyticTerrainOracle.water(63, 18) : AnalyticTerrainOracle.dry(64);
    }

    @Test void surveyedSeaHasThreeClearChannelsAndEveryAdjacentWallColumnReachesTheBed() {
        var original = WindowHeightEnvelopeTest.plan(RECIPE, 0);
        var g = original.geometry();
        var measured = new WaterEvidence(new ArcInterval(512L * 256, 1152L * 256), WaterClass.WIDE,
                640 * 256L, 640 * 256L, 63, List.of(), List.of(), H);
        var evidence = SiteScheduler.continuousCrossing(measured);
        assertEquals(WaterClass.NARROW, evidence.classification());
        assertEquals(measured.channelWidthQ8(), evidence.channelWidthQ8());
        var unknown = new WaterEvidence(measured.crossing(), WaterClass.WIDE, 0, 640 * 256L, 63, List.of(), List.of(), H);
        assertEquals(unknown, SiteScheduler.continuousCrossing(unknown));
        var geometry = new SegmentGeometry(g.key(), g.points(), g.localSQ8(), List.of(evidence),
                g.terminal(), g.start(), g.end(), 0, 0, H);
        var sites = survey(new GeometryWindow(List.of(geometry), List.of(original.prefix())), 2048, true)
                .stream().filter(s -> s.state() == SiteState.PLANNED && s.id().kind() == SiteKind.SLUICE).toList();
        assertEquals(1, sites.size());
        var planner = new HeightContractPlanner(RECIPE);
        var columns = new HashMap<Point2q, ColumnSample>();
        for (var p : planner.samplePoints(geometry, original.prefix(), sites))
            columns.put(p, water(FixedMath.floorBlock(p.xQ8())));
        var result = planner.solveWithSites(geometry, original.prefix(), sites, columns);
        var plan = new SegmentPlan(geometry, original.prefix(), result.stations(), result.sites(), H);
        var fine = ImportedProductionBoundaryTest.exactIndex(plan, (x,z) -> water(x));
        var solved = WindowHeightEnvelope.solve(RECIPE, List.of(plan), fine).getFirst();
        var site = solved.sites().getFirst();
        assertEquals(SiteState.PLANNED, site.state());
        var layout = ImportedSiteGeometry.layout(site);
        assertEquals(63, layout.place(new Point3i(0,0,0)).y());
        var coverage = new CoveragePlanner(WallRecipeRules.LANDMARKS, true).prepareOwners(new PlanWindow(List.of(solved)));
        var solids = new HashSet<Point3i>();
        for (long cell : List.of(11L, 12L, 13L, 14L)) {
            var key = new CellKey(RECIPE.recipeHash(), RECIPE.dimension(), cell);
            var f = new ImportedProductionPlanTest.Fixture(RECIPE, solved, site,
                    new PlanningColumnProvider(fine).columnsFor(coverage.forCell(key)));
            var resolved = ImportedProductionPlanTest.planner(RECIPE).resolve(
                    ImportedProductionPlanTest.input(f, cell, List.of()));
            assertTrue(resolved.breaks().isEmpty(), resolved.breaks()::toString);
            for (var part : resolved.components()) for (var v : part.voxels())
                if (v.kind() == IntentKind.SOLID) solids.add(v.pos());
        }
        for (int x = 19; x <= 63; x++) {
            if (Math.abs(x - 41) > 7 && Math.abs(x - 41) < 12) continue;
            for (int z = 0; z <= 20; z++) for (int y = -45; y < 4; y++)
                assertFalse(solids.contains(layout.place(new Point3i(x, y, z))));
        }
        for (int y = 18; y < 78; y++) {
            assertTrue(solids.contains(new Point3i(750, y, 0)), "普通墙漏层 " + y);
            assertTrue(solids.contains(layout.place(new Point3i(31, y - 63, 10))), "水关墩漏层 " + y);
        }
    }

    @ParameterizedTest @ValueSource(ints = {0, 1, 2, 3})
    void aHillBesideTheCourtyardDoesNotRaiseThePassButAHighDoorwayDoes(int heading) {
        var site = ImportedProductionPlanTest.fixture(Asset.PASS, heading).site();
        var layout = ImportedSiteGeometry.layout(site);
        var hill = layout.place(new Point3i(18, 0, 82));
        var arch = layout.place(new Point3i(58, 0, 62));
        assertEquals(64 + WallGrade.BODY_HEIGHT, ImportedSiteHeightPolicy.platform(site, 164, RECIPE.config(),
                p -> p.equals(hill) ? 164 : 64));
        assertEquals(68 + WallGrade.BODY_HEIGHT, ImportedSiteHeightPolicy.platform(site, 164, RECIPE.config(),
                p -> p.equals(hill) ? 164 : p.equals(arch) ? 68 : 64));
    }

    @ParameterizedTest @EnumSource(value = Asset.class, names = {"PASS", "CAMP", "SIGNAL"})
    void stairsJoinNaturalGroundAndNeverPillarThePass(Asset asset) {
        var source = ImportedProductionPlanTest.fixture(asset, 0);
        var layout = ImportedSiteGeometry.layout(source.site());
        var base = layout.place(new Point3i(0,0,0)).y();
        var ground = AnalyticTerrainOracle.dry(base - 10);
        var columns = new HashMap<>(source.columns());
        var b = source.site().bounds();
        for (int x = b.minX(); x < b.maxXExclusive(); x++)
            for (int z = b.minZ() - 23; z < b.maxZExclusive() + 23; z++)
                columns.put(new Point3i(x, 0, z), new PlanningColumnView(x, z, ground));
        var f = new ImportedProductionPlanTest.Fixture(RECIPE, source.plan(), source.site(), columns);
        var cell = ImportedProductionPlanTest.planner(RECIPE).resolve(ImportedProductionPlanTest.input(f, 8, List.of()));
        var body = cell.components().stream().filter(c -> c.id().equals(source.site().id())).findFirst().orElseThrow();
        var blocks = new HashMap<Point3i,VoxelIntent>();
        for (var v : body.voxels()) assertNull(blocks.put(v.pos(), v), v.pos()::toString);
        int width = asset == Asset.PASS ? 16 : asset == Asset.CAMP ? 5 : 3;
        assertEquals(width * 21, body.voxels().stream().filter(v -> v.walkable() && v.part() == Part.STAIR).count());
        if (asset == Asset.PASS) {
            for (int z = 1; z <= 95; z++) for (int y = -10; y < 0; y++) {
                if (z >= 12 && z < 53 || z > 71 && z <= 86) continue;
                var block = blocks.get(layout.place(new Point3i(58, y, z)));
                if (block != null) assertNotEquals(Part.FOUNDATION, block.part());
            }
        }
    }

    @ParameterizedTest @ValueSource(ints = {20, 50, 100})
    void compareAnAbruptRidgeWithAReachableSlope(int rise) {
        for (boolean abrupt : List.of(true, false)) {
            var plan = WindowHeightEnvelopeTest.plan(RECIPE, 0);
            var terrain = ImportedProductionBoundaryTest.exactIndex(plan, (x,z) -> {
                int delta = abrupt ? (x >= 1024 ? rise : 0) : Math.clamp((x - 512) / 4, 0, rise);
                return AnalyticTerrainOracle.dry(64 + delta);
            });
            var solved = WindowHeightEnvelope.solve(RECIPE, List.of(plan), terrain).getFirst();
            var extras = new ArrayList<Integer>();
            for (var s : solved.stations().stations()) {
                var c = terrain.at(FixedMath.floorBlock(s.point().xQ8()), 0);
                extras.add(s.walkY() - c.groundTopY() - WallGrade.NORMAL_HEIGHT);
            }
            int max = java.util.Collections.max(extras);
            System.out.printf("LANDMARK_HEIGHT rise=%d abrupt=%s extra=%d%n", rise, abrupt, max);
            assertTrue(abrupt ? max >= rise - 7 && max <= rise - 4 : max <= 2);
        }
    }
}
