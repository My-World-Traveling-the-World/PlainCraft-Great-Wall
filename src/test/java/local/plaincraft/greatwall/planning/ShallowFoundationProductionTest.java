package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.function.BiFunction;
import local.plaincraft.greatwall.component.ImportedWallTemplate.Asset;
import local.plaincraft.greatwall.generation.CoveragePlanner;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** 正式模板在干地落到岩面，在浅水中填至有三层承重证据的河床。 */
class ShallowFoundationProductionTest {
    @BeforeAll static void bootstrap() { ImportedProductionPlanTest.bootstrap(); }

    @ParameterizedTest @EnumSource(value = Asset.class, names = {"BEACON", "GATE"})
    void dryRockAboveAnAirPocketSupportsTheTemplateWithoutRaisingIt(Asset asset) {
        var source = ImportedProductionPlanTest.fixture(asset, 0, 3);
        var site = source.site();
        long arc = site.globalSQ8() / (64L * 256);
        var planner = ImportedProductionPlanTest.planner(source.recipe());
        var original = planner.resolve(ImportedProductionPlanTest.input(source, arc, List.of())).components().stream()
                .filter(c -> c.id().equals(site.id())).findFirst().orElseThrow();
        var bottom = original.voxels().stream().filter(v -> v.kind() == IntentKind.SOLID
                        && !v.state().id().equals("minecraft:light"))
                .min(java.util.Comparator.comparingInt(v -> v.pos().y())).orElseThrow().pos();
        // 现场烽火台为石、石、空气，门楼为石、空气、空气。只缩短填筑高度。
        var stone = new SupportLayer(new BlockSpec("minecraft:stone", Map.of()), true);
        var air = new SupportLayer(new BlockSpec("minecraft:air", Map.of()), false);
        int ground = bottom.y() - 5;
        var sample = new ColumnSample(ground, OptionalInt.empty(), OptionalInt.empty(),
                "regions_unexplored:spires", Quality.REFERENCE, false,
                List.of(stone, asset == Asset.BEACON ? stone : air, air));
        var columns = new HashMap<>(source.columns());
        columns.put(new Point3i(bottom.x(), 0, bottom.z()), new PlanningColumnView(bottom.x(), bottom.z(), sample));
        var adjusted = new ImportedProductionPlanTest.Fixture(source.recipe(), source.plan(), site, columns);
        var actual = planner.resolve(ImportedProductionPlanTest.input(adjusted, arc, List.of())).components().stream()
                .filter(c -> c.id().equals(site.id())).findFirst().orElseThrow();
        assertEquals(original.requiredRoutes(), actual.requiredRoutes());
        var fills = actual.voxels().stream().filter(v -> v.part() == Part.FOUNDATION
                        && v.pos().x() == bottom.x() && v.pos().z() == bottom.z())
                .map(v -> v.pos().y()).sorted().toList();
        assertEquals(List.of(ground, ground + 1, ground + 2, ground + 3, ground + 4), fills);
        var protectedColumn = new Bounds(bottom.x(), ground, bottom.z(),
                bottom.x() + 1, ground + 1, bottom.z() + 1);
        assertTrue(planner.resolve(ImportedProductionPlanTest.input(adjusted, arc, List.of(protectedColumn)))
                .components().stream().noneMatch(c -> c.id().equals(site.id())));
    }

    @ParameterizedTest @ValueSource(ints = {0, 1, 2, 3})
    void aSingleShallowColumnKeepsTheRealTowerAndIsFilledUnderTightSampling(int rotation) {
        var source = ImportedProductionPlanTest.fixture(Asset.ENEMY_TOWER, rotation, 3);
        var site = source.site();
        long arc = site.globalSQ8() / (64L * 256);
        var dryBody = ImportedProductionPlanTest.planner(source.recipe())
                .resolve(ImportedProductionPlanTest.input(source, arc, List.of())).components().stream()
                .filter(component -> component.id().equals(site.id())).findFirst().orElseThrow();
        var bottom = dryBody.voxels().stream().filter(voxel -> voxel.kind() == IntentKind.SOLID)
                .min(java.util.Comparator.comparingInt((VoxelIntent voxel) -> voxel.pos().y())
                        .thenComparingInt(voxel -> voxel.pos().x()).thenComparingInt(voxel -> voxel.pos().z()))
                .orElseThrow().pos();
        assertEquals(64, bottom.y(), "反例须命中实际模板底层承重列");
        var recipe = AdaptiveSiteSearchTest.recipe();
        var shallow = AnalyticTerrainOracle.water(64, 63);
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> x == bottom.x() && z == bottom.z()
                ? shallow : AnalyticTerrainOracle.dry(64);
        var height = new HeightContractPlanner(recipe);
        var columns = new HashMap<Point2q, ColumnSample>();
        for (var point : height.samplePoints(source.plan().geometry(), source.plan().prefix(), List.of(site)))
            columns.put(point, terrain.apply(FixedMath.floorBlock(point.xQ8()), FixedMath.floorBlock(point.zQ8())));
        var solution = height.solveWithSites(source.plan().geometry(), source.plan().prefix(), List.of(site), columns);
        assertEquals(SiteState.PLANNED, solution.sites().getFirst().state());
        var draft = new SegmentPlan(source.plan().geometry(), source.plan().prefix(),
                solution.stations(), solution.sites(), PlanningFixtures.HASH);
        // 即便旧截面使用最稀疏的网格，模板实际占地也必须逐列取证。
        var path = ImportedSamplePath.of(draft, true);
        FineHeightIndex sampled;
        try (var oracle = new AnalyticTerrainOracle(terrain, true)) {
            var sparse = new FineSamplePlan.Rules(FineSamplePlan.Mode.AUTO, 4, 3, false, 0);
            var cursor = new WallFinePlanner.Cursor(path, oracle, 0, path.points().size(), FineSampleCache.none(),
                    ignored -> true, new HashMap<>(), new java.util.HashSet<>(), false, 0, 4, sparse);
            while (WallFinePlanner.advance(cursor, 4096) != WorkState.DONE) { }
            sampled = FineHeightIndex.of(WallFinePlanner.finish(cursor), true);
        }
        assertSame(shallow, sampled.at(bottom.x(), bottom.z()), "模板足迹须移交该列真实河床三层证据");
        var solved = WindowHeightEnvelope.solve(recipe, List.of(draft), sampled).getFirst();
        var raised = solved.sites().getFirst();
        assertEquals(SiteState.PLANNED, raised.state());
        assertEquals(site.globalSQ8(), raised.globalSQ8());
        var cell = new CellKey(recipe.recipeHash(), recipe.dimension(), arc);
        var owners = new CoveragePlanner(3, true).realizationOwners(cell, new PlanWindow(List.of(solved)));
        var views = new PlanningColumnProvider(sampled).columnsFor(owners);
        var fixture = new ImportedProductionPlanTest.Fixture(recipe, solved, raised, views);
        var actual = ImportedProductionPlanTest.planner(recipe)
                .resolve(ImportedProductionPlanTest.input(fixture, arc, List.of())).components().stream()
                .filter(component -> component.id().equals(site.id())).findFirst().orElseThrow();
        var bed = new Point3i(bottom.x(), 63, bottom.z());
        assertTrue(actual.voxels().stream().anyMatch(voxel -> voxel.pos().equals(bed)
                && voxel.part() == Part.FOUNDATION && voxel.kind() == IntentKind.SOLID),
                "真实模板必须把水格填成连续实基: " + bed);

        var broken = new ArrayList<>(shallow.foundationSupport());
        broken.set(1, new SupportLayer(new BlockSpec("minecraft:cave_air", Map.of()), false));
        var unsupported = new ColumnSample(63, OptionalInt.of(64), OptionalInt.of(63),
                "minecraft:river", Quality.REFERENCE, false, broken);
        var missingSupport = new HashMap<>(views);
        missingSupport.put(new Point3i(bottom.x(), 0, bottom.z()),
                new PlanningColumnView(bottom.x(), bottom.z(), unsupported));
        var invalid = new ImportedProductionPlanTest.Fixture(recipe, solved, raised, missingSupport);
        assertTrue(ImportedProductionPlanTest.planner(recipe)
                .resolve(ImportedProductionPlanTest.input(invalid, arc, List.of())).components().stream()
                .noneMatch(component -> component.id().equals(site.id())),
                "同一楼基下的空洞不能沿高度伪装成三层石质支撑");

        // 顶层石壳下有空腔，实测再下三层连续岩石后，只补空腔和水面，保留石壳。
        var stone = shallow.foundationSupport().getFirst();
        var water = new SupportLayer(new BlockSpec("minecraft:water", Map.of()), false);
        var deep = new ColumnSample(63, OptionalInt.of(64), OptionalInt.of(63),
                "minecraft:river", Quality.REFERENCE, false, List.of(stone, water, water, stone, stone, stone));
        var resolved = new HashMap<>(views);
        resolved.put(new Point3i(bottom.x(), 0, bottom.z()), new PlanningColumnView(bottom.x(), bottom.z(), deep));
        var anchored = new ImportedProductionPlanTest.Fixture(recipe, solved, raised, resolved);
        var footing = ImportedProductionPlanTest.planner(recipe)
                .resolve(ImportedProductionPlanTest.input(anchored, arc, List.of())).components().stream()
                .filter(component -> component.id().equals(site.id())).findFirst().orElseThrow()
                .voxels().stream().filter(v -> v.part() == Part.FOUNDATION && v.pos().x() == bottom.x()
                        && v.pos().z() == bottom.z()).map(v -> v.pos().y()).sorted().toList();
        var expected = new ArrayList<>(List.of(60, 61));
        actual.voxels().stream().filter(v -> v.part() == Part.FOUNDATION && v.pos().x() == bottom.x()
                && v.pos().z() == bottom.z()).map(v -> v.pos().y()).sorted().forEach(expected::add);
        assertEquals(expected, footing);
    }
}
