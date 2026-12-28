package local.plaincraft.greatwall.compat.road;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.compat.biome.RouteBiomeMask;
import local.plaincraft.greatwall.generation.CorridorIndex;
import local.plaincraft.greatwall.model.WallTypes.Bounds;

/**
 * 供道路查询长城占地。水平位图负责粗筛，逐列高程负责实际挖填保护。
 *
 * <p>施工计划同时发布实体与自有净空。只有缺少高度的展示模板沿用整列保护。
 * 会话清空后不复用旧位图或查询未命中结果。
 */
public final class WallRoadGuard {
    /** 水平保护余量覆盖墙脚与相邻挖填。 */
    private static final int MARGIN = 2;
    /** 墙体上下保留四格，供道路净空和桥隧支撑避让。 */
    private static final int VERTICAL_TOLERANCE = 4;

    private static final Map<Long, Columns> MASKS = new ConcurrentHashMap<>();
    /** 展示模板在落块前发布的平面占地，格式为最小 X、最小 Z、最大 X、最大 Z。 */
    private static final java.util.List<int[]> RECTS = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** 整窗发布共用同一索引对象；按引用去重，不按区块重复保存整条群系走廊。 */
    private static final java.util.concurrent.CopyOnWriteArrayList<CorridorIndex> BIOME_CORRIDORS =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    /** 仅加速写入查找，必须仍属于当前会话的占地表。 */
    private static final ThreadLocal<Cache> MARK = ThreadLocal.withInitial(Cache::new);
    private static volatile long lastMarkMillis;
    private static final java.util.concurrent.atomic.AtomicLong GENERATION = new java.util.concurrent.atomic.AtomicLong();

    /** 一次清空使旧的占地发布回执失效，即使下一次遇到完全相同的施工哈希。 */
    public static long generation() { return GENERATION.get(); }

    private static final class Cache {
        long key = Long.MIN_VALUE;
        Columns mask;
    }

    /** 位图和高度在同一把锁内发布，避免读到已标记但没有高程的半份列。 */
    private static final class Columns {
        final long[] bits = new long[4];
        final int[] minY = new int[256];
        final int[] maxY = new int[256];

        void include(int bit, int low, int high) {
            long flag = 1L << (bit & 63);
            if ((bits[bit >> 6] & flag) == 0) {
                minY[bit] = low;
                maxY[bit] = high;
                bits[bit >> 6] |= flag;
            } else {
                minY[bit] = Math.min(minY[bit], low);
                maxY[bit] = Math.max(maxY[bit], high);
            }
        }

        boolean contains(int bit, int y, int padding) {
            return (bits[bit >> 6] & (1L << (bit & 63))) != 0
                    && (long) y >= (long) minY[bit] - padding
                    && (long) y <= (long) maxY[bit] + padding;
        }

        boolean intersectsHeight(int bit, int low, int high, int padding) {
            return (bits[bit >> 6] & (1L << (bit & 63))) != 0
                    && (long) minY[bit] <= (long) high + padding
                    && (long) maxY[bit] >= (long) low - padding;
        }
    }

    private WallRoadGuard() {
    }

    /** 直接复用已编译走廊，查询时只读真实保护盒的并集及群系扩边。 */
    public static void publishBiomeCorridor(CorridorIndex corridor) {
        if (!"minecraft:overworld".equals(corridor.dimension())) {
            throw new IllegalArgumentException("道路群系停铺范围只属于主世界");
        }
        if (!corridor.boxes().isEmpty() && BIOME_CORRIDORS.addIfAbsent(corridor)) {
            lastMarkMillis = System.currentTimeMillis();
        }
    }

    /** 按需快照已发布的主世界群系区块，低 32 位 X，高 32 位 Z，供 Chunky 显式预生成。 */
    public static long[] publishedBiomeChunks() {
        var chunks = new java.util.LinkedHashSet<Long>();
        int growth = RouteBiomeMask.BIOME_GROWTH;
        for (var corridor : BIOME_CORRIDORS) {
            for (var box : corridor.boxes()) {
                // 群系列与区块边界对齐，因此直接外扩每个半开盒，再转换为闭区间。
                int x0 = Math.floorDiv(box.minX() - growth, 16);
                int x1 = Math.floorDiv(box.maxXExclusive() - 1 + growth, 16);
                int z0 = Math.floorDiv(box.minZ() - growth, 16);
                int z1 = Math.floorDiv(box.maxZExclusive() - 1 + growth, 16);
                for (int z = z0; z <= z1; z++) {
                    for (int x = x0; x <= x1; x++) chunks.add((long) z << 32 | (x & 0xffffffffL));
                }
            }
        }
        return chunks.stream().mapToLong(Long::longValue).toArray();
    }

    /** 当前列所在四格群系单元被涂写时停铺，与实际群系写入分辨率一致。 */
    public static boolean biomeExcludesRoad(int x, int z) {
        return biomeExcludesRoad(x, z, 0);
    }

    /** 检查包含端点的水平包围盒是否碰到实际长城群系停铺范围。 */
    public static boolean biomeExcludesRoadBox(int minX, int minZ, int maxX, int maxZ) {
        return minX <= maxX && minZ <= maxZ && biomeIntersects(minX, minZ, maxX, maxZ);
    }

    /** 检查完整方形路幅涉及的群系单元；半径仅表示路幅，不再额外增加墙脚余量。 */
    public static boolean biomeExcludesRoad(int x, int z, int radius) {
        long reach = Math.max(0, radius);
        return biomeIntersects((long) x - reach, (long) z - reach, (long) x + reach, (long) z + reach);
    }

    /** 建筑的水平粗筛，正式整座取消还须核对实际四格高度带。 */
    public static boolean biomeExcludesStructure(Bounds structure) {
        return biomeIntersects(structure.minX(), structure.minZ(),
                (long) structure.maxXExclusive() - 1, (long) structure.maxZExclusive() - 1);
    }

    /**
     * 群系三维相交才取消整座结构。读取已有区块的实际群系，缺证列交回后续加载复核，
     * 不能把地下独立结构仅凭 XZ 投影判为挡墙。
     */
    public static boolean biomeExcludesStructure(Bounds structure, BiomeColumn biomes) {
        if (!biomeExcludesStructure(structure)) return false;
        int firstX = Math.floorDiv(structure.minX(), 4) * 4;
        int firstZ = Math.floorDiv(structure.minZ(), 4) * 4;
        for (int x = firstX; x < structure.maxXExclusive(); x += 4) {
            for (int z = firstZ; z < structure.maxZExclusive(); z += 4) {
                if (!biomeExcludesRoad(x, z)) continue;
                if (biomes.intersects(x + 2, z + 2, structure.minY(), structure.maxYExclusive())) return true;
            }
        }
        return false;
    }

    /** 查询四格列中给定方块高度半开区间是否确实含有长城群系。 */
    @FunctionalInterface
    public interface BiomeColumn {
        boolean intersects(int x, int z, int minY, int maxYExclusive);
    }

    /** 输入水平边界均包含端点，长矩形保持原状，避免用包围圆扩大禁建带。 */
    private static boolean biomeIntersects(long firstX, long firstZ, long lastX, long lastZ) {
        if (BIOME_CORRIDORS.isEmpty()) return false;
        int minX = coordinate(Math.floorDiv(firstX, 4L) * 4L - RouteBiomeMask.BIOME_GROWTH);
        int minZ = coordinate(Math.floorDiv(firstZ, 4L) * 4L - RouteBiomeMask.BIOME_GROWTH);
        int maxX = coordinate(Math.floorDiv(lastX, 4L) * 4L + 4L + RouteBiomeMask.BIOME_GROWTH);
        int maxZ = coordinate(Math.floorDiv(lastZ, 4L) * 4L + 4L + RouteBiomeMask.BIOME_GROWTH);
        var query = new Bounds(minX, Integer.MIN_VALUE, minZ, maxX, Integer.MAX_VALUE, maxZ);
        for (var corridor : BIOME_CORRIDORS) if (corridor.intersects(query)) return true;
        return false;
    }

    private static int coordinate(long value) {
        return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, value));
    }

    static int biomeCorridorCount() { return BIOME_CORRIDORS.size(); }

    /** 展示模板落块前公布占地，使道路从开始就避让。 */
    public static void publishRect(int minX, int minZ, int maxX, int maxZ) {
        // 重开会重新发布同一组展示模板，去重避免查询成本随加载次数增加。
        for (int[] r : RECTS) {
            if (r[0] == minX && r[1] == minZ && r[2] == maxX && r[3] == maxZ) {
                lastMarkMillis = System.currentTimeMillis();
                return;
            }
        }
        RECTS.add(new int[]{minX, minZ, maxX, maxZ});
        lastMarkMillis = System.currentTimeMillis();
        GreatWallMod.LOGGER.info("[GreatWall:road] ROAD_GUARD_RECT {} {} {} {} (total {})",
                minX, minZ, maxX, maxZ, RECTS.size());
    }

    /** 清除展示模板矩形。逐列占地随 {@link #clear()} 一起清除。 */
    public static void clearRects() {
        RECTS.clear();
    }

    /** 返回矩形的深复制，供展示完成标记使用。 */
    public static java.util.List<int[]> rectangles() {
        return RECTS.stream().map(int[]::clone).toList();
    }

    private static boolean inRect(int x, int z) {
        return inRect(x, z, MARGIN);
    }

    private static boolean inRect(int x, int z, int pad) {
        for (int[] r : RECTS) {
            if (x >= r[0] - pad && x <= r[2] + pad && z >= r[1] - pad && z <= r[3] + pad) return true;
        }
        return false;
    }

    private static boolean intersectsRect(long minX, long minZ, long maxX, long maxZ) {
        for (int[] r : RECTS) {
            int left = r[0] - MARGIN, right = r[2] + MARGIN;
            int top = r[1] - MARGIN, bottom = r[3] + MARGIN;
            if (left <= right && top <= bottom
                    && maxX >= left && minX <= right && maxZ >= top && minZ <= bottom) return true;
        }
        return false;
    }

    /** 无高度的展示模板保留整列保护。生产写入应传入实际 Y。 */
    public static void markColumn(int x, int z) {
        markRange(x, z, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    /** 已落块的单列高度，与规划发布合并，避免施工后退化成整列禁建。 */
    public static void markColumn(int x, int y, int z) {
        markRange(x, z, y, y);
    }

    private static void markRange(int x, int z, int minY, int maxY) {
        long key = chunkKey(x, z);
        Cache markCache = MARK.get();
        Columns mask = markCache.key == key ? markCache.mask : null;
        if (mask == null || mask != MASKS.get(key)) {
            mask = MASKS.computeIfAbsent(key, unused -> new Columns());
            markCache.key = key;
            markCache.mask = mask;
        }
        synchronized (mask) {
            mask.include(((z & 15) << 4) | (x & 15), minY, maxY);
        }
        lastMarkMillis = System.currentTimeMillis();
    }

    /** 不含高度的批次沿用整列语义，供展示模板及已有调用者使用。 */
    public static void markChunk(int chunkX, int chunkZ, long a, long b, long c, long d) {
        markChunk(chunkX, chunkZ, new long[]{a, b, c, d}, null, null);
    }

    /** 一次合并区块的占地与逐列高程，避免每层体素重复查表、加锁和读时钟。 */
    public static void markChunk(int chunkX, int chunkZ, long[] bits, int[] minY, int[] maxY) {
        if ((bits[0] | bits[1] | bits[2] | bits[3]) == 0) return;
        Columns mask = MASKS.computeIfAbsent(pack(chunkX, chunkZ), unused -> new Columns());
        synchronized (mask) {
            for (int word = 0; word < 4; word++) {
                long pending = bits[word];
                while (pending != 0) {
                    int bit = (word << 6) + Long.numberOfTrailingZeros(pending);
                    mask.include(bit, minY == null ? Integer.MIN_VALUE : minY[bit],
                            maxY == null ? Integer.MAX_VALUE : maxY[bit]);
                    pending &= pending - 1;
                }
            }
        }
        lastMarkMillis = System.currentTimeMillis();
    }

    /** 标记闭区间矩形内的全部列，无高度输入时保留整列保护。 */
    public static void markBox(int minX, int minZ, int maxX, int maxZ) {
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                markColumn(x, z);
            }
        }
    }

    /** 会话结束或世界卸载时清除全部占地。 */
    public static void clear() {
        MASKS.clear();
        RECTS.clear();
        BIOME_CORRIDORS.clear();
        GENERATION.incrementAndGet();
        lastMarkMillis = 0L;
        GreatWallMod.LOGGER.info("[GreatWall:road] ROAD_GUARD_CLEARED");
    }

    /** 已标记至少一列的区块数，供诊断使用。 */
    public static int markedChunks() {
        return MASKS.size();
    }

    /** 实际高度命中已发布列及其保护余量时拒建，保留现有公开签名。 */
    public static boolean blocks(int x, int y, int z) {
        return inRect(x, z) || markedNear(x, y, z, MARGIN);
    }

    /**
     * 检查包含端点的三维包围盒是否碰到真实保护占地。
     * 展示矩形没有高度，仍保护整列；逐列计划按水平两格和竖直四格余量相交。
     */
    public static boolean blocksVolume(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (minX > maxX || minY > maxY || minZ > maxZ) return false;
        if (intersectsRect(minX, minZ, maxX, maxZ)) return true;
        return markedRectangle((long) minX - MARGIN, (long) minZ - MARGIN,
                (long) maxX + MARGIN, (long) maxZ + MARGIN, minY, maxY);
    }

    /** 距最近一次占地发布的毫秒数。 */
    public static long millisSinceLastMark() {
        long last = lastMarkMillis;
        return last == 0L ? Long.MAX_VALUE : System.currentTimeMillis() - last;
    }

    /** 是否已有逐列或展示模板占地。 */
    public static boolean hasMarks() {
        return !MASKS.isEmpty() || !RECTS.isEmpty();
    }

    /** 已发布展示模板矩形数。 */
    public static int rectCount() {
        return RECTS.size();
    }

    /** 按调用方指定的水平半径保护多格装饰，竖直余量沿用墙体约束。 */
    public static boolean blocksWithin(int x, int y, int z, int radius) {
        int reach = Math.max(MARGIN, radius);
        return inRect(x, z, reach) || markedNear(x, y, z, reach);
    }

    /** 不加水平和竖直余量的逐列高度查询，供已自行扩边的调用方使用。 */
    public static boolean blocksExact(int x, int y, int z) {
        Columns mask = MASKS.get(chunkKey(x, z));
        if (mask == null) return false;
        synchronized (mask) {
            return mask.contains(((z & 15) << 4) | (x & 15), y, 0);
        }
    }

    /** 只查水平占地。不缓存未命中，后续发布必须立即可见。 */
    public static boolean isMarked(int x, int z) {
        Columns mask = MASKS.get(chunkKey(x, z));
        if (mask == null) return false;
        int bit = ((z & 15) << 4) | (x & 15);
        synchronized (mask) {
            return (mask.bits[bit >> 6] & (1L << (bit & 63))) != 0L;
        }
    }

    /**
     * 水平粗筛包含实际保护域及两格余量，命中后需继续复核实际列与高度。
     * 不使用全地图包围盒，也不缓存未命中，后续发布立即可见。
     */
    public static boolean coarseMayAffect(int x, int z) {
        if (inRect(x, z)) return true;
        if (MASKS.isEmpty()) return false;
        int cx = x >> 4, cz = z >> 4;
        // 区块任意列已标记即进入精查，避免每个密度点都遍历水平邻域。
        if (MASKS.containsKey(pack(cx, cz))) return true;
        int lx = x & 15, lz = z & 15;
        boolean west = lx < MARGIN, east = lx >= 16 - MARGIN;
        boolean north = lz < MARGIN, south = lz >= 16 - MARGIN;
        if (!west && !east && !north && !south) return false;
        int minDx = west ? -1 : 0, maxDx = east ? 1 : 0;
        int minDz = north ? -1 : 0, maxDz = south ? 1 : 0;
        for (int dx = minDx; dx <= maxDx; dx++) {
            for (int dz = minDz; dz <= maxDz; dz++) {
                if ((dx != 0 || dz != 0) && MASKS.containsKey(pack(cx + dx, cz + dz))) return true;
            }
        }
        return false;
    }

    private static boolean markedNear(int x, int y, int z, int reach) {
        if (MASKS.isEmpty()) return false;
        return markedRectangle((long) x - reach, (long) z - reach,
                (long) x + reach, (long) z + reach, y);
    }

    /** 拆分越过整数边界的查询区间，保留坐标回绕语义，不缓存未命中结果。 */
    private static boolean markedRectangle(long minX, long minZ, long maxX, long maxZ, int y) {
        return markedRectangle(minX, minZ, maxX, maxZ, y, y);
    }

    /** 扫描水平范围内的已标列，并检查其真实高度区间是否与查询高度相交。 */
    private static boolean markedRectangle(long minX, long minZ, long maxX, long maxZ, int minY, int maxY) {
        long cycle = 1L << 32;
        if (minX < Integer.MIN_VALUE)
            return markedRectangle(minX + cycle, minZ, Integer.MAX_VALUE, maxZ, minY, maxY)
                    || markedRectangle(Integer.MIN_VALUE, minZ, maxX, maxZ, minY, maxY);
        if (maxX > Integer.MAX_VALUE)
            return markedRectangle(minX, minZ, Integer.MAX_VALUE, maxZ, minY, maxY)
                    || markedRectangle(Integer.MIN_VALUE, minZ, maxX - cycle, maxZ, minY, maxY);
        if (minZ < Integer.MIN_VALUE)
            return markedRectangle(minX, minZ + cycle, maxX, Integer.MAX_VALUE, minY, maxY)
                    || markedRectangle(minX, Integer.MIN_VALUE, maxX, maxZ, minY, maxY);
        if (maxZ > Integer.MAX_VALUE)
            return markedRectangle(minX, minZ, maxX, Integer.MAX_VALUE, minY, maxY)
                    || markedRectangle(minX, Integer.MIN_VALUE, maxX, maxZ - cycle, minY, maxY);
        int fromX = (int) minX >> 4, toX = (int) maxX >> 4;
        int fromZ = (int) minZ >> 4, toZ = (int) maxZ >> 4;
        // 大半径不枚举空旷世界；小邻域最多访问四块，避免逐列重复查表和加锁。
        long area = ((long) toX - fromX + 1) * ((long) toZ - fromZ + 1);
        if (area > Math.max(16L, MASKS.size())) {
            for (var entry : MASKS.entrySet()) {
                int cx = (int) (entry.getKey() >> 32), cz = (int) (long) entry.getKey();
                if (cx >= fromX && cx <= toX && cz >= fromZ && cz <= toZ
                        && intersects(entry.getValue(), cx, cz, minX, minZ, maxX, maxZ, minY, maxY)) return true;
            }
        } else {
            for (int cx = fromX; cx <= toX; cx++) for (int cz = fromZ; cz <= toZ; cz++) {
                Columns mask = MASKS.get(pack(cx, cz));
                if (mask != null && intersects(mask, cx, cz, minX, minZ, maxX, maxZ, minY, maxY)) return true;
            }
        }
        return false;
    }

    /** 同一块只加一次锁；行掩码不能跨16位扩散，否则会误伤旁行。 */
    private static boolean intersects(Columns mask, int cx, int cz,
            long minX, long minZ, long maxX, long maxZ, int minY, int maxY) {
        long baseX = (long) cx << 4, baseZ = (long) cz << 4;
        int left = (int) Math.max(0, minX - baseX), right = (int) Math.min(15, maxX - baseX);
        int top = (int) Math.max(0, minZ - baseZ), bottom = (int) Math.min(15, maxZ - baseZ);
        long row = ((1L << (right - left + 1)) - 1) << left;
        synchronized (mask) {
            for (int z = top; z <= bottom; z++) {
                long pending = mask.bits[z >> 2] & (row << ((z & 3) << 4));
                while (pending != 0) {
                    int bit = ((z >> 2) << 6) + Long.numberOfTrailingZeros(pending);
                    if (mask.intersectsHeight(bit, minY, maxY, VERTICAL_TOLERANCE)) return true;
                    pending &= pending - 1;
                }
            }
        }
        return false;
    }

    /** 返回本区块当前已标记列数。 */
    public static int markedColumnsIn(int chunkX, int chunkZ) {
        Columns mask = MASKS.get(pack(chunkX, chunkZ));
        if (mask == null) return 0;
        int total = 0;
        synchronized (mask) {
            for (long word : mask.bits) {
                total += Long.bitCount(word);
            }
        }
        return total;
    }

    private static long chunkKey(int x, int z) {
        return pack(x >> 4, z >> 4);
    }

    private static long pack(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL);
    }

    /** 公开竖直保护余量，避免道路侧复制常量。 */
    public static int verticalTolerance() {
        return VERTICAL_TOLERANCE;
    }

    /** 已发布区块键的不可变快照。 */
    public static List<Long> chunkKeys() {
        return List.copyOf(MASKS.keySet());
    }
}
