package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.List;
import java.util.Map;
import local.plaincraft.greatwall.compat.road.WallRoadGuard;
import local.plaincraft.greatwall.model.WallTypes.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 大计划的体素遍历与归属冻结发生在后台，准备结果仅归属一个施工游标。 */
class WallPlanPreparationTest {
    @AfterEach void clear() { WallRoadGuard.clear(); }

    @Test void largePreparedPlanPreservesOwnershipAndEveryProtectedColumn() throws Exception {
        var plan = WallSettlementCursorTest.plan(10_000);
        WallPlanSupport.publishPlannedColumns(plan);
        var expected = answers();
        var owner = Thread.currentThread();
        var checks = new AtomicInteger();
        try (var executor = Executors.newSingleThreadExecutor()) {
            var prepared = CompletableFuture.supplyAsync(() -> WallPlanSupport.prepare(plan, () -> {
                assertNotSame(owner, Thread.currentThread());
                checks.incrementAndGet();
            }), executor).get(10, TimeUnit.SECONDS);
            assertTrue(checks.get() >= 21, "逐512体素应有取消检查，冻结前后也要确认会话");
            var mask = assertInstanceOf(OwnershipMask.class, prepared.ownership().mask());
            assertEquals(10_000, mask.size());
            for (var voxel : plan.voxels()) assertTrue(mask.contains(voxel.pos()));
            var footing = new Point3i(15, -64, 15);
            var extended = WallPlanSupport.includeFootings(plan, prepared.ownership(),
                    java.util.Set.of(footing, plan.voxels().getFirst().pos()), null);
            assertEquals(10_001, extended.mask().size());
            assertTrue(extended.mask().contains(footing));
            assertFalse(mask.contains(footing));
            assertFalse(extended.mask().contains(new Point3i(-1, -64, 15)));
            assertThrows(UnsupportedOperationException.class, () -> mask.removeIf(point -> false));
            assertThrows(UnsupportedOperationException.class, () -> mask.iterator().remove());
            assertTrue(prepared.ownership().firepits().isEmpty());
            assertThrows(UnsupportedOperationException.class, () -> prepared.ownership().mask().clear());
            WallRoadGuard.clear();
            assertEquals(256, WallPlanSupport.publishPlannedColumns(plan, null, prepared));
            assertArrayEquals(expected, answers());
            assertThrows(IllegalArgumentException.class, () ->
                    WallPlanSupport.publishPlannedColumns(WallSettlementCursorTest.plan(1), null, prepared));
        }
    }

    @Test void cancelledPreparationStopsAtTheNextVoxelBatch() {
        var checks = new AtomicInteger();
        assertThrows(CancellationException.class, () -> WallPlanSupport.prepare(WallSettlementCursorTest.plan(2048), () -> {
            if (checks.incrementAndGet() == 2) throw new CancellationException("计划已撤销");
        }));
        assertEquals(2, checks.get());
    }

    @Test void structureProtectionRetainsTheCompiledHeightInsteadOfBlockingAllLevels() {
        var plan = WallSettlementCursorTest.plan(1);
        var voxel = plan.voxels().getFirst().pos();
        for (boolean prepared : List.of(false, true)) {
            var structures = new StructurePlacementGuard();
            if (prepared) WallPlanSupport.publishPlannedColumns(
                    plan, structures, WallPlanSupport.prepare(plan, () -> {}));
            else WallPlanSupport.publishPlannedColumns(plan, structures);
            assertTrue(structures.intersects(new Bounds(voxel.x(), voxel.y(), voxel.z(),
                    voxel.x() + 1, voxel.y() + 1, voxel.z() + 1)));
            assertFalse(structures.intersects(new Bounds(voxel.x(), voxel.y() - 80, voxel.z(),
                    voxel.x() + 1, voxel.y() - 60, voxel.z() + 1)),
                    "独立地下结构不能因水平投影命中而被整座删除");
            assertFalse(structures.intersects(new Bounds(voxel.x(), voxel.y() + 60, voxel.z(),
                    voxel.x() + 1, voxel.y() + 80, voxel.z() + 1)));
        }
    }

    @Test void preparedOwnershipKeepsOwnedAirAndBeaconButExcludesKeepAndForeignColumns() {
        var original = WallSettlementCursorTest.plan(1);
        var site = original.voxels().getFirst().component();
        var state = original.voxels().getFirst().state();
        var body = new Point3i(-1, 60, 0);
        var air = new Point3i(-2, 61, 0);
        var keep = new Point3i(-3, 62, 0);
        var foreign = new Point3i(0, 63, 0);
        var voxels = List.of(new VoxelIntent(body, IntentKind.SOLID, Part.CORE, state, site, 400, true, true),
                new VoxelIntent(air, IntentKind.OWNED_VOID, Part.CORE, state, site, 400, true, true),
                new VoxelIntent(keep, IntentKind.KEEP, Part.CORE, state, site, 400, true, true),
                new VoxelIntent(foreign, IntentKind.SOLID, Part.CORE, state, site, 400, true, true));
        var entities = List.of(new BlockEntityIntent(body, "minecraft:campfire", site, 0, Map.of("beaconWall", "wall")),
                new BlockEntityIntent(air, "minecraft:campfire", site, 1, Map.of(PlannedBlockEntityNbt.DECORATION, "true")));
        var plan = new ChunkWritePlan(new ChunkKey("minecraft:overworld", -1, 0), original.recipeHash(), original.inputHash(),
                voxels, List.of(), entities, List.of(), List.of(), List.of(), original.metadata(), original.hash());
        var prepared = WallPlanSupport.prepare(plan, () -> {});
        assertEquals(java.util.Set.of(body, air), prepared.ownership().mask());
        assertEquals(java.util.Set.of(body), prepared.ownership().firepits());
        assertEquals(4, WallPlanSupport.publishPlannedColumns(plan, null, prepared));
        for (var voxel : voxels)
            assertTrue(WallRoadGuard.blocksExact(voxel.pos().x(), voxel.pos().y(), voxel.pos().z()));
    }

    private static boolean[] answers() {
        boolean[] result = new boolean[16 * 16 * 45];
        int i = 0;
        for (int y = 0; y < 45; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++)
            result[i++] = WallRoadGuard.blocksExact(x, y, z);
        return result;
    }
}
