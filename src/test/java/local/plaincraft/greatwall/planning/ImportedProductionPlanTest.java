package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import local.plaincraft.greatwall.component.*;
import local.plaincraft.greatwall.component.ImportedWallTemplate.Asset;
import local.plaincraft.greatwall.generation.ChunkPlanCompiler;
import local.plaincraft.greatwall.generation.CoveragePlanner;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.geometry.ArcLength;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.HydrologyClassifier;
import local.plaincraft.greatwall.terrain.RealizationPlanner;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.*;

class ImportedProductionPlanTest {
    static final String H = PlanningFixtures.HASH;
    record Fixture(WorldRecipe recipe, SegmentPlan plan, SiteRecord site, Map<Point3i, SurfaceProbe.ColumnView> columns) {}

    @BeforeAll static void bootstrap() { SharedConstants.tryDetectVersion(); Bootstrap.bootStrap(); }

    @Test void intactRecipeKeepsAuthoredWalkwayWhereLegacyMakesARuin() {
        var base = fixture(Asset.GATE, 0);
        var original = base.plan();
        // 去掉楼体，避免接口两侧原本就强制完好的规则遮住破坏反例。
        var ribbon = new SegmentPlan(original.geometry(), original.prefix(), original.stations(), List.of(), original.hash());
        var legacy = new Fixture(base.recipe(), ribbon, null, base.columns());
        var intact = new Fixture(ImportedSiteScheduleTest.recipe(3), ribbon, null, base.columns());
        var v2 = planner(legacy.recipe());
        long cell = -1;
        for (long candidate = 1; candidate < 12; candidate++) {
            long middle = candidate * 64L * 256 + 32L * 256;
            if (v2.resolve(input(legacy, candidate, List.of())).breaks().stream()
                    .anyMatch(b -> b.reason() == BreakReason.BURIED
                            && b.range().fromQ8() <= middle && middle < b.range().toQ8())) {
                cell = candidate;
                break;
            }
        }
        assertTrue(cell > 0, "旧配方必须先复现实际马道被截的单元");
        var result = planner(intact.recipe()).resolve(input(intact, cell, List.of()));
        assertTrue(result.breaks().stream().noneMatch(b -> b.reason() == BreakReason.BURIED));
        var wall = result.components().stream().filter(c -> c.id().kind() == SiteKind.WALL).findFirst().orElseThrow();
        assertTrue(wall.voxels().stream().filter(v -> v.part() == Part.FLOOR).count() > 300,
                "真实模板墙必须恢复足量马道方块");
        assertTrue(wall.voxels().stream().anyMatch(v -> v.part() == Part.PARAPET));
    }

    @Test void waterGateBuildsOnShortWaterAndWideWaterLeavesBothBanks() {
        var recipe = AdaptiveSiteSearchTest.recipe();
        var stations = new ArrayList<Station>();
        for (int x = 0; x <= 384; x += 4)
            stations.add(new Station(x * 256L, new Point2q(x * 256L + 128, 128), 84, 0));
        var shortWater = new WaterEvidence(new ArcInterval(84 * 256L, 98 * 256L),
                WaterClass.NARROW, 14 * 256L, 14 * 256L, 63,
                List.of(new Point3i(83, 63, 0), new Point3i(98, 63, 0)),
                List.of(new Point3i(88, 58, 0), new Point3i(94, 58, 0)), H);
        var wideWater = new WaterEvidence(new ArcInterval(176 * 256L, 231 * 256L),
                WaterClass.WIDE, 0, 55 * 256L, 63, List.of(), List.of(), H);
        var a = stations.getFirst().point();
        var b = stations.getLast().point();
        var geometry = new SegmentGeometry(new SegmentKey(recipe.recipeHash(), recipe.dimension(), 0),
                List.of(a, b), List.of(0L, 384 * 256L), List.of(shortWater, wideWater), Optional.empty(),
                new Boundary(0, a, 84, H), new Boundary(1, b, 84, H), 0, 0, H);
        var ribbon = new SegmentPlan(geometry, PrefixSummaryIndex.origin(), new StationTable(stations, List.of(), H),
                List.of(), H);
        // 接入正式窄带采样和区块取证，核对水门及收口范围的列覆盖。
        var index = ImportedProductionBoundaryTest.exactIndex(ribbon, (x, z) ->
                x >= 84 && x < 98 || x >= 176 && x < 231
                        ? AnalyticTerrainOracle.water(63, 58) : AnalyticTerrainOracle.dry(64));
        var coverage = new CoveragePlanner(3, true).prepareOwners(new PlanWindow(List.of(ribbon)));
        var provider = new PlanningColumnProvider(index);
        var planner = planner(recipe);
        java.util.function.LongFunction<RealizationCell> resolve = arc -> {
            var cell = new CellKey(recipe.recipeHash(), recipe.dimension(), arc);
            return planner.resolve(input(new Fixture(recipe, ribbon, null, provider.columnsFor(coverage.forCell(cell))), arc, List.of()));
        };
        var cross = resolve.apply(1);
        var gate = cross.components().stream().filter(c -> c.id().kind() == SiteKind.WATER_GATE).findFirst().orElseThrow();
        // 短水的地面不是假设在桥下平地：真实构件必须既有马道也保住水源。
        assertTrue(gate.voxels().stream().anyMatch(v -> v.part() == Part.FLOOR));
        assertTrue(gate.voxels().stream().anyMatch(v -> v.state().id().equals("minecraft:water")));
        var left = resolve.apply(2);
        var right = resolve.apply(4);
        // 两岸都要有实体收口，光看到附近仍有墙无法抓住收口漏采。
        for (var bank : List.of(left, resolve.apply(3))) {
            var cap = bank.components().stream().filter(c -> c.id().kind() == SiteKind.END_CAP).findFirst().orElseThrow();
            assertTrue(cap.voxels().stream().anyMatch(v -> v.part() == Part.FLOOR), "收口必须有马道");
        }
        assertTrue(left.breaks().stream().anyMatch(g -> g.reason() == BreakReason.RIVER_WIDE && g.range().equals(wideWater.crossing())));
        var placed = java.util.stream.Stream.concat(left.components().stream(), right.components().stream())
                .filter(c -> c.id().kind() == SiteKind.WALL)
                .flatMap(c -> c.voxels().stream()).filter(v -> v.part() == Part.FLOOR).toList();
        assertTrue(placed.stream().anyMatch(v -> v.pos().x() < 176));
        assertTrue(placed.stream().anyMatch(v -> v.pos().x() > 231));
        assertFalse(placed.stream().anyMatch(v -> v.pos().x() >= 176 && v.pos().x() < 231));
    }

    @Test void measuredOceanOverTheLimitLeavesTwelveBlocksOfWallOnEachShore() {
        var recipe = AuthoredAccessTest.recipe(WallRecipeRules.WORKSTATIONS);
        var original = WindowHeightEnvelopeTest.plan(recipe, 0);
        var g = original.geometry();
        var sea = new WaterEvidence(new ArcInterval(512L * 256, 1025L * 256), WaterClass.WIDE,
                513L * 256, 513L * 256, 63, List.of(), List.of(), H);
        var geometry = new SegmentGeometry(g.key(), g.points(), g.localSQ8(), List.of(sea), g.terminal(),
                g.start(), g.end(), 0, 0, H);
        var plan = new SegmentPlan(geometry, original.prefix(), original.stations(), List.of(), H);
        var wet = AnalyticTerrainOracle.water(63, 30);
        var dry = AnalyticTerrainOracle.dry(64);
        var index = ImportedProductionBoundaryTest.exactIndex(plan, (x, z) -> x >= 512 && x < 1025 ? wet : dry);
        var solved = WindowHeightEnvelope.solve(recipe, List.of(plan), index).getFirst();
        var coverage = new CoveragePlanner(recipe.config().templateVersion(), true)
                .prepareOwners(new PlanWindow(List.of(solved)));
        var provider = new PlanningColumnProvider(index);
        var planner = planner(recipe);
        var walk = new HashSet<Integer>();
        var gap = new ArcInterval(524L * 256, 1013L * 256);
        for (long cell : List.of(7L, 8L, 12L, 15L, 16L)) {
            var key = new CellKey(recipe.recipeHash(), recipe.dimension(), cell);
            var fixture = new Fixture(recipe, solved, null, provider.columnsFor(coverage.forCell(key)));
            var built = planner.resolve(input(fixture, cell, List.of()));
            assertTrue(built.breaks().stream().anyMatch(b -> b.reason() == BreakReason.RIVER_WIDE
                    && b.range().equals(gap)), built.breaks()::toString);
            for (var component : built.components()) for (var voxel : component.voxels())
                if (voxel.walkable() && voxel.pos().z() == 0) walk.add(voxel.pos().x());
        }
        for (int x = 511; x < 524; x++) assertTrue(walk.contains(x), "进海端缺列 " + x);
        for (int x = 1013; x <= 1025; x++) assertTrue(walk.contains(x), "出海端缺列 " + x);
        assertTrue(walk.stream().noneMatch(x -> x >= 524 && x < 1013), "中央断口仍有马道");
    }

    @Test void overlappingOceanSurveysLeaveNoFalseShoreAtTheSeamOrEitherSurveyEdge() {
        var recipe = AuthoredAccessTest.recipe(WallRecipeRules.WORKSTATIONS);
        var routes = new ArrayList<RouteShape>();
        for (int i = 0; i < 2; i++) {
            var g = WindowHeightEnvelopeTest.plan(recipe, i).geometry();
            var points = new ArrayList<Point2q>();
            for (int x = 2048 * i; x <= 2048 * (i + 1); x++) points.add(new Point2q(x * 256L + 128, 128));
            routes.add(new RouteShape(g.key(), points, ArcLength.accumulate(points), g.start(), g.end(), 0, 0, 0, H));
        }
        var sea = new ColumnSample(30, java.util.OptionalInt.of(63), java.util.OptionalInt.of(30),
                "minecraft:ocean", Quality.REFERENCE, false, AnalyticTerrainOracle.stoneSupport());
        var classifier = HydrologyClassifier.withOceanCrossingLimit(512, 0);
        var plans = new ArrayList<SegmentPlan>();
        try (var oracle = new AnalyticTerrainOracle((x, z) -> x >= 1100 && x < 3000 ? sea : AnalyticTerrainOracle.dry(64), true)) {
            for (int i = 0; i < 2; i++) {
                var route = routes.get(i);
                var neighborhood = new RouteNeighborhood(route, i == 0 ? Optional.empty() : Optional.of(routes.getFirst()),
                        i == 0 ? Optional.of(routes.getLast()) : Optional.empty());
                var cursor = classifier.begin(neighborhood, oracle, 24000, true);
                while (!cursor.done()) classifier.advance(cursor, 256);
                var water = classifier.finish(cursor);
                assertEquals(1, water.size());
                assertEquals(WaterClass.WIDE, water.getFirst().classification());
                assertTrue(water.getFirst().crossingSpanQ8() < 1900L * 256, "两个窗口只能各看到一侧海岸");
                var g = new SegmentGeometry(route.key(), route.points(), route.localSQ8(), water, Optional.empty(),
                        route.start(), route.end(), 0, 0, H);
                var original = WindowHeightEnvelopeTest.plan(recipe, i);
                plans.add(new SegmentPlan(g, original.prefix(), original.stations(), List.of(), H));
            }
        }
        var planner = planner(recipe);
        var window = new PlanWindow(plans);
        var gap = new BreakInterval(new ArcInterval(1112L * 256, 2988L * 256), BreakReason.RIVER_WIDE, BreakScope.PLANNED);
        for (long cell : List.of(23L, 24L, 31L, 32L, 39L, 40L)) {
            var key = new CellKey(recipe.recipeHash(), recipe.dimension(), cell);
            var built = planner.resolve(new RealizationPlanner.Input(key, window, Map.of(), Map.of(), List.of(), Map.of(), 0, H));
            assertEquals(List.of(gap), built.breaks());
            assertTrue(built.components().isEmpty(), "海中虚构了入水墙或端帽 " + cell);
        }
    }

    @ParameterizedTest @EnumSource(Asset.class)
    void productionRealizationKeepsEveryBodyAndConnectsBothActualEnds(Asset asset) {
        for (int orientation = 0; orientation < 4; orientation++) {
            var f = fixture(asset, orientation);
            var planner = planner(f.recipe());
            var layout = ImportedSiteGeometry.layout(f.site());
            var components = new HashMap<SiteId, ComponentVoxels>();
            var touched = new HashSet<Long>();
            touched.add(Math.floorDiv(f.site().globalSQ8(), 64L * 256));
            for (int p = 0; p < layout.ports().size(); p++) {
                long arc = ImportedSiteGeometry.portArc(f.site(), p);
                for (int delta : new int[] {-4, -1, 0, 1, 4}) if (arc + delta * 256L >= 0)
                    touched.add(Math.floorDiv(arc + delta * 256L, 64L * 256));
            }
            for (long cell : touched) {
                var resolved = planner.resolve(input(f, cell, List.of()));
                for (var c : resolved.components()) components.put(c.id(), c);
            }
            var body = components.get(f.site().id());
            assertNotNull(body, "必须走正式实现器生成整座楼，不能用独立模板编译器冒充接线");
            int courtyard = asset == Asset.PASS ? 11 * 19 : 0;
            var template = asset.template(f.recipe().config().templateVersion());
            assertEquals(template.cells().size() + courtyard, body.voxels().stream()
                    .filter(v -> v.kind() == IntentKind.SOLID && v.part() != Part.FOUNDATION).count());
            assertEquals(template.cells().stream().filter(c -> c.entity() != null).count(), body.blockEntities().size());
            if (asset == Asset.ENEMY_TOWER) {
                assertEquals(3, body.spawnSlots().size(), "替换楼体不能丢掉三个驻军点");
                assertEquals(3, body.spawnSlots().stream().map(SpawnSlot::feet).distinct().count());
                for (var slot : body.spawnSlots()) assertTrue(body.requiredRoutes().getFirst().contains(slot.feet()));
            }
            if (asset == Asset.BEACON) {
                var fires = body.blockEntities().stream().filter(e -> e.type().equals("minecraft:campfire")).toList();
                assertFalse(fires.isEmpty(), "真实烽火不能是只有空列表的身份断言");
                assertEquals(fires.size(), fires.stream().map(e -> e.fields().get("firepitOrdinal")).distinct().count());
                for (var fire : fires) assertEquals(body.id().wallId(), fire.fields().get("beaconWall"));
            }
            var blocks = new HashMap<Point3i, VoxelIntent>();
            for (var c : components.values()) for (var v : c.voxels()) blocks.put(v.pos(), v);
            assertTrue(components.values().stream().anyMatch(c -> c.id().kind() == SiteKind.WALL && !c.voxels().isEmpty()));
            for (var port : layout.ports()) {
                for (int step = 0; step <= 4; step++) {
                    var feet = port.cell(step, 0, 0);
                    var floor = blocks.get(new Point3i(feet.x(), feet.y() - 1, feet.z()));
                    assertNotNull(floor, "建筑接口到墙的第一格不能空: " + asset + " " + orientation + " step=" + step + " " + feet
                            + " ports=" + layout.ports() + " components=" + components.keySet());
                    assertTrue(floor.walkable(), "两侧必须保留真实可走底板: " + feet);
                    for (int t : new int[] {-5, 5}) assertEquals("minecraft:quartz_block",
                            blocks.get(port.cell(step, t, -1)).state().id(), "石英腰线必须逐列齐平");
                }
                for (int step = 1; step <= 3; step++) assertEquals("minecraft:stone_brick_stairs",
                        blocks.get(port.cell(step, 5, 2)).state().id(), "端面缺之后从三列垛起步");
                var gap = blocks.get(port.cell(4, 5, 2));
                assertTrue(gap == null || gap.kind() == IntentKind.OWNED_VOID, "四列循环末尾必须留缺");
            }
            // 对实际区块计划也做核对，防止整件有体素但裁切/实体匹配把它全丢掉。
            var port = layout.ports().getFirst();
            var point = port.cell(1, 0, -1);
            var owner = new ChunkKey(f.recipe().dimension(), Math.floorDiv(point.x(), 16), Math.floorDiv(point.z(), 16));
            var before = new HashMap<Point3i, String>();
            for (var v : blocks.values()) before.put(v.pos(), "minecraft:air{}:fluid=minecraft:empty:be=false");
            var cell = new RealizationCell(new CellKey(f.recipe().recipeHash(), f.recipe().dimension(), 0), List.of(),
                    List.copyOf(components.values()), H, 0, H, H);
            var chunk = new ChunkPlanCompiler().compile(owner, f.recipe().recipeHash(), List.of(cell), before);
            assertTrue(chunk.voxels().stream().anyMatch(v -> v.pos().equals(point) && v.walkable()));
            for (var v : chunk.voxels()) if (v.component().equals(body.id()))
                assertEquals(blocks.get(v.pos()).state(), v.state(), "区块编译不能重新塑形实物的楼梯");
            assertTrue(new CoveragePlanner(f.recipe().config().templateVersion()).realizationOwners(new CellKey(f.recipe().recipeHash(), f.recipe().dimension(),
                    Math.floorDiv(f.site().globalSQ8(), 64L * 256)), new PlanWindow(List.of(f.plan()))).contains(owner));
        }
    }

    private static Fixture flatWall() {
        var recipe = AdaptiveSiteSearchTest.recipe();
        var columns = new HashMap<Point3i, SurfaceProbe.ColumnView>();
        for (int x = 1024; x < 1088; x++)
            for (int z = -5; z <= 5; z++) columns.put(new Point3i(x, 0, z), flat());
        return new Fixture(recipe, WindowHeightEnvelopeTest.plan(recipe, 0), null, columns);
    }

    @Test void exactWallEvidenceNeedsBothParapetsButNoUnusedMargin() {
        var f = flatWall();
        var planner = planner(f.recipe());
        var complete = input(f, 16, List.of());
        assertTrue(planner.inspectBreaks(complete).isEmpty());
        var floors = planner.resolve(complete).components().stream().flatMap(c -> c.voxels().stream())
                .filter(VoxelIntent::walkable).count();
        assertEquals(64 * 9, floors);

        f.columns().remove(new Point3i(1055, 0, 5));
        var failure = assertThrows(WallFailure.class, () -> planner.inspectBreaks(input(f, 16, List.of())));
        assertEquals(FailureCode.T0_MISSING, failure.code());
    }

    @Test void clearTwoBlockWalkwayUnderAnOverhangKeepsTheWallIntact() {
        var f = flatWall();
        var planner = planner(f.recipe());
        var clear = input(f, 16, List.of(new Bounds(1055, 86, -5, 1056, 87, 5),
                new Bounds(1055, 85, 5, 1056, 86, 6)));
        assertTrue(planner.inspectBreaks(clear).isEmpty());
        var body = planner.resolve(clear).components().getFirst();
        assertTrue(body.voxels().stream().anyMatch(v -> v.walkable() && v.pos().equals(new Point3i(1055, 83, 0))));
        assertTrue(body.voxels().stream().noneMatch(v -> v.pos().equals(new Point3i(1055, 86, 0))));
        var blocked = input(f, 16, List.of(new Bounds(1055, 85, 0, 1056, 86, 1)));
        assertTrue(planner.inspectBreaks(blocked).stream().anyMatch(g -> g.reason() == BreakReason.STRUCTURE_CONFLICT));
        var merlon = input(f, 16, List.of(new Bounds(1056, 86, 5, 1057, 87, 6)));
        assertTrue(planner.inspectBreaks(merlon).stream().anyMatch(g -> g.reason() == BreakReason.STRUCTURE_CONFLICT));
    }

    @Test void deepFoundationConflictAtOuterParapetCutsOnlyItsLocalWallAndKeepsBothSides() {
        var recipe = AdaptiveSiteSearchTest.recipe();
        var plan = WindowHeightEnvelopeTest.plan(recipe, 0);
        var fine = new ArrayList<WallFinePlanner.FineColumn>();
        for (int x = 800; x <= 1260; x++) for (int z = -8; z <= 8; z++)
            fine.add(new WallFinePlanner.FineColumn(x, z, 0, AnalyticTerrainOracle.dry(64)));
        var cell = new CellKey(recipe.recipeHash(), recipe.dimension(), 16);
        var window = new PlanWindow(List.of(plan));
        var coverage = new CoveragePlanner(3, true).prepareOwners(window);
        var provider = new PlanningColumnProvider(FineHeightIndex.of(fine, true));
        var columns = new HashMap<>(provider.columnsFor(coverage.forCell(cell)));
        var open = new Fixture(recipe, plan, null, columns);
        var planner = planner(recipe);
        var control = planner.resolve(input(open, 16, List.of()));
        var ribbon = new ImportedRibbonProjection(plan.stations().stations(), List.of());
        // 从本来可建的真实外侧墙选一列，避免夹具从第一步起就不合法。
        var hit = control.components().stream().filter(c -> c.id().kind() == SiteKind.WALL)
                .flatMap(c -> c.voxels().stream()).filter(v -> {
                    var c = ribbon.contract(v.pos().x(), v.pos().z());
                    return c.lateralCell() == 5 && v.pos().x() == 1055;
                }).findFirst().orElseThrow().pos();
        var contract = ribbon.contract(hit.x(), hit.z());
        int y = contract.walkY()-45;
        var col = new Point3i(hit.x(), 0, hit.z());
        columns.put(col, new PlanningColumnView(col.x(), col.z(), AnalyticTerrainOracle.dry(y-2)));
        var obstacles = List.of(new Bounds(hit.x(), y, hit.z(), hit.x()+1, y+1, hit.z()+1));
        var disputed = input(open, 16, obstacles);
        var gaps = planner.inspectBreaks(disputed);
        assertTrue(gaps.stream().anyMatch(g -> g.reason() == BreakReason.STRUCTURE_CONFLICT
                && g.range().fromQ8() <= contract.globalSQ8() && g.range().toQ8() > contract.globalSQ8()));
        var result = planner.resolve(disputed);
        var wall = result.components().stream().filter(c -> c.id().kind() == SiteKind.WALL).findFirst().orElseThrow();
        assertTrue(wall.voxels().stream().noneMatch(v -> v.pos().equals(new Point3i(hit.x(), y, hit.z()))));
        var floors = wall.voxels().stream().filter(VoxelIntent::walkable)
                .map(v -> ribbon.contract(v.pos().x(), v.pos().z()).globalSQ8()).toList();
        assertTrue(floors.stream().anyMatch(s -> s < 1034L*256), "冲突前仍要有真实马道");
        assertTrue(floors.stream().anyMatch(s -> s > 1078L*256), "冲突后仍要有真实马道");
    }

    @Test void importedTowerOnlyRequiresColumnsUsedByItsActualBodyAndFoundation() {
        var f = fixture(Asset.PASS, 0);
        var planner = planner(f.recipe());
        var body = planner.resolve(input(f, 8, List.of())).components().stream()
                .filter(c -> c.id().equals(f.site().id())).findFirst().orElseThrow();
        var used = new HashSet<Point3i>();
        for (var v : body.voxels()) used.add(new Point3i(v.pos().x(), 0, v.pos().z()));
        var box = ImportedSiteGeometry.bounds(f.site());
        var columns = new HashMap<>(f.columns());
        boolean hasUnused = columns.keySet().removeIf(p -> p.x() >= box.minX() && p.x() < box.maxXExclusive()
                && p.z() >= box.minZ() && p.z() < box.maxZExclusive() && !used.contains(p));
        assertTrue(hasUnused, "关城范围内应有空白列");
        var sparse = new Fixture(f.recipe(), f.plan(), f.site(), columns);
        var retained = planner.resolve(input(sparse, 8, List.of())).components().stream()
                .filter(c -> c.id().equals(f.site().id())).findFirst().orElseThrow();
        assertEquals(body.hash(), retained.hash());
        columns.remove(used.iterator().next());
        assertTrue(planner.resolve(input(sparse, 8, List.of())).components().stream()
                .noneMatch(c -> c.id().equals(f.site().id())));
    }

    @Test void actualRoofProtectionRejectsTheWholeBuildingWithAReason() {
        var f = fixture(Asset.GATE, 0);
        var body = planner(f.recipe()).resolve(input(f, 8, List.of())).components().stream()
                .filter(c -> c.id().equals(f.site().id())).findFirst().orElseThrow();
        var roof = body.voxels().stream().filter(v -> v.kind() == IntentKind.SOLID)
                .max(java.util.Comparator.comparingInt(v -> v.pos().y())).orElseThrow().pos();
        var blocked = planner(f.recipe()).resolve(input(f, 8,
                List.of(new Bounds(roof.x(), roof.y(), roof.z(), roof.x() + 1, roof.y() + 1, roof.z() + 1))));
        assertTrue(blocked.components().stream().noneMatch(c -> c.id().equals(f.site().id())));
        assertTrue(blocked.breaks().stream().anyMatch(b -> b.reason() == BreakReason.CONFLICT),
                "拒绝必须保留原因，不能伪装成这里没有建筑");
    }

    @Test void highestInteriorColumnRaisesTheWholeBuildingAndKeepsTheDoorVoid() {
        var f = fixture(Asset.GATE, 0);
        var height = new HeightContractPlanner(f.recipe());
        var provisional = f.site();
        var samples = new HashMap<Point2q, ColumnSample>();
        for (var p : height.samplePoints(f.plan().geometry(), f.plan().prefix(), List.of(provisional)))
            samples.put(p, AnalyticTerrainOracle.dry(64));
        var b = provisional.bounds();
        var interior = new Point2q((b.minX() + 17L) * 256 + 128, (b.minZ() + 7L) * 256 + 128);
        assertTrue(samples.containsKey(interior), "必须采模板内部，不仅采九个代表点");
        samples.put(interior, AnalyticTerrainOracle.dry(89));
        var table = height.solve(f.plan().geometry(), f.plan().prefix(), List.of(provisional), samples);
        var bound = new SiteScheduler(f.recipe()).bindHeights(List.of(provisional), table).getFirst();
        assertEquals(104, bound.frame().walkY(), "最高地表 + 模板 15 格脚底偏移");
        var template = ImportedWallTemplate.Asset.GATE.template();
        assertTrue(template.cells().stream().noneMatch(c -> c.local().x() >= 54 && c.local().x() <= 58
                && c.local().y() <= 4), "门洞底层空气不应进入地基实心集合");
    }

    static Fixture fixture(Asset asset, int rotation) {
        if (asset == Asset.POST_HOUSE) return fixture(asset, rotation, 10);
        return fixture(asset, rotation, asset.landmarkOnly() ? 5 : 2);
    }
    // 同一冻结几何可切到当前模板版本对拍判据，避免所有新守卫仍只覆盖旧模板。
    static Fixture fixture(Asset asset, int rotation,int version) {
        var recipe = ImportedSiteScheduleTest.recipe(version);
        long s = asset == Asset.CHENGHAI_TOWER ? 0 : 512L * 256;
        int[][] direction = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};
        int dx = direction[rotation][0], dz = direction[rotation][1];
        // 原路线故意斜行，并穿过负区块；构件的正交旋转不能偷偷依赖世界正坐标。
        var points = List.of(new Point2q(-100 * 256L + 128, -70 * 256L + 128),
                new Point2q((-100L + dx * 1024 - dz * 512) * 256 + 128,
                        (-70L + dz * 1024 + dx * 512) * 256 + 128));
        var arcs = ArcLength.accumulate(points);
        var terminal = asset == Asset.COAST ? Optional.of(new Terminal(0, s + 24L * 256, TerminalKind.WORLD_LIMIT))
                : Optional.<Terminal>empty();
        var geometry = new SegmentGeometry(new SegmentKey(recipe.recipeHash(), recipe.dimension(), 0), points, arcs, List.of(), terminal,
                new Boundary(0, points.getFirst(), 84, H), new Boundary(1, points.getLast(), 84, H), 0, 0, H);
        var kind = asset.kind();
        var id = new SiteId(recipe.wallId(), kind, asset == Asset.CHENGHAI_TOWER ? 0 : 1);
        var center = local.plaincraft.greatwall.geometry.ArcLength.pointAt(geometry, s);
        var frame = ImportedSiteGeometry.cardinal(new Frame(center, dx * (1 << 30), dz * (1 << 30), 84, true));
        var provisional = new SiteRecord(id, s, frame, ImportedSiteGeometry.layout(id, frame).boundsWithStraightWalls(0),
                SiteState.PLANNED, Optional.empty(), Optional.empty());
        var heights = new HeightContractPlanner(recipe);
        var columns = new HashMap<Point2q, ColumnSample>();
        var prefix = PrefixSummaryIndex.origin();
        var ground = asset == Asset.WATER ? AnalyticTerrainOracle.water(64, 56) : AnalyticTerrainOracle.dry(64);
        for (var p : heights.samplePoints(geometry, prefix, List.of(provisional))) columns.put(p, ground);
        var table = heights.solve(geometry, prefix, List.of(provisional), columns);
        var site = new SiteScheduler(recipe).bindHeights(List.of(provisional), table).getFirst();
        var plan = new SegmentPlan(geometry, prefix, table, List.of(site), H);
        var evidence = new HashMap<Point3i, SurfaceProbe.ColumnView>();
        for (var station : table.stations()) {
            int x = FixedMath.floorBlock(station.point().xQ8()), z = FixedMath.floorBlock(station.point().zQ8());
            for (int ox = -20; ox <= 20; ox++) for (int oz = -20; oz <= 20; oz++)
                evidence.putIfAbsent(new Point3i(x + ox, 0, z + oz), flat());
        }
        var box = site.bounds();
        for (int x = box.minX() - 2; x <= box.maxXExclusive() + 2; x++)
            for (int z = box.minZ() - 2; z <= box.maxZExclusive() + 2; z++)
                evidence.putIfAbsent(new Point3i(x, 0, z), flat());
        return new Fixture(recipe, plan, site, java.util.Collections.unmodifiableMap(evidence));
    }

    static RealizationPlanner planner(WorldRecipe recipe) {
        return new RealizationPlanner(recipe, new SurfaceProbe(), S2TemplateSet.create(recipe.seed(),
                (i, p, l, w, s, h) -> S1TemplateSet.material(i.family(), i.redSandstone(), p), recipe.config().templateVersion()));
    }
    static RealizationPlanner.Input input(Fixture f, long cell, List<Bounds> protection) {
        return new RealizationPlanner.Input(new CellKey(f.recipe().recipeHash(), f.recipe().dimension(), cell), new PlanWindow(List.of(f.plan())),
                Map.of(), f.columns(), protection, Map.of(), 0, H);
    }
    private static SurfaceProbe.ColumnView flat() {
        // 共享不可变地表，降低离线夹具内存；具体 XZ 只在施工意图里记录。
        return FLAT;
    }
    private static final SurfaceProbe.ColumnView FLAT = new SurfaceProbe.ColumnView() {
        public String state(int y) { return y < 64 ? "minecraft:stone{}" : "minecraft:air{}"; }
        public boolean solidSupport(int y) { return y < 64; }
        public boolean protectedAt(int y) { return false; }
        public boolean water(int y) { return false; }
        public boolean airOrReplaceablePlant(int y) { return y >= 64; }
        public int highestNonPlantFeet() { return 64; }
        public String hash() { return H; }
    };
    private static final SurfaceProbe.ColumnView WATER = new SurfaceProbe.ColumnView() {
        public String state(int y) { return y <= 58 ? "minecraft:stone{}" : y <= 63 ? "minecraft:water{level=0}" : "minecraft:air{}"; }
        public boolean solidSupport(int y) { return y <= 58; }
        public boolean protectedAt(int y) { return false; }
        public boolean water(int y) { return y > 58 && y <= 63; }
        public boolean airOrReplaceablePlant(int y) { return y > 63; }
        public int highestNonPlantFeet() { return 64; }
        public String hash() { return H; }
    };
}
