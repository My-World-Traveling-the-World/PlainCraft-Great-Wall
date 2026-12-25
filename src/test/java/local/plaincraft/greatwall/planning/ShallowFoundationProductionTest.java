package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.function.BiFunction;
import local.plaincraft.greatwall.component.ImportedWallTemplate.Asset;
import local.plaincraft.greatwall.config.GreatWallConfig;
import local.plaincraft.greatwall.generation.CoveragePlanner;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** 通过正式取证、定高和实物模板，检查浅水楼基确实落到有三层承重证据的河床。 */
class ShallowFoundationProductionTest {
    @BeforeAll static void bootstrap() { ImportedProductionPlanTest.bootstrap(); }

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
        var settings = GreatWallConfig.get();
        int grid = settings.fineSampleGridStep(), step = settings.fineStep(), core = settings.coreHalfWidth();
        boolean refine = settings.refineWater();
        settings.setFineSampleGridStep(4);
        settings.setFineStep(4);
        settings.setCoreHalfWidth(0);
        settings.setRefineWater(false);
        GreatWallConfig.freezeParameters();
        try {
            var sampled = ImportedProductionBoundaryTest.exactIndex(draft, terrain);
            assertSame(shallow, sampled.at(bottom.x(), bottom.z()), "紧配置仍须移交该列真实河床三层证据");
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
        } finally {
            settings.setFineSampleGridStep(grid);
            settings.setFineStep(step);
            settings.setCoreHalfWidth(core);
            settings.setRefineWater(refine);
            GreatWallConfig.freezeParameters();
        }
    }
}
