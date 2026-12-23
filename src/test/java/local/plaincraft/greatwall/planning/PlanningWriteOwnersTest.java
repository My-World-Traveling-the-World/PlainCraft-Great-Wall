package local.plaincraft.greatwall.planning;

import java.util.*;
import local.plaincraft.greatwall.component.ImportedWallTemplate.Asset;
import local.plaincraft.greatwall.generation.ChunkPlanCompiler;
import local.plaincraft.greatwall.generation.CoveragePlanner;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.junit.jupiter.api.Assertions.*;

/** 读列区块和潜在施工区块分离后，完整计划及实体元数据仍须相同。 */
class PlanningWriteOwnersTest {
    @BeforeAll static void bootstrap() { ImportedProductionPlanTest.bootstrap(); }

    @ParameterizedTest @EnumSource(value = Asset.class, names = {"ENEMY_TOWER", "BEACON"})
    void readOnlyNeighboursNeedNoPlansWhileEveryRealWriteKeepsItsCompletePayload(Asset asset) {
        for (int rotation = 0; rotation < 4; rotation++) {
            var fixture = ImportedProductionPlanTest.fixture(asset, rotation, 3);
            var plan = fixture.plan();
            var window = new PlanWindow(List.of(plan));
            var key = new CellKey(fixture.recipe().recipeHash(), fixture.recipe().dimension(), 8);
            var lookup = new CoveragePlanner(3, true).prepareOwners(window);
            var reads = lookup.forCell(key);
            var writes = lookup.writeOwners(key);
            assertTrue(reads.containsAll(writes));
            assertTrue(writes.size() < reads.size(), "取证邻区不能全变成空施工计划");
            var cell = ImportedProductionPlanTest.planner(fixture.recipe())
                    .resolve(ImportedProductionPlanTest.input(fixture, 8, List.of()));
            var index = FineHeightIndex.of(fixture.columns().keySet().stream()
                    .map(p -> new WallFinePlanner.FineColumn(p.x(), p.z(), 0, AnalyticTerrainOracle.dry(64)))
                    .toList(), true);
            var item = new PlanningOwnerIndex.CellWork(key, reads, plan, window, true);
            var before = compile(reads, item, cell, index);
            var after = compile(writes, item, cell, index);
            for (var original : before.values()) {
                if (!meaningful(original)) continue;
                var retained = after.get(original.owner());
                assertNotNull(retained, "实际写入、驻军及实体不能被取证优化裁掉");
                assertArrayEquals(CanonicalCodec.writePlan(original), CanonicalCodec.writePlan(retained));
            }
            assertTrue(after.values().stream().anyMatch(PlanningWriteOwnersTest::meaningful));
            if (asset == Asset.ENEMY_TOWER)
                assertEquals(3, after.values().stream().mapToInt(p -> p.metadata().spawnSlots().size()).sum());
            if (asset == Asset.BEACON)
                assertTrue(after.values().stream().anyMatch(p -> p.blockEntities().stream()
                        .anyMatch(e -> e.type().equals("minecraft:campfire"))));
        }
    }

    private static Map<ChunkKey, ChunkWritePlan> compile(List<ChunkKey> owners,
            PlanningOwnerIndex.CellWork item, RealizationCell cell, FineHeightIndex index) {
        var compiler = new PlanningChunkCompiler(input -> cell, new ChunkPlanCompiler(), index, List.of());
        var result = new HashMap<ChunkKey, ChunkWritePlan>();
        var work = owners.stream().map(owner -> new PlanningOwnerIndex.OwnerWork(owner, List.of(item))).toList();
        assertEquals(owners.size(), compiler.compileOwners(work, item.cell().recipeHash(), null, 16, 2,
                p -> result.put(p.owner(), p)));
        return result;
    }

    private static boolean meaningful(ChunkWritePlan plan) {
        return !plan.voxels().isEmpty() || !plan.blockEntities().isEmpty() || !plan.fluidTicks().isEmpty()
                || !plan.postprocess().isEmpty() || !plan.walkwayFeet().isEmpty()
                || !plan.metadata().spawnSlots().isEmpty() || !plan.metadata().realizedStates().isEmpty();
    }
}
