package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import local.plaincraft.greatwall.component.ImportedGateAccess;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.component.ImportedWallTemplate.Asset;
import local.plaincraft.greatwall.generation.ChunkPlanCompiler;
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
    private static final WorldRecipe RECIPE = AuthoredAccessTest.recipe(20, WallRecipeRules.POST_HOUSE_STAIRS);
    private static final String H = PlanningFixtures.HASH;

    @BeforeAll static void bootstrap() { ImportedProductionPlanTest.bootstrap(); }

    @ParameterizedTest @ValueSource(ints = {8, 9, 10, 11})
    void firstFlankAlternatesWithoutMovingExistingPatrolSlots(int version) {
        var recipe = AuthoredAccessTest.recipe(version);
        var segment = WindowHeightEnvelopeTest.plan(recipe, 0).geometry();
        var window = new GeometryWindow(List.of(segment), List.of(PrefixSummaryIndex.origin()));
        var first = new SiteScheduler(recipe).schedule(window, 0, 2048L * 256).stream()
                .filter(site -> site.globalSQ8() == 300L * 256).findFirst().orElseThrow();
        assertEquals(version == 8 ? SiteKind.LODGE : SiteKind.POST_HOUSE, first.id().kind());
        assertEquals(SiteState.PLANNED, first.state());
    }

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

    @Test void supportedDeepWaterUsesTheWholeSurveyBatchForBothWaterBuildings() {
        var g = WindowHeightEnvelopeTest.plan(RECIPE, 0).geometry();
        var water = new WaterEvidence(new ArcInterval(512L * 256, 1152L * 256), WaterClass.NARROW,
                640 * 256L, 640 * 256L, 63, List.of(), List.of(), H);
        var last = new SegmentGeometry(g.key(), g.points(), g.localSQ8(), List.of(water),
                Optional.of(new Terminal(0, 2048L * 256, TerminalKind.WORLD_LIMIT)), g.start(), g.end(), 0, 0, H);
        var window = new GeometryWindow(List.of(last), List.of(PrefixSummaryIndex.origin()));
        var scheduler = new SiteScheduler(RECIPE);
        var search = new AdaptiveSiteSearch(RECIPE, scheduler, StructureObstacleIndex.empty(0), window, 0, 2048L * 256);
        var serial = new AdaptiveSiteSearch(RECIPE, scheduler, StructureObstacleIndex.empty(0), window, 0, 2048L * 256);
        var wet = AnalyticTerrainOracle.water(63, 18);
        var dry = AnalyticTerrainOracle.dry(64);
        try (var terrain = new AnalyticTerrainOracle((x, z) -> x >= 512 && x < 1152 || x >= 1880 ? wet : dry, true);
                var memo = new ReferenceColumnMemo(65536)) {
            int batches = AdaptiveSiteSearchTest.surveyBatches(search, terrain, memo, 16);
            int columns = terrain.begun();
            System.out.printf("WATER_SURVEY batches=%d columns=%d%n", batches, columns);
            while (!serial.done()) serial.advance(terrain);
            assertEquals(serial.result(), search.result());
            for (var kind : List.of(SiteKind.COAST, SiteKind.SLUICE))
                assertTrue(search.result().stream().anyMatch(s -> s.id().kind() == kind && s.state() == SiteState.PLANNED));
            assertTrue(batches < 150, "水楼误用旱楼拒绝条件会使数千列逐个派发，实际批次 " + batches);
        }
    }

    @Test void aCrossSegmentInletStillRequiresVerifiedSupportOnThePreviousSide() {
        var first = WindowHeightEnvelopeTest.plan(RECIPE, 0).geometry();
        var second = WindowHeightEnvelopeTest.plan(RECIPE, 1);
        var gap = new WaterEvidence(new ArcInterval(2016 * 256L, 2032 * 256L), WaterClass.WIDE,
                0, 16 * 256L, 63, List.of(), List.of(), H);
        var previous = new SegmentGeometry(first.key(), first.points(), first.localSQ8(), List.of(gap),
                Optional.empty(), first.start(), first.end(), 0, 0, H);
        var g = second.geometry();
        var last = new SegmentGeometry(g.key(), g.points(), g.localSQ8(), List.of(),
                Optional.of(new Terminal(1, 52 * 256L, TerminalKind.WORLD_LIMIT)), g.start(), g.end(), 0, 0, H);
        var window = new GeometryWindow(List.of(last, previous), List.of(second.prefix(), PrefixSummaryIndex.origin()));
        var coast = survey(window, 2100, false).stream().filter(s -> s.id().kind() == SiteKind.COAST)
                .findFirst().orElseThrow();
        assertEquals(SiteState.SUPPRESSED, coast.state());
        assertEquals(Optional.of(BreakReason.NO_SUPPORT), coast.reason());
    }

    @ParameterizedTest @ValueSource(ints = {8, 24, 32, 52, 96})
    void shortLastSegmentSharesTheInletAndBuildsJustOneCoastalTower(int tail) {
        var first = WindowHeightEnvelopeTest.plan(RECIPE, 0);
        var second = WindowHeightEnvelopeTest.plan(RECIPE, 1);
        var g = second.geometry();
        var end = new Terminal(1, tail * 256L, TerminalKind.WORLD_LIMIT);
        var last = new SegmentGeometry(g.key(), g.points(), g.localSQ8(), List.of(), Optional.of(end),
                g.start(), g.end(), 0, 0, H);
        var window = new GeometryWindow(List.of(first.geometry(), last), List.of(first.prefix(), second.prefix()));
        var scheduler = new SiteScheduler(RECIPE);
        var height = new HeightContractPlanner(RECIPE);
        var plans = new ArrayList<SegmentPlan>();
        var ground = AnalyticTerrainOracle.dry(64);
        for (int i = 0; i < 2; i++) {
            var geometry = window.segments().get(i);
            var prefix = window.prefixes().get(i);
            long from = prefix.lengthBeforeQ8(), to = from + geometry.localSQ8().getLast();
            var search = new AdaptiveSiteSearch(RECIPE, scheduler, StructureObstacleIndex.empty(0), window, from, to);
            try (var oracle = new AnalyticTerrainOracle((x, z) -> ground, true)) {
                while (!search.done()) search.advance(oracle);
            }
            var sites = scheduler.select(search.result(), from, to);
            var coast = sites.stream().filter(s -> s.id().kind() == SiteKind.COAST).findFirst().orElseThrow();
            assertEquals(SiteState.PLANNED, coast.state(), "接缝两侧都要保留临海台");
            assertEquals((2048L + tail - 24) * 256, coast.globalSQ8());
            var columns = new HashMap<Point2q, ColumnSample>();
            for (var p : height.samplePoints(geometry, prefix, sites)) columns.put(p, ground);
            var solved = height.solveWithSites(geometry, prefix, sites, columns);
            plans.add(new SegmentPlan(geometry, prefix, solved.stations(),
                    scheduler.bindHeights(solved.sites(), solved.stations()), H));
        }
        var fine = ImportedProductionBoundaryTest.exactIndex(plans.getFirst(), (x, z) -> ground)
                .withSupplemental(List.copyOf(ImportedProductionBoundaryTest.exactIndex(plans.getLast(), (x, z) -> ground).columns()));
        var solved = WindowHeightEnvelope.solve(RECIPE, plans, fine);
        var inlet = solved.getFirst().sites().stream().filter(s -> s.id().kind() == SiteKind.COAST).findFirst().orElseThrow();
        assertTrue(solved.getLast().sites().contains(inlet), "两段应采用相同楼高和端面");
        var coverage = new CoveragePlanner(WallRecipeRules.LANDMARKS, true);
        var planner = ImportedProductionPlanTest.planner(RECIPE);
        var floor = new HashSet<Integer>();
        int towers = 0;
        var owners = PlanningOwnerIndex.prepare(new PlanWindow(solved), RECIPE.recipeHash(), RECIPE.dimension(), coverage);
        for (var work : owners.stream().flatMap(owner -> owner.cells().stream()).distinct().toList()) {
            long cell = work.cell().arcCell();
            if (cell < 30 || cell * 64 >= 2048 + tail) continue;
            var f = new ImportedProductionPlanTest.Fixture(RECIPE, work.plan(), inlet,
                    new PlanningColumnProvider(fine).columnsFor(work.captureOwners()));
            var result = planner.resolve(ImportedProductionPlanTest.input(f, cell, List.of()));
            assertTrue(result.breaks().stream().allMatch(b -> b.range().fromQ8() >= (2048L + tail) * 256),
                    result.breaks()::toString);
            for (var part : result.components()) {
                assertNotEquals(SiteKind.END_CAP, part.id().kind());
                if (part.id().kind() == SiteKind.COAST) towers++;
                for (var voxel : part.voxels()) if (voxel.pos().z() == 0 && voxel.walkable())
                    floor.add(voxel.pos().x());
            }
        }
        assertEquals(1, towers);
        for (int x = 2048 + tail - 100; x < 2048 + tail - 46; x++)
            assertTrue(floor.contains(x), "接缝马道缺列 X=" + x);
        if (tail == 52) {
            var seam = owners.stream().filter(o -> o.owner().x() >= 125 && o.owner().x() <= 131).toList();
            var compiler = new PlanningChunkCompiler(planner, new ChunkPlanCompiler(), fine, List.of());
            var output = new HashMap<ChunkKey, ChunkWritePlan>();
            assertEquals(seam.size(), compiler.compileOwners(seam, RECIPE.recipeHash(), null, 3, 2,
                    p -> assertNull(output.put(p.owner(), p))));
            var built = new HashSet<Integer>();
            for (var chunk : output.values()) for (var v : chunk.voxels()) {
                assertNotEquals(SiteKind.END_CAP, v.component().kind());
                if (v.pos().z() == 0 && v.walkable()) built.add(v.pos().x());
            }
            for (int x = 2000; x <= 2053; x++) assertTrue(built.contains(x), "区块裁剪后接缝缺列 X=" + x);
            assertTrue(output.values().stream().flatMap(p -> p.voxels().stream())
                    .anyMatch(v -> v.component().equals(inlet.id()) && v.pos().x() == 2099));
        }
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

    @ParameterizedTest @EnumSource(value = Asset.class, names = {"PASS", "CAMP", "SIGNAL", "POST_HOUSE"})
    void stairsJoinNaturalGroundAndNeverPillarThePass(Asset asset) {
        var source = ImportedProductionPlanTest.fixture(asset, 0, RECIPE.config().templateVersion());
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
        int width = asset == Asset.PASS ? 16 : asset == Asset.SIGNAL ? 3 : 5;
        assertEquals(width * 21, body.voxels().stream().filter(v -> v.walkable() && v.part() == Part.STAIR).count());
        if (asset == Asset.PASS) {
            for (int z = 1; z <= 95; z++) for (int y = -10; y < 0; y++) {
                if (z >= 12 && z < 53 || z > 71 && z <= 86) continue;
                var block = blocks.get(layout.place(new Point3i(58, y, z)));
                if (block != null) assertNotEquals(Part.FOUNDATION, block.part());
            }
        }
    }

    @ParameterizedTest @EnumSource(value = Asset.class, names = {"PASS", "ENEMY_TOWER"})
    void onlyProtectionInsideTheLandingOrTreadStopsTheFlight(Asset asset) {
        var recipe = AuthoredAccessTest.recipe(WallRecipeRules.WORKSTATIONS);
        var source = ImportedProductionPlanTest.fixture(asset, 0, recipe.config().templateVersion());
        var layout = ImportedSiteGeometry.layout(source.site());
        int base = layout.place(new Point3i(0, 0, 0)).y();
        var columns = new HashMap<>(source.columns());
        var drop = AnalyticTerrainOracle.dry(base - 4);
        // 关城南梯两列分别保护券下空腔、首级踏步。敌楼东梯分别保护平台上第三格、第二格。
        boolean pass = asset == Asset.PASS;
        var outside = layout.place(pass ? new Point3i(58, -1, 87) : new Point3i(66, 2, 6));
        var conflict = layout.place(pass ? new Point3i(59, 0, 87) : new Point3i(66, 1, 7));
        var next = layout.place(pass ? new Point3i(58, -1, 88) : new Point3i(67, -1, 6));
        var blocked = layout.place(pass ? new Point3i(59, -1, 88) : new Point3i(67, -1, 7));
        for (var p : List.of(outside, conflict, next, blocked)) {
            // 敌楼转身平台仍与门槛齐平，向外一步才是陡坎。
            var ground = !pass && (p.equals(outside) || p.equals(conflict)) ? AnalyticTerrainOracle.dry(base) : drop;
            columns.put(new Point3i(p.x(), 0, p.z()), new PlanningColumnView(p.x(), p.z(), ground));
        }
        var protection = List.of(outside, conflict).stream()
                .map(p -> new Bounds(p.x(), p.y(), p.z(), p.x() + 1, p.y() + 1, p.z() + 1)).toList();
        var fixture = new ImportedProductionPlanTest.Fixture(recipe, source.plan(), source.site(), columns);
        var input = ImportedProductionPlanTest.input(fixture, 8, protection);
        var body = ImportedProductionPlanTest.planner(recipe).resolve(input).components().stream()
                .filter(c -> c.id().equals(source.site().id())).findFirst().orElseThrow();
        assertTrue(body.voxels().stream().anyMatch(v -> v.walkable() && v.part() == Part.STAIR && v.pos().equals(next)));
        assertTrue(body.voxels().stream().noneMatch(v -> v.pos().equals(blocked)
                || v.pos().equals(outside) || v.pos().equals(conflict)));
    }

    @ParameterizedTest @ValueSource(ints = {0, 3, 6, 10})
    void postHouseHasFiveIndependentLandingLanes(int rise) {
        for (int turn = 0; turn < 4; turn++) {
            var source = ImportedProductionPlanTest.fixture(Asset.POST_HOUSE, turn, WallRecipeRules.POST_HOUSE_STAIRS);
            var layout = ImportedSiteGeometry.layout(source.site());
            var base = layout.place(new Point3i(32, 0, 53)).y();
            var survey = ImportedGateAccess.survey(source.site(), source.plan().stations().stations(),
                    List.of(source.site()), WallRecipeRules.POST_HOUSE_STAIRS, RECIPE.bounds(),
                    p -> new PlanningColumnView(p.x(), p.z(), AnalyticTerrainOracle.dry(base - rise)));
            assertTrue(survey.missing().isEmpty());
            var steps = new HashMap<Point3i, Boolean>();
            for (var tread : survey.treads()) {
                assertNull(steps.put(tread.floor(), tread.slab()));
            }
            assertEquals(7 * (rise * 2 + 1), steps.size());
            for (int row = 1; row <= 2 * rise + 1; row++) {
                for (int x = 29; x <= 35; x++) {
                    int edge = x == 29 || x == 35 ? 1 : 0;
                    var pos = layout.place(new Point3i(x, edge - row / 2, 53 + row));
                    assertEquals(row % 2 == 1, steps.get(pos), pos::toString);
                }
            }
        }
    }

    @ParameterizedTest @ValueSource(ints = {20, 50, 100})
    void chooseAnAccessibleContourBeforeTheCliffAndKeepAnUnavoidablePass(int rise) {
        int direction = rise == 50 ? -1 : 1;
        for (var mode : List.of("slope", "spur", "closed")) {
            BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> {
                int u = x - RECIPE.axis().origin().x();
                int delta = switch (mode) {
                    // 整段都有高差，只有侧面的自然斜坡可免去崖脚填基。
                    case "slope" -> z * direction >= 144 ? Math.clamp((u - 1024 + rise * 2) / 4, 0, rise)
                            : u >= 1024 ? rise : 0;
                    // 山脊只在粗网两行之间出现，八格中线调查可提前发现。
                    case "spur" -> u >= 1016 && u < 1032 && Math.abs(z) < 116 ? rise : 0;
                    default -> u >= 1024 ? rise : 0;
                };
                return AnalyticTerrainOracle.dry(64 + delta);
            };
            var ridge = new RidgePlanner(RECIPE, new AnchorField(RECIPE));
            RouteShape route;
            int calls;
            try (var oracle = new AnalyticTerrainOracle(terrain, true)) {
                var cursor = ridge.begin(new SegmentKey(RECIPE.recipeHash(), RECIPE.dimension(), 0), oracle);
                while (ridge.advance(cursor, 512) != WorkState.DONE) { }
                route = ridge.finish(cursor);
                calls = oracle.begun();
            }
            var geometry = new SegmentGeometry(route.key(), route.points(), route.localSQ8(), List.of(), Optional.empty(),
                    route.start(), route.end(), route.searchColumns() + route.boundaryColumns(), route.degradation(), H);
            var height = new HeightContractPlanner(RECIPE);
            var prefix = PrefixSummaryIndex.origin();
            var columns = new HashMap<Point2q, ColumnSample>();
            for (var p : height.samplePoints(geometry, prefix, List.of()))
                columns.put(p, terrain.apply(FixedMath.floorBlock(p.xQ8()), FixedMath.floorBlock(p.zQ8())));
            var plan = new SegmentPlan(geometry, prefix, height.solve(geometry, prefix, List.of(), columns), List.of(), H);
            var fine = ImportedProductionBoundaryTest.exactIndex(plan, terrain);
            var solved = WindowHeightEnvelope.solve(RECIPE, List.of(plan), fine).getFirst();
            int max = 0, previous = -1;
            for (var station : solved.stations().stations()) {
                var ground = fine.at(FixedMath.floorBlock(station.point().xQ8()), FixedMath.floorBlock(station.point().zQ8()));
                max = Math.max(max, station.walkY() - ground.groundTopY() - WallGrade.NORMAL_HEIGHT);
                if (previous >= 0) assertTrue(Math.abs(previous - station.walkY()) <= 2);
                previous = station.walkY();
            }
            System.out.printf("CONTOUR mode=%s rise=%d extra=%d calls=%d length=%.2f%n",
                    mode, rise, max, calls, route.localSQ8().getLast() / 256.0);
            assertTrue(solved.stations().breaks().isEmpty());
            assertEquals(2049, route.points().size());
            assertTrue(calls < 5200, "绕行应复用原网格和断面，实际取样 " + calls);
            assertTrue(mode.equals("closed") ? max <= rise - 4 : max <= 2, mode + " 垫高 " + max);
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
