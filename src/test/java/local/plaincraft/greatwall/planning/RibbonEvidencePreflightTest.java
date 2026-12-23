package local.plaincraft.greatwall.planning;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import local.plaincraft.greatwall.component.ImportedRibbonProjection;
import local.plaincraft.greatwall.diagnostics.CompileWindowMemory;
import local.plaincraft.greatwall.generation.ChunkPlanCompiler;
import local.plaincraft.greatwall.geometry.ArcLength;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** 使用客户端真实转角，核对采样、预检和正式区块编译要求的是同一批列。 */
class RibbonEvidencePreflightTest {
    @TempDir Path directory;

    @BeforeAll static void bootstrap() { ImportedProductionPlanTest.bootstrap(); }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void cornerOutsideTheInitialBandIsSampledBeforeAnyOwnerCompiles(int rotation) throws Exception {
        var f = corner(rotation);
        var target = new Point3i(0, 0, 0);
        assertFalse(f.index().contains(target.x(), target.z()), "反例须保留原始窄带真实漏列");
        var contract = new ImportedRibbonProjection(f.plan().stations().stations(), List.of()).contract(0, 0);
        assertTrue(contract.lateralCell() >= -5 && contract.lateralCell() <= 5,
                "缺列必须确实位于正式墙体投影内");
        var originalInput = RealizedCapSamplingTest.inputs(f, f.index(),
                new local.plaincraft.greatwall.generation.CoveragePlanner(3, true))
                .get(Math.floorDiv(contract.globalSQ8(), 64L * 256));
        assertEquals(FailureCode.T0_MISSING, assertThrows(WallFailure.class,
                () -> ImportedProductionPlanTest.planner(f.recipe()).resolve(originalInput)).code(),
                "原始取证必须在正式墙体编译入口真实失败");
        var reads = ConcurrentHashMap.<Point3i>newKeySet();
        try (var io = Executors.newSingleThreadExecutor();
                var scheduler = new PlannerScheduler(f.recipe(), () -> new AnalyticTerrainOracle((x, z) -> {
                    assertTrue(reads.add(new Point3i(x, 0, z)), "同列只能补采一次");
                    return AnalyticTerrainOracle.dry(64);
                }, true), new SegmentCacheStore(directory.resolve("corner-" + rotation), f.recipe()), io);
                var prepared = StartupCapEvidence.prepare(List.of(f.plan()), f.index(), List.of(),
                        ImportedProductionPlanTest.planner(f.recipe()), scheduler, () -> {}).get(30, TimeUnit.SECONDS)) {
            assertTrue(prepared.terrain().contains(0, 0), "预检必须补齐正式编译即将读取的转角列");
            assertTrue(reads.contains(target), "缺列须来自真实探测，不能用邻列替身");
            assertEquals(reads.size(), prepared.supplementalColumns());
            var emitted = new HashMap<ChunkKey, ChunkWritePlan>();
            var report = prepared.compiler(new ChunkPlanCompiler(), List.of(), new CompileWindowMemory())
                    .compileIntoReport(new PlanWindow(List.of(f.plan())), f.recipe().recipeHash(), f.recipe().dimension(),
                            null, plan -> emitted.put(plan.owner(), plan), () -> {});
            assertEquals(0, report.failed(), "一个漏列不能再使共享该单元的区块全部失败");
            assertEquals(report.owners(), emitted.size());
            assertTrue(emitted.values().stream().flatMap(plan -> plan.voxels().stream()).anyMatch(VoxelIntent::walkable),
                    "回归必须实际产生可走马道");
        }
    }

    @Test
    void aNewCornerColumnWithHighGroundIsRecheckedBeforeWallPlacement() throws Exception {
        var f = corner(0);
        var planner = ImportedProductionPlanTest.planner(f.recipe());
        long arc = new ImportedRibbonProjection(f.plan().stations().stations(), List.of()).contract(0, 0).globalSQ8();
        try (var io = Executors.newSingleThreadExecutor();
                var scheduler = new PlannerScheduler(f.recipe(), () -> new AnalyticTerrainOracle((x, z) ->
                        AnalyticTerrainOracle.dry(x == 0 && z == 0 ? 100 : 64), true),
                        new SegmentCacheStore(directory.resolve("high-corner"), f.recipe()), io);
                var prepared = StartupCapEvidence.prepare(List.of(f.plan()), f.index(), List.of(),
                        planner, scheduler, () -> {}).get(30, TimeUnit.SECONDS)) {
            assertEquals(100, prepared.terrain().at(0, 0).groundTopY());
            var input = RealizedCapSamplingTest.inputs(f, prepared.terrain(), prepared.coverage())
                    .get(Math.floorDiv(arc, 64L * 256));
            var result = prepared.realization().resolve(input);
            assertTrue(result.breaks().stream().anyMatch(gap ->
                    gap.range().fromQ8() <= arc && gap.range().toQ8() > arc),
                    "新增实测高地必须先参加净空判定，不能只补一个值后直接撞山编译");
            assertTrue(result.components().stream().flatMap(part -> part.voxels().stream())
                    .noneMatch(voxel -> voxel.pos().x() == 0 && voxel.pos().z() == 0));
            assertTrue(result.components().stream().flatMap(part -> part.voxels().stream()).anyMatch(VoxelIntent::walkable),
                    "局部高地仍应保留其它可走墙段");
        }
    }

    private static RealizedCapSamplingTest.Fixture corner(int rotation) {
        var base = RealizedCapSamplingTest.fixture();
        // 取自种子 3237306099347422922 第 1 段、第 61 单元，平移后漏列位于原点。
        long[][] coordinates = {
                {286171, 492161}, {285315, 492720}, {284457, 493279}, {283600, 493839},
                {282743, 494399}, {281885, 494958}, {281028, 495518}, {280171, 496077},
                {279313, 496636}, {278456, 497196}, {277598, 497756}, {276742, 498316},
                {276903, 499245}, {277200, 500225}, {277300, 501211}, {277271, 502234},
                {277256, 503233}, {277553, 504212}, {277850, 505192}, {277214, 505833},
                {276357, 506392}, {276142, 506532}, {275532, 507062}, {274817, 508066},
                {274186, 509334}, {273615, 510790}
        };
        int[] offsets = {0, 4, 8, 12, 16, 20, 24, 28, 32, 36, 40, 44, 48, 52, 56, 60, 64, 68, 72, 76,
                80, 81, 84, 88, 92, 96};
        var stations = new ArrayList<Station>();
        var points = new ArrayList<Point2q>();
        for (int i = 0; i < coordinates.length; i++) {
            long x = coordinates[i][0] - 1072L * 256;
            long z = coordinates[i][1] - 1945L * 256;
            for (int turn = 0; turn < rotation; turn++) {
                long previousX = x;
                x = 256 - z;
                z = previousX;
            }
            var point = new Point2q(x, z);
            points.add(point);
            // 原段起点落在六十四格单元的第48格，保留单元相位才能复现同一扫描框。
            stations.add(new Station((48L + offsets[i]) * 256, point, 84, 0));
        }
        var original = base.plan().geometry();
        var geometry = new SegmentGeometry(original.key(), points, ArcLength.accumulate(points), List.of(),
                Optional.empty(), new Boundary(0, points.getFirst(), 84, original.hash()),
                new Boundary(1, points.getLast(), 84, original.hash()), 0, 0, original.hash());
        var plan = new SegmentPlan(geometry, new PrefixSummary(0, 48L * 256, Optional.empty(), original.hash()),
                new StationTable(stations, List.of(), original.hash()), List.of(), original.hash());
        return new RealizedCapSamplingTest.Fixture(base.recipe(), plan,
                ImportedProductionBoundaryTest.exactIndex(plan, (x, z) -> AnalyticTerrainOracle.dry(64)), List.of());
    }
}
