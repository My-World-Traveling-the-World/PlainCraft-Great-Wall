package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class SluiceLayoutTest {
    private static final WorldRecipe RECIPE = AuthoredAccessTest.recipe(WallRecipeRules.WORKSTATIONS);
    private static final String HASH = PlanningFixtures.HASH;
    private static final ColumnSample LAND = AnalyticTerrainOracle.dry(64);
    private static final ColumnSample WATER = AnalyticTerrainOracle.water(63, 18);
    private final SiteScheduler scheduler = new SiteScheduler(RECIPE);

    @BeforeAll static void bootstrap() { ImportedProductionPlanTest.bootstrap(); }

    @ParameterizedTest @CsvSource({"11,0", "12,1", "383,1", "384,2", "512,2"})
    void supportedWaterUsesOnlyTheRequiredNumberOfTowers(int span, int count) {
        int start = 768, end = start + span;
        var segment = geometry(0, List.of(water(start, end)));
        var window = new GeometryWindow(List.of(segment), List.of(PrefixSummaryIndex.origin()));
        var sites = survey(window, 0, 2048, (x, z) -> x >= start && x < end ? WATER : LAND);
        var sluices = planned(sites, SiteKind.SLUICE);
        assertEquals(count, sluices.size());
        if (count == 2) {
            assertTrue(sluices.getLast().globalSQ8() - sluices.getFirst().globalSQ8() >= 258L * 256);
            assertEquals((start + end) * 256L, sluices.getFirst().globalSQ8() + sluices.getLast().globalSQ8());
        }
    }

    @Test void aGateAndPassCanMoveToTheBankWithoutTakingOverTheSluice() {
        var first = geometry(0, List.of(water(1170, 1220)));
        var second = geometry(1, List.of(water(340, 400)));
        var window = window(first, second);
        var sites = survey(window, 0, 4096, (x, z) ->
                x >= 1170 && x < 1220 || x >= 2388 && x < 2448 ? WATER : LAND);
        assertEquals(2, planned(sites, SiteKind.SLUICE).size());
        for (var kind : List.of(SiteKind.GATE, SiteKind.PASS)) {
            var gate = planned(sites, kind).getFirst();
            long original = kind == SiteKind.GATE ? 1200 : 2400;
            long move = Math.abs(gate.globalSQ8() - original * 256);
            assertTrue(move > 160L * 256 && move <= 320L * 256);
        }
    }

    @Test void aFiniteWallWithOneLakeCanScheduleAllFourteenBuildings() {
        var segments = new ArrayList<SegmentGeometry>();
        var prefixes = new ArrayList<PrefixSummary>();
        var prefix = PrefixSummaryIndex.origin();
        for (int i = 0; i < 4; i++) {
            var segment = geometry(i, i == 2 ? List.of(water(128, 640)) : List.of());
            if (i == 3) segment = new SegmentGeometry(segment.key(), segment.points(), segment.localSQ8(),
                    segment.water(), Optional.of(new Terminal(i, 2048L * 256, TerminalKind.WORLD_LIMIT)),
                    segment.start(), segment.end(), 0, 0, HASH);
            segments.add(segment);
            prefixes.add(prefix);
            prefix = PrefixSummaryIndex.reduce(prefix, segment);
        }
        var buildings = new java.util.TreeMap<Long, Asset>();
        for (int i = 0; i < 4; i++) {
            int first = Math.max(0, i - 1), end = Math.min(4, i + 2);
            var window = new GeometryWindow(segments.subList(first, end), prefixes.subList(first, end));
            var sites = survey(window, i * 2048, (i + 1) * 2048, (x, z) -> x >= 4224 && x < 4736 ? WATER : LAND);
            for (var site : sites) if (site.state() == SiteState.PLANNED)
                buildings.put(site.globalSQ8() / 256, ImportedSiteGeometry.asset(site.id()));
        }
        System.out.println("8192 " + buildings);
        var assets = EnumSet.noneOf(Asset.class);
        assets.addAll(buildings.values());
        assertEquals(EnumSet.allOf(Asset.class), assets);
        assertEquals(2, buildings.values().stream().filter(a -> a == Asset.WATER).count());
    }

    @Test void aBiomeChangeInOneRiverDoesNotProduceTwoCandidates() {
        var crossing = geometry(0, List.of(water(800, 840), water(840, 864)));
        var river = new GeometryWindow(List.of(crossing), List.of(PrefixSummaryIndex.origin()));
        var gates = planned(survey(river, 0, 2048, (x, z) -> x >= 800 && x < 864 ? WATER : LAND), SiteKind.SLUICE);
        assertEquals(1, gates.size());
        assertEquals(832L * 256, gates.getFirst().globalSQ8());
    }

    @Test void rejectedTowersOnBraidedStreamsCannotCrowdOutTheEntirePlan() {
        var streams = new ArrayList<WaterEvidence>();
        for (int x = 240; x < 1920; x += 24) streams.add(water(x, x + 12));
        var window = new GeometryWindow(List.of(geometry(0, streams)), List.of(PrefixSummaryIndex.origin()));
        var sites = survey(window, 0, 2048, (x, z) -> x >= 240 && x < 1920 && x % 24 < 12 ? WATER : LAND);
        assertFalse(planned(sites, SiteKind.SLUICE).isEmpty());
        assertEquals(1, planned(sites, SiteKind.FORT).size());
        assertTrue(sites.size() <= 64);
    }

    @ParameterizedTest @ValueSource(ints = {2032, 2048, 2064})
    void oneChannelAtTheSeamCompilesOneTowerWithBothApproaches(int center) {
        int start = center - 32, end = center + 32;
        var first = geometry(0, List.of(water(start, end)));
        var next = geometry(1, List.of(water(start - 2048, end - 2048)));
        var window = window(first, next);
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> x >= start && x < end ? WATER : LAND;
        var height = new HeightContractPlanner(RECIPE);
        var plans = new ArrayList<SegmentPlan>();
        for (int i = 0; i < 2; i++) {
            var geometry = window.segments().get(i);
            var prefix = window.prefixes().get(i);
            var ordered = i == 0 ? window : new GeometryWindow(window.segments().reversed(), window.prefixes().reversed());
            var gates = planned(survey(ordered, 2048 * i, 2048 * (i + 1), terrain), SiteKind.SLUICE);
            assertEquals(1, gates.size());
            assertEquals(center * 256L, gates.getFirst().globalSQ8());
            var columns = new HashMap<Point2q, ColumnSample>();
            for (var p : height.samplePoints(geometry, prefix, gates))
                columns.put(p, terrain.apply(FixedMath.floorBlock(p.xQ8()), FixedMath.floorBlock(p.zQ8())));
            var result = height.solveWithSites(geometry, prefix, gates, columns);
            plans.add(new SegmentPlan(geometry, prefix, result.stations(), result.sites(), HASH));
        }
        var fine = ImportedProductionBoundaryTest.exactIndex(plans.getFirst(), terrain)
                .withSupplemental(List.copyOf(ImportedProductionBoundaryTest.exactIndex(plans.getLast(), terrain).columns()));
        var solved = WindowHeightEnvelope.solve(RECIPE, plans, fine);
        var tower = solved.getFirst().sites().getFirst();
        assertEquals(SiteState.PLANNED, tower.state());
        assertEquals(tower, solved.getLast().sites().getFirst());
        var coverage = new CoveragePlanner(RECIPE.config().templateVersion(), true);
        var owners = PlanningOwnerIndex.prepare(new PlanWindow(solved), RECIPE.recipeHash(), RECIPE.dimension(), coverage);
        var planner = ImportedProductionPlanTest.planner(RECIPE);
        int built = 0;
        for (var work : owners.stream().flatMap(owner -> owner.cells().stream()).distinct().toList()) {
            long cell = work.cell().arcCell();
            if (cell < 30 || cell > 33) continue;
            var fixture = new ImportedProductionPlanTest.Fixture(RECIPE, work.plan(), tower,
                    new PlanningColumnProvider(fine).columnsFor(work.captureOwners()));
            var result = planner.resolve(ImportedProductionPlanTest.input(fixture, cell, List.of()));
            assertTrue(result.breaks().isEmpty(), result.breaks()::toString);
            for (var part : result.components()) if (part.id().kind() == SiteKind.SLUICE) built++;
        }
        assertEquals(1, built);
    }

    private static List<SiteRecord> planned(List<SiteRecord> sites, SiteKind kind) {
        return sites.stream().filter(s -> s.id().kind() == kind && s.state() == SiteState.PLANNED).toList();
    }

    private List<SiteRecord> survey(GeometryWindow window, int from, int to,
                                    BiFunction<Integer, Integer, ColumnSample> terrain) {
        var search = new AdaptiveSiteSearch(RECIPE, scheduler, StructureObstacleIndex.empty(0),
                window, from * 256L, to * 256L);
        try (var oracle = new AnalyticTerrainOracle(terrain, true)) {
            while (!search.done()) search.advance(oracle);
        }
        return scheduler.select(search.result(), from * 256L, to * 256L);
    }

    private static GeometryWindow window(SegmentGeometry first, SegmentGeometry next) {
        var start = PrefixSummaryIndex.origin();
        return new GeometryWindow(List.of(first, next), List.of(start, PrefixSummaryIndex.reduce(start, first)));
    }

    private static WaterEvidence water(int from, int to) {
        long width = (to - from) * 256L;
        return new WaterEvidence(new ArcInterval(from * 256L, to * 256L), WaterClass.NARROW, width, width,
                63, List.of(), List.of(), HASH);
    }

    private static SegmentGeometry geometry(int index, List<WaterEvidence> water) {
        var g = WindowHeightEnvelopeTest.plan(RECIPE, index).geometry();
        return new SegmentGeometry(g.key(), g.points(), g.localSQ8(), water, g.terminal(), g.start(), g.end(), 0, 0, HASH);
    }
}
