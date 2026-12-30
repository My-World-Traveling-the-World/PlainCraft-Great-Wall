package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import local.plaincraft.greatwall.geometry.FixedMath;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/**
 * 已解析结构包围盒的网格空间索引，为候选绕行点提供带边距的占地查询。
 * 查询先定位所在网格，再检查该网格内的结构盒。
 */
public final class StructureObstacleIndex {
    /** 端楼占地筛查的固定外沿，单位为格。 */
    public static final int ENDPOINT_MARGIN = 8;

    /** 显式障碍输入的部件边界及原始起点，索引不负责加载或生成其它建筑。 */
    public record OwnedBox(String structureId, long startChunkKey, BoundingBox box) {}

    private static final int CELL_BITS = 6; // 网格边长为 64 格。
    private static final int CELL_SIZE = 1 << CELL_BITS;
    private final Map<Long, List<BoundingBox>> cells = new HashMap<>();
    private final int marginBlocks;

    private StructureObstacleIndex(int marginBlocks) {
        this.marginBlocks = marginBlocks;
    }

    public static StructureObstacleIndex of(List<OwnedBox> boxes, int marginBlocks) {
        var index = new StructureObstacleIndex(marginBlocks);
        if (boxes != null) {
            for (OwnedBox owned : boxes) index.add(owned.box());
        }
        return index;
    }

    public static StructureObstacleIndex empty(int marginBlocks) {
        return new StructureObstacleIndex(marginBlocks);
    }

    private void add(BoundingBox box) {
        if (box == null) return;
        int minCellX = Math.floorDiv(box.minX() - marginBlocks, CELL_SIZE);
        int maxCellX = Math.floorDiv(box.maxX() + marginBlocks, CELL_SIZE);
        int minCellZ = Math.floorDiv(box.minZ() - marginBlocks, CELL_SIZE);
        int maxCellZ = Math.floorDiv(box.maxZ() + marginBlocks, CELL_SIZE);
        for (int cx = minCellX; cx <= maxCellX; cx++) {
            for (int cz = minCellZ; cz <= maxCellZ; cz++) {
                cells.computeIfAbsent(cellKey(cx, cz), ignored -> new ArrayList<>()).add(box);
            }
        }
    }

    /** 仅按水平占地检查 Q8 列坐标，忽略结构高程。 */
    public boolean blocked(long xQ8, long zQ8) {
        return blocked(xQ8, zQ8, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    /** 同时检查水平占地和给定高度带，只有三维范围相交的结构才阻挡该候选。 */
    public boolean blocked(long xQ8, long zQ8, int minY, int maxY) {
        if (cells.isEmpty()) return false;
        int blockX = FixedMath.floorBlock(xQ8);
        int blockZ = FixedMath.floorBlock(zQ8);
        var cell = cells.get(cellKey(Math.floorDiv(blockX, CELL_SIZE), Math.floorDiv(blockZ, CELL_SIZE)));
        if (cell == null) return false;
        for (BoundingBox box : cell) {
            if (blockX >= box.minX() - marginBlocks && blockX <= box.maxX() + marginBlocks
                    && blockZ >= box.minZ() - marginBlocks && blockZ <= box.maxZ() + marginBlocks
                    && maxY >= box.minY() && minY <= box.maxY()) {
                return true;
            }
        }
        return false;
    }

    public int boxCount() {
        int count = 0;
        for (var cell : cells.values()) count += cell.size();
        return count;
    }

    /** 楼体比墙宽，必须按整个旋转后的占地查相交，不能只避让中心列。 */
    boolean intersects(local.plaincraft.greatwall.model.WallTypes.Bounds bounds, int minY, int maxYExclusive) {
        int maxX = bounds.maxXExclusive() - 1, maxZ = bounds.maxZExclusive() - 1;
        for (int x = bounds.minX() >> CELL_BITS; x <= maxX >> CELL_BITS; x++) {
            for (int z = bounds.minZ() >> CELL_BITS; z <= maxZ >> CELL_BITS; z++) {
                var boxes = cells.get(cellKey(x, z));
                if (boxes == null) continue;
                for (var box : boxes) if (bounds.minX() <= box.maxX() + marginBlocks
                        && maxX >= box.minX() - marginBlocks && bounds.minZ() <= box.maxZ() + marginBlocks
                        && maxZ >= box.minZ() - marginBlocks && minY <= box.maxY() && maxYExclusive > box.minY()) return true;
            }
        }
        return false;
    }

    private static long cellKey(int cx, int cz) {
        return ((long) cx << 32) ^ (cz & 0xffffffffL);
    }
}
