package local.plaincraft.greatwall.planning;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import local.plaincraft.greatwall.component.ImportedGateAccess;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.diagnostics.CompileWindowMemory;
import local.plaincraft.greatwall.generation.ChunkPlanCompiler;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** 对照 20:33 档 3 号门楼东梯的六排实物，复现 7 号的高侧陡坎和低侧缺采。 */
class FullWidthGateTest {
    private static final WorldRecipe RECIPE = recipe();
    private static final String HASH = PlanningFixtures.HASH;
    private static final long CENTER = 192L * 256;

    @BeforeAll static void bootstrap() { ImportedProductionPlanTest.bootstrap(); }

    private static WorldRecipe recipe() {
        var r = AdaptiveSiteSearchTest.recipe();
        var c = r.config();
        var config = new GenerationConfig(WallRecipeRules.LAND_FIRST_PLANNING, c.templateVersion(),
                c.segmentBlocks(), c.stationBlocks(), c.columnBudget(), c.carrierAmplitude(),
                c.corridorHalfWidth(), c.segmentBytes(), c.terrainBytes(), c.compiledBytes(), c.parametersHash());
        var raw = new WorldRecipe(r.instance(), r.wallId(), r.seed(), r.dimension(), r.frozenSpawn(), r.axis(),
                r.bounds(), config, r.terrainHash(), r.paletteHash(), r.templatesHash(), r.recipeHash());
        String hash = DeterministicHash.sha256(CanonicalCodec.recipe(raw));
        return new WorldRecipe(r.instance(), hash, r.seed(), r.dimension(), r.frozenSpawn(), r.axis(),
                r.bounds(), config, r.terrainHash(), r.paletteHash(), r.templatesHash(), hash);
    }

    private static SegmentPlan plan(int number, int x, int z, int y, int dx, int dz) {
        var id = new SiteId(RECIPE.wallId(), SiteKind.GATE, number);
        var center = new Point2q(256L * x + 128, 256L * z + 128);
        var frame = new Frame(center, dx << 30, dz << 30, y, false);
        var site = new SiteRecord(id, CENTER, frame, ImportedSiteGeometry.layout(id, frame).boundsWithStraightWalls(0),
                SiteState.PLANNED, Optional.empty(), Optional.empty());
        var stations = new ArrayList<Station>();
        for (int offset = -192; offset <= 192; offset += 4) {
            var point = new Point2q(center.xQ8() + 256L * offset * dx, center.zQ8() + 256L * offset * dz);
            stations.add(new Station(CENTER + offset * 256L, point, y, 0));
        }
        var a = stations.getFirst().point();
        var b = stations.getLast().point();
        var geometry = new SegmentGeometry(new SegmentKey(RECIPE.recipeHash(), RECIPE.dimension(), 0),
                List.of(a, b), List.of(0L, 384L * 256), List.of(), Optional.empty(),
                new Boundary(0, a, y, HASH), new Boundary(1, b, y, HASH), 0, 0, HASH);
        return new SegmentPlan(geometry, PrefixSummaryIndex.origin(), new StationTable(stations, List.of(), HASH),
                List.of(site), HASH);
    }

    @ParameterizedTest @ValueSource(ints = {0, 1, 2, 3})
    void bothNineWideEndsDescendByHalfBlocksFromTheActualSlab(int rotation) {
        int[] direction = {1, 0, -1, 0};
        var plan = plan(3, -791, -635, 85, direction[rotation], direction[(rotation + 3) % 4]);
        var gate = plan.sites().getFirst();
        var layout = ImportedSiteGeometry.layout(gate);
        var terrain = ImportedProductionBoundaryTest.exactIndex(plan, (x, z) -> AnalyticTerrainOracle.dry(67));
        var window = new PlanWindow(List.of(plan));
        var key = new CellKey(RECIPE.recipeHash(), RECIPE.dimension(), 3);
        var owners = new local.plaincraft.greatwall.generation.CoveragePlanner(3, true).prepareOwners(window);
        var fixture = new ImportedProductionPlanTest.Fixture(RECIPE, plan, gate,
                new PlanningColumnProvider(terrain).columnsFor(owners.forCell(key)));
        var cell = ImportedProductionPlanTest.planner(RECIPE).resolve(ImportedProductionPlanTest.input(fixture, 3, List.of()));
        var body = cell.components().stream().filter(c -> c.id().equals(gate.id())).findFirst().orElseThrow();
        var byPosition = new HashMap<Point3i, VoxelIntent>();
        for (var v : body.voxels()) byPosition.put(v.pos(), v);
        assertEquals(108, body.voxels().stream().filter(v -> v.part() == Part.STAIR && v.walkable()).count());
        for (boolean east : new boolean[]{false, true}) for (int lane = 5; lane <= 13; lane++) {
            for (int row = 0; row <= 6; row++) {
                var p = layout.place(new Point3i(east ? 103 + row : 9 - row, -(row + 1) / 2, lane));
                var tread = byPosition.get(p);
                assertNotNull(tread, p.toString());
                if (row % 2 == 1) assertEquals("minecraft:stone_bricks", tread.state().id());
                else {
                    assertEquals("minecraft:stone_brick_slab", tread.state().id());
                    assertEquals("bottom", tread.state().properties().get("type"));
                }
                if (row == 0) continue;
                for (int h = 67; h < p.y(); h++)
                    assertEquals(Part.FOUNDATION, byPosition.get(new Point3i(p.x(), h, p.z())).part());
                for (int h = 1; h <= 3; h++)
                    assertEquals(IntentKind.OWNED_VOID, byPosition.get(new Point3i(p.x(), p.y() + h, p.z())).kind());
            }
        }
    }

    @Test void cliffAndDeepSideKeepTheGateAndAllSupplementalChunks(@TempDir Path directory) throws Exception {
        var plan = plan(7, 1128, -2535, 106, 1, 0);
        var gate = plan.sites().getFirst();
        // 西侧第七排从 88 到 90，东侧低谷用 66..68 的合成地面复现约五十排长梯。
        BiFunction<Integer, Integer, ColumnSample> land = (x, z) -> {
            if (z >= -2549 && z <= -2541) {
                int lane = z + 2549;
                if (x >= 1176) return AnalyticTerrainOracle.dry(66 + lane % 3);
                if (x < 1081) return AnalyticTerrainOracle.dry(x <= 1074 ? 88 + lane % 3 : 77);
            }
            return AnalyticTerrainOracle.dry(74);
        };
        var terrain = ImportedProductionBoundaryTest.exactIndex(plan, land);
        assertFalse(terrain.contains(1225, -2549));
        var reads = ConcurrentHashMap.<Long>newKeySet();
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(RECIPE, () -> new AnalyticTerrainOracle((x, z) -> {
                 assertTrue(x >= 1186 && z >= -2549 && z <= -2544, "只补低侧缺列 " + x + "," + z);
                 assertTrue(reads.add(FineSampleCache.pack(x, z)));
                 return land.apply(x, z);
             }, true), new SegmentCacheStore(directory, RECIPE), io);
             var prepared = StartupCapEvidence.prepare(List.of(plan), terrain, List.of(),
                     ImportedProductionPlanTest.planner(RECIPE), scheduler, () -> {}).get(60, TimeUnit.SECONDS)) {
            assertEquals(reads.size(), prepared.supplementalColumns());
            assertTrue(reads.size() > 0);
            var blocks = new HashMap<Point3i, VoxelIntent>();
            var report = prepared.compiler(new ChunkPlanCompiler(), List.of(), new CompileWindowMemory())
                    .compileIntoReport(new PlanWindow(List.of(plan)), RECIPE.recipeHash(), RECIPE.dimension(), null,
                            p -> {
                                for (var v : p.voxels()) {
                                    assertEquals(p.owner().x(), v.pos().x() >> 4);
                                    assertEquals(p.owner().z(), v.pos().z() >> 4);
                                    assertNull(blocks.put(v.pos(), v));
                                }
                            }, () -> {});
            assertEquals(0, report.failed());
            assertTrue(blocks.values().stream().filter(v -> v.component().equals(gate.id())).count() > 40_000);
            for (int lane = 0; lane < 9; lane++) {
                int surface = 66 + lane % 3;
                int rows = (91 - surface) * 2;
                int z = -2549 + lane;
                assertEquals(Part.STAIR, blocks.get(new Point3i(1075, 88, z)).part());
                assertNull(blocks.get(new Point3i(1074, 87, z)));
                for (int row = 1; row <= rows; row++) {
                    int floor = 91 - (row + 1) / 2;
                    var p = new Point3i(1175 + row, floor, z);
                    assertEquals(Part.STAIR, blocks.get(p).part(), p.toString());
                    for (int y = surface; y < floor; y++)
                        assertEquals(Part.FOUNDATION, blocks.get(new Point3i(p.x(), y, z)).part());
                    for (int h = 1; h <= 3; h++)
                        assertEquals(IntentKind.OWNED_VOID, blocks.get(new Point3i(p.x(), floor + h, z)).kind());
                }
                assertNull(blocks.get(new Point3i(1176 + rows, surface - 1, z)));
            }
            for (var port : ImportedSiteGeometry.layout(gate).ports()) for (int step = 0; step < 6; step++)
                assertTrue(blocks.get(port.cell(step, 0, -1)).walkable(), "真实墙端必须接通");
        }
    }

    @Test void shoreAndUnrelatedHighLanesDoNotRemoveTheLowerSteps() {
        var plan = plan(3, -791, -635, 85, 1, 0);
        var gate = plan.sites().getFirst();
        var survey = ImportedGateAccess.survey(gate, plan.stations().stations(), plan.sites(),
                RECIPE.config().templateVersion(), RECIPE.bounds(), p -> {
            var land = p.z() == -649 ? AnalyticTerrainOracle.water(69, 61)
                    : AnalyticTerrainOracle.dry(p.z() == -645 ? 71 : 67);
            return new PlanningColumnView(p.x(), p.z(), land);
        });
        assertTrue(survey.missing().isEmpty());
        assertEquals(0, survey.treads().stream().filter(t -> t.floor().z() == -645).count());
        assertEquals(12, survey.treads().stream().filter(t -> t.floor().z() == -647).count());
        assertTrue(survey.treads().stream().filter(t -> t.floor().z() == -649)
                .allMatch(t -> t.floor().y() >= 69 || !t.slab() && t.floor().y() + 1 == 69));
    }
}
