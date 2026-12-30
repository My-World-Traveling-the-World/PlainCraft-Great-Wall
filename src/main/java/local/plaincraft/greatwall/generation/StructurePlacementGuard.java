package local.plaincraft.greatwall.generation;

import java.util.concurrent.ConcurrentHashMap;
import local.plaincraft.greatwall.model.WallTypes.Bounds;
import local.plaincraft.greatwall.model.WallTypes.SiteId;

/** 按已编译墙列的真实三维范围取消冲突结构；每个世界独立持有，不扩大精采范围。 */
public final class StructurePlacementGuard {
    public static final int MARGIN = 16;
    private final ConcurrentHashMap<Long, Columns> columns = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, int[]> clearanceBorders = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SiteId, Integer> buildingDecks = new ConcurrentHashMap<>();

    boolean hasFootprint(int x, int z) { return columns.containsKey(key(x, z)); }

    void publishBorder(int x, int z, WallClearance.Outline outline) {
        // 同楼的马道与底板常在不同区块。新发计划和重开读盘都在这里恢复冻结的马道层。
        outline.footings.publishDecks(buildingDecks);
        var heights = outline.edgeHeights();
        if (heights == null) clearanceBorders.remove(key(x, z));
        else clearanceBorders.put(key(x, z), heights);
    }

    Integer buildingDeck(SiteId site) { return buildingDecks.get(site); }

    /** 只读本世界冻结的施工计划，包含斜对角的一格收坡，邻块无需加载。 */
    int[][] bordersAround(int x, int z) {
        int[][] result = null;
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) continue;
                var edge = clearanceBorders.get(key(x + dx, z + dz));
                if (edge == null) continue;
                if (result == null) result = new int[9][];
                result[4 + dz * 3 + dx] = edge;
            }
        }
        return result;
    }

    /** 只有平面占地的调用方保留整列语义，正式施工计划应传入已有高度数组。 */
    public void mark(int chunkX, int chunkZ, long[] mask) {
        mark(chunkX, chunkZ, mask, null, null);
    }

    /** 位图与高度合为不可变快照发布，不能让生成线程读到半份列。 */
    public void mark(int chunkX, int chunkZ, long[] mask, int[] minY, int[] maxY) {
        if ((mask[0] | mask[1] | mask[2] | mask[3]) == 0) return;
        columns.compute(key(chunkX, chunkZ), (key, old) -> {
            var merged = old == null ? new Columns(new long[4], new int[256], new int[256])
                    : new Columns(old.bits.clone(), old.minY.clone(), old.maxY.clone());
            for (int word = 0; word < 4; word++) {
                long remaining = mask[word];
                while (remaining != 0) {
                    int bit = word * 64 + Long.numberOfTrailingZeros(remaining);
                    int low = minY == null ? Integer.MIN_VALUE : minY[bit];
                    int high = maxY == null ? Integer.MAX_VALUE : maxY[bit];
                    long flag = 1L << (bit & 63);
                    if ((merged.bits[word] & flag) != 0) {
                        low = Math.min(low, merged.minY[bit]);
                        high = Math.max(high, merged.maxY[bit]);
                    }
                    merged.bits[word] |= flag;
                    merged.minY[bit] = low;
                    merged.maxY[bit] = high;
                    remaining &= remaining - 1;
                }
            }
            return merged;
        });
    }

    public boolean intersects(Bounds structure) {
        return intersects(structure, MARGIN);
    }

    /** 小型景观按自身冠幅和路边留空查询，不套用整座建筑的缓冲带。 */
    boolean intersects(Bounds structure, int margin) {
        if (columns.isEmpty()) return false;
        // 将查询盒外扩等价于将每个占地列外扩；无需为16格边距存九倍重复列。
        int x0 = structure.minX() - margin, z0 = structure.minZ() - margin;
        int x1 = structure.maxXExclusive() - 1 + margin, z1 = structure.maxZExclusive() - 1 + margin;
        for (int cx = x0 >> 4; cx <= x1 >> 4; cx++) {
            int left = Math.max(0, x0 - cx * 16), right = Math.min(15, x1 - cx * 16);
            long row = ((1L << (right - left + 1)) - 1) << left;
            for (int cz = z0 >> 4; cz <= z1 >> 4; cz++) {
                var mask = columns.get(key(cx, cz));
                if (mask == null) continue;
                int top = Math.max(0, z0 - cz * 16), bottom = Math.min(15, z1 - cz * 16);
                for (int z = top; z <= bottom; z++) {
                    long matching = mask.bits[z >> 2] & (row << ((z & 3) * 16));
                    while (matching != 0) {
                        int bit = (z >> 2) * 64 + Long.numberOfTrailingZeros(matching);
                        if (mask.minY[bit] < structure.maxYExclusive()
                                && mask.maxY[bit] >= structure.minY()) return true;
                        matching &= matching - 1;
                    }
                }
            }
        }
        return false;
    }

    private static long key(int x, int z) { return ((long) x << 32) ^ Integer.toUnsignedLong(z); }
    private record Columns(long[] bits, int[] minY, int[] maxY) {}
}
