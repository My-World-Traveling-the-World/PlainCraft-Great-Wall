package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.planning.PlanningFixtures;
import org.junit.jupiter.api.Test;

final class VegetationGuardTest {
    private static final ChunkKey OWNER = new ChunkKey("minecraft:overworld", 62, 0);
    @Test void productionOnlyGuardsCompiledColumnsWithClearanceEvenAcrossChunkBorders() {
        var footprints = new StructurePlacementGuard();
        var guard = new VegetationGuard(footprints);
        guard.publish(OWNER, plans());
        footprints.mark(62, 0, new long[] {1L << 8, 0, 0, 0});
        assertFalse(guard.intersects(OWNER, new Bounds(998, 0, 3, 1002, 110, 12)),
                "真墙列在 z=0，潜在端帽和道路避让带中的空地可长树");
        var neighbor = new ChunkKey(OWNER.dimension(), 62, -1);
        assertTrue(guard.mayAffect(neighbor, 5));
        assertTrue(guard.intersects(neighbor, new Bounds(998, 60, -6, 1002, 110, -1)),
                "跨到净空外两格以内的树冠整株放弃");
        assertFalse(guard.mayAffect(new ChunkKey("minecraft:the_nether", 62, 0), 20));
    }

    @Test void originOutsideStillSuppressesIntersectingCompleteCanopy() {
        var guard = new VegetationGuard();
        guard.publish(OWNER, plans());
        assertTrue(guard.intersects(OWNER, new Bounds(1000, 0, 40, 1010, 100, 100)));
        assertFalse(guard.intersects(OWNER, new Bounds(1000, 0, 69, 1010, 100, 100)));
        assertEquals(1, guard.leases());
    }
    @Test void prospectiveGroundExitOutsideOrdinaryWallMarginStillHasItsFull32Margin() {
        var guard = new VegetationGuard();
        guard.publish(OWNER, plans());
        assertTrue(guard.intersects(OWNER, new Bounds(1000, 0, 60, 1001, 100, 61)),
                "a potential rotated cap/ramp can occupy beyond the basic wall+32 corridor");
        assertFalse(guard.intersects(OWNER, new Bounds(1000, 0, 69, 1001, 100, 70)));
        assertEquals(new Bounds(-30, -33, -15, 30, 3, 15),
                local.plaincraft.greatwall.component.EndCap.potentialLocalBounds());
    }
    /** 已发布范围外的查询应返回无保护，避免中断区块植被生成。 */
    @Test void unknownOrReleasedOwnerIsNotSuppressedAndNeverThrows() {
        var guard = new VegetationGuard();
        var bounds = new Bounds(1000, 0, 0, 1010, 100, 1);
        assertFalse(guard.intersects(OWNER, bounds), "a missing snapshot suppresses nothing");
        assertEquals(1L, guard.misses(), "and the miss stays observable");
        guard.publish(OWNER, new PlanWindow(List.of()));
        assertFalse(guard.intersects(OWNER, bounds), "explicit empty proof differs from missing snapshot");
        // 重复发布同一区块应更新走廊范围。
        guard.publish(OWNER, plans());
        assertTrue(guard.intersects(OWNER, bounds), "the republished corridor suppresses again");
        guard.release(OWNER);
        assertFalse(guard.intersects(OWNER, bounds), "a released owner is not an error either");
        assertEquals(0, guard.leases());
    }

    /** 无法触及任何已发布走廊的区块，应在空间粗筛阶段返回。 */
    @Test void envelopeRejectsFarChunksAndAdmitsTheBandAndItsMargin() {
        var guard = new VegetationGuard();
        assertFalse(guard.mayAffect(OWNER, 8), "nothing published yet: nothing to suppress");
        guard.publish(OWNER, plans());
        // 所属区块覆盖 X=992..1007、Z=0..15，发布范围位于 X=1000..1004。
        assertTrue(guard.mayAffect(OWNER, 8), "the owning chunk itself is inside the band");
        assertTrue(guard.mayAffect(new ChunkKey("minecraft:overworld", 62, 0), 8), "same chunk, same answer");
        assertFalse(guard.mayAffect(new ChunkKey("minecraft:overworld", 200, 0), 8),
                "a chunk far along x cannot touch the band");
        assertFalse(guard.mayAffect(new ChunkKey("minecraft:overworld", 62, 400), 8),
                "a chunk far along z cannot touch the band");
    }

    @Test void adjacentOwnerCanQueryTheWholeCanopyWithoutItsOwnLease() {
        var guard = new VegetationGuard();
        guard.publish(OWNER, plans());
        var neighbor = new ChunkKey(OWNER.dimension(), 62, 4);
        var canopy = new Bounds(1000, 84, 64, 1008, 110, 82);
        assertTrue(guard.mayAffect(neighbor, 16));
        assertTrue(guard.intersects(neighbor, canopy), "邻块树冠仍触及已发布走廊");
        assertEquals(1, guard.leases(), "查询不能创建归属租约");
        assertEquals(1, guard.misses(), "缺少归属快照仍须单独计数");
        assertFalse(guard.intersects(neighbor, new Bounds(1000, 84, 69, 1008, 110, 82)));

        guard.publish(neighbor, new PlanWindow(List.of()));
        assertTrue(guard.intersects(neighbor, canopy), "空的本块证据不能遮掉相邻走廊");
        assertEquals(2, guard.misses());
    }

    @Test void sharedCorridorRemainsUntilItsLastLeaseIsReleased() {
        var guard = new VegetationGuard();
        var corridor = CorridorIndex.prepareStartupWindow(plans(), OWNER.dimension());
        var second = new ChunkKey(OWNER.dimension(), 63, 0);
        var neighbor = new ChunkKey(OWNER.dimension(), 62, 4);
        var canopy = new Bounds(1000, 84, 64, 1008, 110, 82);
        guard.publishPrepared(OWNER, corridor);
        guard.publishPrepared(OWNER, corridor);
        guard.publishPrepared(second, corridor);
        assertEquals(2, guard.leases());
        guard.release(OWNER);
        assertTrue(guard.intersects(neighbor, canopy));
        guard.release(second);
        assertFalse(guard.mayAffect(neighbor, 16), "最后一份引用释放后粗筛同步撤回");
        assertFalse(guard.intersects(neighbor, canopy));
        assertEquals(0, guard.leases());
    }

    @Test void replacingOneOwnerPreservesOtherOwnersOldAndNewCorridors() {
        var guard = new VegetationGuard();
        var second = new ChunkKey(OWNER.dimension(), 63, 0);
        var neighbor = new ChunkKey(OWNER.dimension(), 62, 4);
        var original = CorridorIndex.prepareStartupWindow(plans(), OWNER.dimension());
        var moved = new CorridorIndex(OWNER.dimension(),
                List.of(new Bounds(2000, Integer.MIN_VALUE, 0, 2010, Integer.MAX_VALUE, 10)));
        guard.publishPrepared(OWNER, original);
        guard.publishPrepared(second, original);
        guard.publishPrepared(OWNER, moved);
        assertTrue(guard.intersects(neighbor, new Bounds(1000, 84, 64, 1008, 110, 82)));
        assertTrue(guard.intersects(OWNER, new Bounds(2000, 84, 0, 2001, 110, 1)));
        guard.release(second);
        assertFalse(guard.mayAffect(neighbor, 16));
        assertFalse(guard.intersects(neighbor, new Bounds(1000, 84, 64, 1008, 110, 82)));
        assertTrue(guard.intersects(OWNER, new Bounds(2000, 84, 0, 2001, 110, 1)));
    }

    @Test void nearbyQueriesKeepCorridorHolesAndDimensionIdentity() {
        var guard = new VegetationGuard();
        var corridor = new CorridorIndex(OWNER.dimension(), List.of(
                new Bounds(0, Integer.MIN_VALUE, 0, 16, Integer.MAX_VALUE, 16),
                new Bounds(256, Integer.MIN_VALUE, 0, 272, Integer.MAX_VALUE, 16)));
        guard.publishPrepared(OWNER, corridor);
        assertFalse(guard.mayAffect(new ChunkKey(OWNER.dimension(), 8, 0), 16),
                "走廊并集的空洞不应触发植被查询");
        var sameCoordinates = new ChunkKey("minecraft:the_nether", 0, 0);
        assertFalse(guard.mayAffect(sameCoordinates, 16));
        assertFalse(guard.intersects(sameCoordinates, new Bounds(0, 0, 0, 1, 10, 1)));
        assertThrows(IllegalArgumentException.class, () -> guard.publishPrepared(sameCoordinates, corridor));
    }

    private static PlanWindow plans() {
        var recipe = PlanningFixtures.recipe(0);
        var geometry = PlanningFixtures.geometry(recipe, 0, java.util.Optional.empty());
        var stations = new StationTable(List.of(new Station(0, new Point2q(1000L * 256, 0), 84, 0),
                new Station(4 * 256, new Point2q(1004L * 256, 0), 84, 0)), List.of(), PlanningFixtures.HASH);
        return new PlanWindow(List.of(new SegmentPlan(geometry,
                new PrefixSummary(0, 0, java.util.Optional.empty(), PlanningFixtures.HASH), stations, List.of(), PlanningFixtures.HASH)));
    }
}
