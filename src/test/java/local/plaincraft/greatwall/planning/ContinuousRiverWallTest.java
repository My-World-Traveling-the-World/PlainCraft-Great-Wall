package local.plaincraft.greatwall.planning;

import java.util.*;
import local.plaincraft.greatwall.generation.CoveragePlanner;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** 逐列验证深河墙体地基采用完整精采证据，并保持跨水连续。 */
class ContinuousRiverWallTest {
    @BeforeAll static void bootstrap() { ImportedProductionPlanTest.bootstrap(); }

    @Test void thinBedAtCellBoundaryKeepsTheDeckAndRespectsProtectedBlocks() {
        var recipe = AuthoredAccessTest.recipe(local.plaincraft.greatwall.model.WallRecipeRules.WORKSTATIONS);
        String hash = PlanningFixtures.HASH;
        var stations = new ArrayList<Station>();
        for (int x = 0; x <= 256; x += 4)
            stations.add(new Station(x * 256L, new Point2q(x * 256L + 128, 128), 84, 0));
        var a = stations.getFirst().point();
        var b = stations.getLast().point();
        var sea = new WaterEvidence(new ArcInterval(64L * 256, 192L * 256), WaterClass.NARROW,
                128L * 256, 128L * 256, 63, List.of(), List.of(), hash);
        var geometry = new SegmentGeometry(new SegmentKey(recipe.recipeHash(), recipe.dimension(), 0),
                List.of(a, b), List.of(0L, 256L * 256), List.of(sea), Optional.empty(),
                new Boundary(0, a, 84, hash), new Boundary(1, b, 84, hash), 0, 0, hash);
        var plan = new SegmentPlan(geometry, PrefixSummaryIndex.origin(),
                new StationTable(stations, List.of(), hash), List.of(), hash);
        var stone = AnalyticTerrainOracle.stoneSupport().getFirst();
        var water = new SupportLayer(new BlockSpec("minecraft:water", Map.of()), false);
        var thin = new ColumnSample(13, OptionalInt.of(63), OptionalInt.of(13),
                "minecraft:ocean", Quality.REFERENCE, false, List.of(stone, water, water));
        var deep = new ColumnSample(13, OptionalInt.of(63), OptionalInt.of(13), "minecraft:ocean",
                Quality.REFERENCE, false, List.of(stone, water, water, water, water, stone, stone, stone));
        var index = ImportedProductionBoundaryTest.exactIndex(plan, (x, z) -> {
            if (x == 116 && z == 0) return deep;
            if (x >= 124 && x < 132) return thin;
            return AnalyticTerrainOracle.water(63, 13);
        });
        var provider = new PlanningColumnProvider(index);
        var coverage = new CoveragePlanner(3, true).prepareOwners(new PlanWindow(List.of(plan)));
        var planner = ImportedProductionPlanTest.planner(recipe);
        var placed = new HashMap<Point3i, Part>();
        for (int arc = 1; arc <= 2; arc++) {
            var cell = new CellKey(recipe.recipeHash(), recipe.dimension(), arc);
            var fixture = new ImportedProductionPlanTest.Fixture(recipe, plan, null,
                    provider.columnsFor(coverage.forCell(cell)));
            var input = ImportedProductionPlanTest.input(fixture, arc, List.of());
            assertTrue(planner.inspectBreaks(input).isEmpty());
            var result = planner.resolve(input);
            assertTrue(result.breaks().isEmpty(), result.breaks().toString());
            for (var component : result.components()) {
                assertFalse(component.requiredRoutes().isEmpty());
                for (var voxel : component.voxels()) placed.put(voxel.pos(), voxel.part());
            }
            if (arc == 1) {
                var protectedBlock = new Bounds(127, 70, 0, 128, 71, 1);
                var guarded = ImportedProductionPlanTest.input(fixture, arc, List.of(protectedBlock));
                assertTrue(planner.inspectBreaks(guarded).stream()
                        .anyMatch(gap -> gap.reason() == BreakReason.STRUCTURE_CONFLICT));
            }
        }
        for (int x = 124; x < 132; x++) {
            assertEquals(Part.FLOOR, placed.get(new Point3i(x, 83, 0)));
            assertEquals(Part.ARCH, placed.get(new Point3i(x, 62, 0)));
            assertNull(placed.get(new Point3i(x, 61, 0)));
        }
        assertNull(placed.get(new Point3i(116, 12, 0)), "原有薄岩层应保留");
        for (int y = 8; y <= 11; y++) assertEquals(Part.FOUNDATION, placed.get(new Point3i(116, y, 0)));
    }

    @Test void capturedRiverBedAndSolidFillRemainContinuousAcrossAPlanningSeam() {
        var recipe = AdaptiveSiteSearchTest.recipe();
        String hash = PlanningFixtures.HASH;
        var voxels = new HashMap<Point3i, VoxelIntent>();
        for (int segment = 0; segment < 2; segment++) {
            int start = segment * 128, end = start + 128;
            var stations = new ArrayList<Station>();
            for (int x = start; x <= end; x += 4)
                stations.add(new Station(x * 256L, new Point2q(x * 256L + 128, 128), 84, 0));
            var a = stations.getFirst().point(); var b = stations.getLast().point();
            var geometry = new SegmentGeometry(new SegmentKey(recipe.recipeHash(), recipe.dimension(), segment),
                    List.of(a, b), List.of(0L, 128L * 256), List.of(), Optional.empty(),
                    new Boundary(segment, a, 84, hash), new Boundary(segment + 1, b, 84, hash), 0, 0, hash);
            var plan = new SegmentPlan(geometry, new PrefixSummary(segment, start * 256L, Optional.empty(), hash),
                    new StationTable(stations, List.of(), hash), List.of(), hash);
            var terrain = ImportedProductionBoundaryTest.exactIndex(plan, (x, z) -> x >= 120 && x < 136
                    ? AnalyticTerrainOracle.water(64, 61) : AnalyticTerrainOracle.dry(64));
            var cell = new CellKey(recipe.recipeHash(), recipe.dimension(), segment + 1);
            var owners = new CoveragePlanner(3, true).realizationOwners(cell, new PlanWindow(List.of(plan)));
            var fixture = new ImportedProductionPlanTest.Fixture(recipe, plan, null,
                    new PlanningColumnProvider(terrain).columnsFor(owners));
            var result = ImportedProductionPlanTest.planner(recipe)
                    .resolve(ImportedProductionPlanTest.input(fixture, cell.arcCell(), List.of()));
            assertTrue(result.breaks().isEmpty(), result.breaks().toString());
            for (var component : result.components()) for (var voxel : component.voxels())
                assertNull(voxels.put(voxel.pos(), voxel));
        }
        for (int x = 120; x < 136; x++) {
            assertEquals(Part.FLOOR, voxels.get(new Point3i(x, 83, 0)).part(), "段缝马道缺列 X=" + x);
            for (int y = 61; y < 64; y++) for (int z = -4; z <= 4; z++) {
                var voxel = voxels.get(new Point3i(x, y, z));
                assertNotNull(voxel, "段缝水下填方缺列: " + x + "," + y + "," + z);
                assertEquals(IntentKind.SOLID, voxel.kind());
            }
        }
    }
    @ParameterizedTest
    @ValueSource(ints = {20, 51, 61})
    void aHundredBlockWaterCrossingHasAContinuousWalkwayAndSolidWallDownToItsBed(int bed) {
        var recipe = AdaptiveSiteSearchTest.recipe();
        String hash = PlanningFixtures.HASH;
        var stations = new ArrayList<Station>();
        for (int x = 0; x <= 256; x += 4)
            stations.add(new Station(x * 256L, new Point2q(x * 256L + 128, 128), 84, 0));
        var water = new WaterEvidence(new ArcInterval(80L * 256, 180L * 256), WaterClass.NARROW,
                100L * 256, 100L * 256, 63, List.of(), List.of(), hash);
        var geometry = new SegmentGeometry(new SegmentKey(recipe.recipeHash(), recipe.dimension(), 0),
                List.of(stations.getFirst().point(), stations.getLast().point()), List.of(0L, 256L * 256),
                List.of(water), Optional.empty(), new Boundary(0, stations.getFirst().point(), 84, hash),
                new Boundary(1, stations.getLast().point(), 84, hash), 0, 0, hash);
        var plan = new SegmentPlan(geometry, PrefixSummaryIndex.origin(),
                new StationTable(stations, List.of(), hash), List.of(), hash);
        var index = ImportedProductionBoundaryTest.exactIndex(plan, (x,z) -> x >= 80 && x < 180
                ? AnalyticTerrainOracle.water(63, bed) : AnalyticTerrainOracle.dry(64));
        var coverage = new CoveragePlanner(3, true);
        var blocks = new HashMap<Point3i, VoxelIntent>();
        for (int arc = 1; arc <= 3; arc++) {
            var cell = new CellKey(recipe.recipeHash(), recipe.dimension(), arc);
            var columns = new PlanningColumnProvider(index).columnsFor(coverage.realizationOwners(cell, new PlanWindow(List.of(plan))));
            var fixture = new ImportedProductionPlanTest.Fixture(recipe, plan, null, columns);
            var result = ImportedProductionPlanTest.planner(recipe).resolve(ImportedProductionPlanTest.input(fixture, arc, List.of()));
            assertTrue(result.breaks().isEmpty(), result.breaks().toString());
            assertFalse(result.components().isEmpty());
            for (var component : result.components()) {
                assertEquals(SiteKind.WALL, component.id().kind());
                component.voxels().forEach(v -> assertNull(blocks.put(v.pos(), v)));
            }
        }
        for (int x = 64; x < 256; x++) assertEquals(Part.FLOOR, blocks.get(new Point3i(x, 83, 0)).part());
        for (int x = 80; x < 180; x++) for (int z = -4; z <= 4; z++) for (int y = bed; y < 63; y++) {
            var voxel = blocks.get(new Point3i(x, y, z));
            assertNotNull(voxel, "水底到墙体不能留空: " + x + "," + y + "," + z);
            assertEquals(IntentKind.SOLID, voxel.kind());
        }
    }
}
