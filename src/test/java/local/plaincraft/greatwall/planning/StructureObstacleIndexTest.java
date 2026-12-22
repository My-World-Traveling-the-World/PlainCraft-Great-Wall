package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import local.plaincraft.greatwall.generation.CorridorStructureScan.OwnedBox;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.junit.jupiter.api.Test;

class StructureObstacleIndexTest {
    private static final int MARGIN = 2;

    private static OwnedBox box(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        return new OwnedBox("minecraft:village", 0L,
                new BoundingBox(minX, minY, minZ, maxX, maxY, maxZ));
    }

    @Test void emptyIndexNeverBlocks() {
        var index = StructureObstacleIndex.empty(MARGIN);
        assertFalse(index.blocked(100L << 8, 100L << 8));
        assertEquals(0, index.boxCount());
    }

    @Test void pointInsideBoxIsBlocked() {
        var index = StructureObstacleIndex.of(List.of(box(0, 60, 0, 31, 90, 31)), MARGIN);
        assertTrue(index.blocked(16L << 8, 16L << 8), "center of box must block");
        assertTrue(index.blocked(0L << 8, 0L << 8), "min corner is inclusive");
        assertTrue(index.blocked(31L << 8, 31L << 8), "max corner is inclusive");
    }

    @Test void pointOutsideBoxWithinMarginIsBlocked() {
        var index = StructureObstacleIndex.of(List.of(box(10, 60, 10, 20, 90, 20)), MARGIN);
        // X=8 距 minX=10 两格，位于余量内。
        assertTrue(index.blocked(8L << 8, 15L << 8));
        // X=22 距 maxX=20 两格，位于余量内。
        assertTrue(index.blocked(22L << 8, 15L << 8));
    }

    @Test void pointBeyondMarginIsNotBlocked() {
        var index = StructureObstacleIndex.of(List.of(box(10, 60, 10, 20, 90, 20)), MARGIN);
        // X=7 距 minX=10 三格，位于余量外。
        assertFalse(index.blocked(7L << 8, 15L << 8));
        // 远离障碍的查询点。
        assertFalse(index.blocked(1000L << 8, 1000L << 8));
    }

    @Test void negativeCoordinatesAreHandled() {
        var index = StructureObstacleIndex.of(List.of(box(-32, 60, -32, -1, 90, -1)), MARGIN);
        assertTrue(index.blocked(-16L << 8, -16L << 8));
        // (4,4) 距 maxX/maxZ=-1 五格，位于余量外。
        assertFalse(index.blocked(4L << 8, 4L << 8));
    }

    @Test void marginStacksWithBoxEdgesAcrossCells() {
        var index = StructureObstacleIndex.of(List.of(box(63, 60, 63, 65, 90, 65)), MARGIN);
        // 障碍跨越 64 格索引边界，两侧应通过不同单元命中。
        assertTrue(index.blocked(64L << 8, 64L << 8));
        assertTrue(index.blocked(63L << 8, 64L << 8));
    }

    @Test void sameLayerFilterIgnoresUndergroundAndSkyStructures() {
        // 结构高度 [0,40] 低于墙面带 [60,90]。
        var index = StructureObstacleIndex.of(List.of(box(0, 0, 0, 31, 40, 31)), MARGIN);
        // 平面位置重叠但高度分离时应放行。
        assertFalse(index.blocked(16L << 8, 16L << 8, 60, 90));
        // 高度带重叠时应阻挡。
        assertTrue(index.blocked(16L << 8, 16L << 8, 20, 80));
        // 忽略高度的重载继续按平面范围阻挡。
        assertTrue(index.blocked(16L << 8, 16L << 8));
    }
}
