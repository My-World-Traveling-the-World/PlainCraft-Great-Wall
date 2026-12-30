package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import local.plaincraft.greatwall.component.BuildingLandmarks;
import local.plaincraft.greatwall.component.ImportedGateAccess;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.component.ImportedWallTemplate.Asset;
import local.plaincraft.greatwall.generation.ChunkPlanCompiler;
import local.plaincraft.greatwall.generation.CorridorIndex;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class BuildingLandmarksTest {
    @BeforeAll static void bootstrap() { ImportedProductionPlanTest.bootstrap(); }

    @ParameterizedTest @EnumSource(Asset.class)
    void rotatedPostsSurviveRealTemplateAndOwnerArbitration(Asset asset) {
        if (asset.template(WallRecipeRules.WORKSTATIONS) != asset.template(WallRecipeRules.POST_HOUSE_STAIRS)) {
            checkRotatedBuilding(asset, WallRecipeRules.WORKSTATIONS);
        }
        if (asset == Asset.POST_HOUSE) {
            checkRotatedBuilding(asset, WallRecipeRules.POST_HOUSE);
            checkRotatedBuilding(asset, WallRecipeRules.POST_HOUSE_STAIRS);
            return;
        }
        checkRotatedBuilding(asset, WallRecipeRules.LANDMARKS);
        if (asset.template(WallRecipeRules.LANTERNS_AND_BARRELS) != asset.template()) {
            checkRotatedBuilding(asset, WallRecipeRules.LANTERNS_AND_BARRELS);
        }
        checkRotatedBuilding(asset, WallRecipeRules.INTERIORS);
    }

    private static void checkRotatedBuilding(Asset asset, int version) {
        var recipe = AuthoredAccessTest.recipe(version);
        int expected = switch (asset) {
            case BEACON, ENEMY_TOWER -> 3;
            case GATE, POST_HOUSE -> 4;
            case CHENGHAI_TOWER -> 6;
            case CORNER_TOWER -> 2;
            case PASS -> 14;
            case OUTPOST, WATER, SIGNAL -> 2;
            case BASTION -> 7;
            case COAST -> 3;
            case CAMP -> 9;
            case LODGE -> 1;
        };
        for (int rotation = 0; rotation < 4; rotation++) {
            var source = ImportedProductionPlanTest.fixture(asset, rotation, version);
            var p = source.plan();
            var site = new SiteScheduler(recipe).bindHeights(List.of(source.site()), p.stations()).getFirst();
            var plan = new SegmentPlan(p.geometry(), p.prefix(), p.stations(), List.of(site), p.hash());
            var columns = new HashMap<>(source.columns());
            var layout = ImportedSiteGeometry.layout(site);
            if (asset == Asset.ENEMY_TOWER) {
                // 分跑两边各落三格、六格，较低一侧越出模板包围盒。
                for (int x = 58; x <= 79; x++) for (int z = 6; z <= 7; z++) {
                    var at = layout.place(new Point3i(x, 0, z));
                    var ground = AnalyticTerrainOracle.dry(at.y() - (x <= 65 ? 3 : 6));
                    columns.put(new Point3i(at.x(), 0, at.z()), new PlanningColumnView(at.x(), at.z(), ground));
                }
            }
            var f = new ImportedProductionPlanTest.Fixture(recipe, plan, site, columns);
            var cell = ImportedProductionPlanTest.planner(recipe).resolve(
                    ImportedProductionPlanTest.input(f, site.globalSQ8() / (64 * 256), List.of()));
            var body = cell.components().stream().filter(c -> c.id().equals(site.id())).findFirst().orElseThrow();
            var details = asset.template(version);
            var original = asset.template().cells();
            var expectedDetails = new HashMap<Point3i, BlockSpec>();
            var owners = new HashSet<ChunkKey>();
            for (int i = 0; i < details.cells().size(); i++) {
                var detail = details.cells().get(i);
                if (i < original.size() && detail == original.get(i)) continue;
                var pos = layout.place(detail.local());
                assertNull(expectedDetails.put(pos, details.state(detail, layout.rotation())));
                owners.add(new ChunkKey(recipe.dimension(), pos.x() >> 4, pos.z() >> 4));
                if (detail.entity() != null) {
                    assertTrue(body.blockEntities().contains(details.entityIntent(detail, pos, recipe.seed(), site.id())));
                }
            }
            var corridor = CorridorIndex.prepareStartupWindow(new PlanWindow(List.of(plan)), recipe);
            var building = corridor.building(site.id());
            assertEquals(BuildingLandmarks.of(site), building);
            assertEquals(expected, body.spawnSlots().size());
            var before = new HashMap<Point3i, String>();
            for (var c : cell.components()) for (var v : c.voxels())
                before.put(v.pos(), "minecraft:air{}:fluid=minecraft:empty:be=false");
            var compiler = new ChunkPlanCompiler().window();
            var retained = new HashSet<SpawnSlot>();
            for (var post : building.posts()) {
                var pos = post.slot().feet();
                assertTrue(building.zones().stream().anyMatch(zone -> includes(zone.bounds(), pos)));
                owners.add(new ChunkKey(recipe.dimension(), pos.x() >> 4, pos.z() >> 4));
            }
            for (var owner : owners) {
                var chunk = compiler.compile(owner, recipe.recipeHash(), List.of(cell), before);
                retained.addAll(chunk.metadata().spawnSlots());
                for (var voxel : chunk.voxels()) {
                    var state = expectedDetails.remove(voxel.pos());
                    if (state == null) continue;
                    assertEquals(site.id(), voxel.component());
                    assertEquals(state, voxel.state());
                }
            }
            assertTrue(expectedDetails.isEmpty(), () -> "区块施工漏掉楼体细节 " + expectedDetails.keySet());
            assertEquals(Set.copyOf(body.spawnSlots()), retained);
            if (asset == Asset.ENEMY_TOWER) {
                assertFalse(ImportedGateAccess.hasStairs(site, WallRecipeRules.AUTHORED_ACCESS));
                assertEquals(36, body.voxels().stream().filter(v -> v.part() == Part.STAIR && v.walkable()).count());
                for (int x = 60; x <= 77; x++) for (int z = 6; z <= 7; z++) {
                    int step = x <= 65 ? 65 - x : x - 66;
                    var pos = layout.place(new Point3i(x, -1 - step / 2, z));
                    var tread = body.voxels().stream().filter(v -> v.pos().equals(pos)).findFirst().orElseThrow();
                    assertEquals(step % 2 == 0 ? "minecraft:stone_bricks" : "minecraft:stone_brick_slab", tread.state().id());
                    assertTrue(tread.walkable());
                }
                assertEquals(body.voxels().size(), body.voxels().stream().map(VoxelIntent::pos).distinct().count());
            }
        }
    }

    @ParameterizedTest @ValueSource(ints = {0, 3, 6, 10, 16})
    void enemyStepsTurnBeforeTheButtressAndReachTheGround(int lift) {
        var recipe = AuthoredAccessTest.recipe(WallRecipeRules.GROUNDED_STAIRS);
        var source = ImportedProductionPlanTest.fixture(Asset.ENEMY_TOWER, 0, WallRecipeRules.GROUNDED_STAIRS);
        var site = source.site();
        var layout = ImportedSiteGeometry.layout(site);
        int base = layout.place(new Point3i(65, 0, 8)).y();
        var ground = AnalyticTerrainOracle.dry(base - lift);
        var columns = new HashMap<>(source.columns());
        for (int x = 49; x <= 100; x++) for (int z = -12; z <= 7; z++) {
            var p = layout.place(new Point3i(x, 0, z));
            columns.put(new Point3i(p.x(), 0, p.z()), new PlanningColumnView(p.x(), p.z(), ground));
        }
        var f = new ImportedProductionPlanTest.Fixture(recipe, source.plan(), site, columns);
        var cell = ImportedProductionPlanTest.planner(recipe).resolve(ImportedProductionPlanTest.input(f, 8, List.of()));
        var body = cell.components().stream().filter(c -> c.id().equals(site.id())).findFirst().orElseThrow();
        var blocks = new HashMap<Point3i, VoxelIntent>();
        for (var v : body.voxels()) assertNull(blocks.put(v.pos(), v), "台阶与楼体重叠");
        var steps = body.voxels().stream().filter(v -> v.part() == Part.STAIR && v.walkable()).toList();
        assertEquals(lift * 8 + (lift >= 8 ? 2 : 0), steps.size());
        for (var step : steps) {
            var p = step.pos();
            for (int y = 1; y <= 3; y++)
                assertEquals(IntentKind.OWNED_VOID, blocks.get(new Point3i(p.x(), p.y() + y, p.z())).kind());
        }
        if (lift == 0) return;
        // 每边均须沿两个相邻的纵列走到末级半砖，转角处走同高平台。
        for (int lane = 0; lane < 2; lane++) for (int i = 0; i < lift * 2; i++) {
            int y = -1 - i / 2;
            String state = i % 2 == 0 ? "minecraft:stone_bricks" : "minecraft:stone_brick_slab";
            assertEquals(state, blocks.get(layout.place(new Point3i(66 + i, y, 6 + lane))).state().id());
            var west = i <= 15 ? new Point3i(65 - i, y, 6 + lane) : new Point3i(50 - lane, y, 21 - i);
            assertEquals(state, blocks.get(layout.place(west)).state().id());
            if (i == 15) assertEquals(state, blocks.get(layout.place(new Point3i(49, y, 6 + lane))).state().id());
        }
        for (int i = 0; i < lift * 2; i++) {
            int y = -i / 2;
            assertEquals(Part.PARAPET, blocks.get(layout.place(new Point3i(66 + i, y, 5))).part());
            if (i < 15) assertEquals(Part.PARAPET, blocks.get(layout.place(new Point3i(65 - i, y, 5))).part());
            if (i > 16) assertEquals(Part.PARAPET, blocks.get(layout.place(new Point3i(51, y, 21 - i))).part());
        }
    }

    @ParameterizedTest @EnumSource(value = Asset.class, names = {"BEACON", "ENEMY_TOWER"})
    void ridgeAtTheLandingKeepsEveryLaneConnectedToTheLowerGround(Asset asset) {
        var recipe = AuthoredAccessTest.recipe(WallRecipeRules.GROUNDED_STAIRS);
        var source = ImportedProductionPlanTest.fixture(asset, 1, WallRecipeRules.GROUNDED_STAIRS);
        var layout = ImportedSiteGeometry.layout(source.site());
        var columns = new HashMap<>(source.columns());
        // 在马道末级外或敌楼转身平台的外排横置一条高四格的窄脊，两侧仍为 Y64。
        for (int lane = 0; lane < (asset == Asset.BEACON ? 8 : 2); lane++) {
            var p = layout.place(asset == Asset.BEACON ? new Point3i(11, 0, -3 - lane) : new Point3i(65 + lane, 0, 6));
            columns.put(new Point3i(p.x(), 0, p.z()), new PlanningColumnView(p.x(), p.z(), AnalyticTerrainOracle.dry(68)));
        }
        var terrain = ImportedProductionBoundaryTest.exactIndex(source.plan(), (x, z) -> {
            var c = columns.get(new Point3i(x, 0, z));
            return AnalyticTerrainOracle.dry(c == null ? 64 : c.highestNonPlantFeet());
        });
        var legacy = AuthoredAccessTest.recipe(WallRecipeRules.LANDMARKS);
        var oldPlan = WindowHeightEnvelope.solve(legacy, List.of(source.plan()), terrain).getFirst();
        assertEquals(64 + WallGrade.BODY_HEIGHT, oldPlan.sites().getFirst().frame().walkY());
        var plan = WindowHeightEnvelope.solve(recipe, List.of(source.plan()), terrain).getFirst();
        var site = plan.sites().getFirst();
        assertEquals(68 + WallGrade.BODY_HEIGHT, site.frame().walkY());
        var fixture = new ImportedProductionPlanTest.Fixture(recipe, plan, site, columns);
        var cell = ImportedProductionPlanTest.planner(recipe).resolve(ImportedProductionPlanTest.input(fixture, 8, List.of()));
        var body = cell.components().stream().filter(c -> c.id().equals(site.id())).findFirst().orElseThrow();
        // 只核对梯脚以下的续阶，模板上层还含驻军脚下的可走踏步。
        var steps = new HashSet<Point3i>();
        for (var v : body.voxels()) if (v.part() == Part.STAIR && v.walkable() && v.pos().y() <= 68) steps.add(v.pos());
        var expected = new HashSet<Point3i>();
        var solved = ImportedSiteGeometry.layout(site);
        if (asset == Asset.BEACON) {
            for (int z = -10; z <= -3; z++) for (int row = 1; row <= 9; row++)
                expected.add(solved.place(new Point3i(12 - row, -row / 2, z)));
        } else {
            // 即使由别处抬到同一高度，v5 仍在天然平台收口，只有靠门一排的两跑各八级。
            var oldAccess = ImportedGateAccess.survey(site, plan.stations().stations(), plan.sites(),
                    WallRecipeRules.LANDMARKS, legacy.bounds(), columns::get);
            assertTrue(oldAccess.missing().isEmpty());
            assertEquals(16, oldAccess.treads().stream().filter(t -> t.face() == ImportedGateAccess.Face.STEP).count());
            // 外排的第零级由天然脊顶承重，内排补齐平台，左右都要继续下行。
            for (int z = 6; z <= 7; z++) for (int row = z == 6 ? 1 : 0; row <= 7; row++) {
                int y = -1 - row / 2;
                expected.add(solved.place(new Point3i(65 - row, y, z)));
                expected.add(solved.place(new Point3i(66 + row, y, z)));
            }
        }
        assertEquals(expected, steps);
    }

    @ParameterizedTest @ValueSource(ints = {0, 1, 2, 3})
    void mountedStairExtendsItsCobbledBaseAndBothCappedSides(int rotation) {
        var recipe = AuthoredAccessTest.recipe(WallRecipeRules.GROUNDED_STAIRS);
        var source = ImportedProductionPlanTest.fixture(Asset.BEACON, rotation, WallRecipeRules.GROUNDED_STAIRS);
        var p = source.plan();
        var site = new SiteScheduler(recipe).bindHeights(List.of(source.site()), p.stations()).getFirst();
        var plan = new SegmentPlan(p.geometry(), p.prefix(), p.stations(), List.of(site), p.hash());
        var layout = ImportedSiteGeometry.layout(site);
        var columns = new HashMap<>(source.columns());
        for (int x = -12; x <= 43; x++) for (int z = -12; z < 0; z++) {
            var at = layout.place(new Point3i(x, 0, z));
            // 两侧落差分别为三格和十格。护墙按相邻踏步收尾，不能封住高侧或悬空在低侧。
            int surface = at.y() - (z >= -6 ? 3 : 10);
            columns.put(new Point3i(at.x(), 0, at.z()),
                    new PlanningColumnView(at.x(), at.z(), AnalyticTerrainOracle.dry(surface)));
        }
        var fixture = new ImportedProductionPlanTest.Fixture(recipe, plan, site, columns);
        var cell = ImportedProductionPlanTest.planner(recipe).resolve(ImportedProductionPlanTest.input(fixture, 8, List.of()));
        var body = cell.components().stream().filter(c -> c.id().equals(site.id())).findFirst().orElseThrow();
        var voxels = new HashMap<Point3i, VoxelIntent>();
        for (var v : body.voxels()) assertNull(voxels.put(v.pos(), v));
        for (int z = -12; z < 0; z++) {
            int drop = z >= -6 ? 3 : 10;
            for (int x = 12; x <= 43; x++) for (int y = -drop; y < 0; y++)
                assertEquals("minecraft:cobblestone", voxels.get(layout.place(new Point3i(x, y, z))).state().id());
            boolean rim = z == -2 || z == -11;
            boolean path = z >= -10 && z <= -3;
            int rise = rim ? 4 : path ? 0 : z == -1 ? 2 : 1;
            for (int row = 1; row <= 2 * drop + 1; row++) {
                int half = 2 - row + rise;
                int y = Math.floorDiv(half - 1, 2);
                var top = voxels.get(layout.place(new Point3i(12 - row, y, z)));
                assertEquals(path ? Part.STAIR : Part.PARAPET, top.part());
                assertEquals(path, top.walkable());
                assertEquals((half & 1) == 1, top.state().id().endsWith("_slab"));
                for (int h = -drop; h < y - (rim ? 1 : 0); h++)
                    assertEquals("minecraft:cobblestone", voxels.get(layout.place(new Point3i(12 - row, h, z))).state().id());
            }
            assertNull(voxels.get(layout.place(new Point3i(10 - 2 * drop, -drop, z))));
        }
    }

    @Test void dryShoulderDoesNotLiftDoorButGroundInThePassageMustClear() {
        var recipe = AuthoredAccessTest.recipe(WallRecipeRules.LANDMARKS);
        var original = WindowHeightEnvelopeTest.plan(recipe, 0);
        var site = new SiteScheduler(recipe).at(new SiteId(recipe.wallId(), SiteKind.GATE, 1),
                1024L * 256, original.geometry(), 1024L * 256);
        var plan = new SegmentPlan(original.geometry(), original.prefix(), original.stations(), List.of(site), original.hash());
        for (int highX : new int[]{0, 1082, 1024}) {
            var terrain = ImportedProductionBoundaryTest.exactIndex(plan, (x, z) ->
                    AnalyticTerrainOracle.dry(x == highX && z == 0 ? 68 : 64));
            var solved = WindowHeightEnvelope.solve(recipe, List.of(plan), terrain).getFirst();
            assertEquals(highX == 1024 ? 83 : 79, solved.sites().getFirst().frame().walkY());
        }
    }

    @ParameterizedTest @ValueSource(ints = {0, 3, 6, 10})
    void raisedGateKeepsThePassageOpenAndJoinsBothFullWidthFlights(int lift) {
        var recipe = AuthoredAccessTest.recipe(WallRecipeRules.LANDMARKS);
        var original = WindowHeightEnvelopeTest.plan(recipe, 0);
        var site = new SiteScheduler(recipe).at(new SiteId(recipe.wallId(), SiteKind.GATE, 1),
                1024L * 256, original.geometry(), 1024L * 256);
        var plan = new SegmentPlan(original.geometry(), original.prefix(), original.stations(), List.of(site), original.hash());
        // 门洞中央的天然脊线高，两翼地面仍在 Y64，入口必须向两侧分别接地。
        var terrain = ImportedProductionBoundaryTest.exactIndex(plan, (x, z) ->
                AnalyticTerrainOracle.dry(64 + Math.max(0, lift - Math.abs(x - 1024))));
        var solved = WindowHeightEnvelope.solve(recipe, List.of(plan), terrain).getFirst();
        var gate = solved.sites().getFirst();
        assertEquals(79 + lift, gate.frame().walkY());
        var layout = ImportedSiteGeometry.layout(gate);
        var columns = new HashMap<Point3i, SurfaceProbe.ColumnView>();
        for (int z = -32; z <= 32; z++) for (int x = 900; x <= 1148; x++) {
            var sample = AnalyticTerrainOracle.dry(64 + Math.max(0, lift - Math.abs(x - 1024)));
            columns.put(new Point3i(x, 0, z), new PlanningColumnView(x, z, sample));
        }
        var fixture = new ImportedProductionPlanTest.Fixture(recipe, solved, gate, columns);
        var cell = ImportedProductionPlanTest.planner(recipe).resolve(ImportedProductionPlanTest.input(fixture, 16, List.of()));
        var body = cell.components().stream().filter(c -> c.id().equals(gate.id())).findFirst().orElseThrow();
        var steps = new HashMap<Point3i, String>();
        var edges = new HashMap<Point3i, String>();
        for (var v : body.voxels()) {
            if (v.part() == Part.STAIR && v.walkable()) steps.put(v.pos(), v.state().id());
            if (v.part() == Part.PARAPET) edges.put(v.pos(), v.state().id());
            if (v.kind() == IntentKind.SOLID && v.pos().y() < 64 + lift + 3)
                assertTrue(Math.abs(v.pos().x() - 1024) > 2, "门洞被地基或台阶堵住 " + v.pos());
        }
        assertEquals(2 * 9 * 2 * lift, steps.size());
        assertEquals(4 * lift, edges.size());
        for (int z = 5; z <= 13; z++) for (int row = 1; row <= 2 * lift; row++) {
            int y = -(row + 1) / 2;
            var state = row % 2 == 1 ? "minecraft:stone_bricks" : "minecraft:stone_brick_slab";
            assertEquals(state, steps.get(layout.place(new Point3i(9 - row, y, z))));
            assertEquals(state, steps.get(layout.place(new Point3i(103 + row, y, z))));
            assertEquals(state, edges.get(layout.place(new Point3i(9 - row, y + 1, 4))));
            assertEquals(state, edges.get(layout.place(new Point3i(103 + row, y + 1, 4))));
        }
        assertEquals(148, WallGrade.approach(148, gate.frame().walkY(), gate, gate.globalSQ8() + 120L * 256));
    }

    @ParameterizedTest @EnumSource(Asset.class)
    void highCornerCannotRaiseAnEntireTower(Asset asset) {
        var recipe = AuthoredAccessTest.recipe(WallRecipeRules.POST_HOUSE);
        var site = ImportedProductionPlanTest.fixture(asset, 0, WallRecipeRules.POST_HOUSE).site();
        var corner = ImportedSiteGeometry.layout(site).place(new Point3i(0, 0, 0));
        assertEquals(79, ImportedSiteHeightPolicy.platform(site, 69, recipe.config(),
                p -> p.x() == corner.x() && p.z() == corner.z() ? 69 : 64));
    }

    private static boolean includes(Bounds box, Point3i p) {
        return p.x() >= box.minX() && p.x() < box.maxXExclusive() && p.y() >= box.minY()
                && p.y() < box.maxYExclusive() && p.z() >= box.minZ() && p.z() < box.maxZExclusive();
    }
}
