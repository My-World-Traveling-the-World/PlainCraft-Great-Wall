package local.plaincraft.greatwall.compat.biome;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import local.plaincraft.greatwall.generation.CorridorIndex;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;

/**
 * 由冻结窗口编译归属区块的水平走廊掩码。
 * 硬保护域 H、外扩群系域 B 和两条景观带分别存为位图。群系写入检查四格列，完整树木足迹向共享走廊索引查询。
 * 编译器在所属线程构建位图，发布后的位图按只读约定使用。
 */
public final class RouteBiomeMask {
    /** 硬保护域 H 向外扩展的格数，得到群系域 B。 */
    public static final int BIOME_GROWTH = 64;
    /** 低景观带距离区间为 LOW_MIN <= d < LOW_MAX。 */
    public static final int LOW_MIN = 8;
    public static final int LOW_MAX = 32;
    /** 边缘景观带距离区间为 EDGE_MIN <= d < EDGE_MAX。 */
    public static final int EDGE_MIN = 32;
    public static final int EDGE_MAX = 64;
    /** 每个瓦片覆盖 16×16 列，每个位平面占 32 字节。 */
    private static final int TILE_BITS = 16;
    private static final int PLANE_LONGS = 4;
    private static final int PLANES = 4;

    /** 生成该掩码的生产会话身份。 */
    public record MaskKey(UUID session, String dimension, String recipeHash, long registryEpoch,
                          int ownerX, int ownerZ) {
        public MaskKey {
            Objects.requireNonNull(session, "session");
            Objects.requireNonNull(dimension, "dimension");
            Objects.requireNonNull(recipeHash, "recipeHash");
        }
    }

    /** 一个 16×16 列瓦片的四个位平面，每个平面包含 256 位；数组按只读约定使用。 */
    public record TileBits(long[] hard, long[] biome, long[] low, long[] edge) {
        public TileBits {
            requirePlane(hard, "hard");
            requirePlane(biome, "biome");
            requirePlane(low, "low");
            requirePlane(edge, "edge");
        }

        private static void requirePlane(long[] plane, String name) {
            if (plane == null || plane.length != PLANE_LONGS) {
                throw new IllegalArgumentException(name + " plane must hold " + PLANE_LONGS + " longs");
            }
        }
    }

    private final MaskKey key;
    private final Map<Long, TileBits> tiles;
    private final CorridorIndex corridor;
    private final int writeRadius;
    private final Bounds domain;

    private RouteBiomeMask(MaskKey key, Map<Long, TileBits> tiles, CorridorIndex corridor,
                           int writeRadius, Bounds domain) {
        this.key = key;
        this.tiles = Map.copyOf(tiles);
        this.corridor = corridor;
        this.writeRadius = writeRadius;
        this.domain = domain;
    }

    public MaskKey key() { return key; }
    /** 运行时按索引身份识别已覆盖当前全部窗口的掩码。 */
    CorridorIndex corridor() { return corridor; }
    public List<Bounds> hardBoxes() { return corridor.boxes(); }
    public int writeRadius() { return writeRadius; }
    public int tileCount() { return tiles.size(); }
    /** 该掩码位图可回答的水平半开矩形范围。 */
    public Bounds domain() { return domain; }

    /** 四格列中任一方块属于群系域 B 即命中，四格取整最多向各侧扩展三格。 */
    public boolean paintQuart(int blockX, int blockZ) {
        for (int dx = 0; dx < 4; dx++) {
            for (int dz = 0; dz < 4; dz++) {
                if (biomeAt(blockX + dx, blockZ + dz)) return true;
            }
        }
        return false;
    }

    /** 完整特征足迹与硬保护盒并集的精确水平相交检查。 */
    public boolean touchesHard(Bounds completeFeatureBounds) {
        // 树冠可伸出本区块的掩码范围，因此仍向共享索引查询整片足迹。
        return corridor.intersects(completeFeatureBounds);
    }

    /** 查询单格列是否属于硬保护域 H。 */
    public boolean hardAt(int blockX, int blockZ) {
        return test(0, blockX, blockZ);
    }

    /** 查询单格列是否属于由 H 外扩得到的群系域 B。 */
    public boolean biomeAt(int blockX, int blockZ) {
        return test(1, blockX, blockZ);
    }

    /** 查询单格列是否属于低景观带。 */
    public boolean lowAt(int blockX, int blockZ) {
        return test(2, blockX, blockZ);
    }

    /** 查询单格列是否属于边缘景观带。 */
    public boolean edgeAt(int blockX, int blockZ) {
        return test(3, blockX, blockZ);
    }

    private boolean test(int plane, int blockX, int blockZ) {
        var tile = tiles.get(tileKey(Math.floorDiv(blockX, TILE_BITS), Math.floorDiv(blockZ, TILE_BITS)));
        if (tile == null) {
            throw new WallFailure(FailureCode.MISSING_FEATURES_PLAN,
                    "column outside compiled corridor mask " + blockX + "," + blockZ);
        }
        int localX = Math.floorMod(blockX, TILE_BITS);
        int localZ = Math.floorMod(blockZ, TILE_BITS);
        int index = localX * TILE_BITS + localZ;
        long[] selected = switch (plane) {
            case 0 -> tile.hard();
            case 1 -> tile.biome();
            case 2 -> tile.low();
            default -> tile.edge();
        };
        return (selected[index >>> 6] & (1L << (index & 63))) != 0L;
    }

    private static long tileKey(int tileX, int tileZ) {
        return ((long) tileX << 32) | (tileZ & 0xFFFFFFFFL);
    }

    /** 创建仅供所属线程使用的可变编译器。 */
    public static Builder builder(MaskKey key, PlanWindow plans, int writeRadius) {
        return new Builder(key, CorridorIndex.prepare(plans, key.dimension()), writeRadius);
    }

    /** 所属线程的掩码编译器，生成后续只读使用的 RouteBiomeMask。 */
    public static final class Builder {
        private final MaskKey key;
        private final CorridorIndex corridor;
        private final int writeRadius;
        private final RouteBiomeTileCache sharedTiles;
        private final Map<Long, TileBits> tiles = new LinkedHashMap<>();

        private Builder(MaskKey key, CorridorIndex corridor, int writeRadius) {
            this(key, corridor, writeRadius, null);
        }

        private Builder(MaskKey key, CorridorIndex corridor, int writeRadius, RouteBiomeTileCache sharedTiles) {
            if (writeRadius < 0) throw new IllegalArgumentException("negative write radius");
            this.key = Objects.requireNonNull(key);
            if (!key.dimension().equals(corridor.dimension())) {
                throw new IllegalArgumentException("群系掩码与走廊索引维度不一致");
            }
            this.corridor = corridor;
            this.writeRadius = writeRadius;
            this.sharedTiles = sharedTiles;
        }

        /**
         * 编译以归属区块为中心、边长 2 * writeRadius + 1 个区块的位图。
         * 完整树木足迹查询仍使用共享走廊索引，不受本地位图范围限制。
         */
        public void compile(int chunkMinX, int chunkMinZ) {
            int span = 2 * writeRadius + 1;
            int ownerTileX = Math.floorDiv(chunkMinX, TILE_BITS);
            int ownerTileZ = Math.floorDiv(chunkMinZ, TILE_BITS);
            for (int tileX = ownerTileX - writeRadius; tileX <= ownerTileX + writeRadius; tileX++) {
                for (int tileZ = ownerTileZ - writeRadius; tileZ <= ownerTileZ + writeRadius; tileZ++) {
                    long tileKey = tileKey(tileX, tileZ);
                    if (tiles.containsKey(tileKey)) continue;
                    int originX = tileX * TILE_BITS;
                    int originZ = tileZ * TILE_BITS;
                    tiles.put(tileKey, sharedTiles == null ? plane(originX, originZ)
                            : sharedTiles.get(corridor, tileKey, () -> plane(originX, originZ)));
                }
            }
            if (tiles.size() > span * span) {
                throw new WallFailure(FailureCode.CAPACITY, "corridor mask tile span exceeds write radius");
            }
        }

        private TileBits plane(int originX, int originZ) {
            long[][] planes = new long[PLANES][PLANE_LONGS];
            for (int localX = 0; localX < TILE_BITS; localX++) {
                for (int localZ = 0; localZ < TILE_BITS; localZ++) {
                    int blockX = originX + localX;
                    int blockZ = originZ + localZ;
                    long distance = corridor.distance(blockX, blockZ);
                    int index = localX * TILE_BITS + localZ;
                    set(planes[0], index, distance == 0L);
                    set(planes[1], index, distance <= BIOME_GROWTH);
                    set(planes[2], index, distance >= LOW_MIN && distance < LOW_MAX);
                    set(planes[3], index, distance >= EDGE_MIN && distance < EDGE_MAX);
                }
            }
            return new TileBits(planes[0], planes[1], planes[2], planes[3]);
        }

        private static void set(long[] plane, int index, boolean value) {
            if (value) plane[index >>> 6] |= 1L << (index & 63);
        }

        public RouteBiomeMask build() {
            if (tiles.isEmpty()) {
                throw new WallFailure(FailureCode.MISSING_FEATURES_PLAN, "empty corridor mask compile");
            }
            int minTileX = Integer.MAX_VALUE, maxTileX = Integer.MIN_VALUE;
            int minTileZ = Integer.MAX_VALUE, maxTileZ = Integer.MIN_VALUE;
            for (long packed : tiles.keySet()) {
                int tileX = (int) (packed >> 32);
                int tileZ = (int) packed;
                minTileX = Math.min(minTileX, tileX); maxTileX = Math.max(maxTileX, tileX);
                minTileZ = Math.min(minTileZ, tileZ); maxTileZ = Math.max(maxTileZ, tileZ);
            }
            var domain = new Bounds(Math.multiplyExact(minTileX, TILE_BITS), Integer.MIN_VALUE,
                    Math.multiplyExact(minTileZ, TILE_BITS),
                    Math.multiplyExact(Math.addExact(maxTileX, 1), TILE_BITS), Integer.MAX_VALUE,
                    Math.multiplyExact(Math.addExact(maxTileZ, 1), TILE_BITS));
            return new RouteBiomeMask(key, tiles, corridor, writeRadius, domain);
        }
    }

    /** 编译单个归属区块的掩码，供测试和诊断使用。 */
    public static RouteBiomeMask compile(MaskKey key, PlanWindow plans, int writeRadius,
                                         int chunkMinX, int chunkMinZ) {
        var builder = builder(key, plans, writeRadius);
        builder.compile(chunkMinX, chunkMinZ);
        return builder.build();
    }

    /** 编译单个归属域的位图，最近距离按完整走廊计算。 */
    static RouteBiomeMask compilePrepared(MaskKey key, CorridorIndex corridor, int writeRadius,
            int chunkMinX, int chunkMinZ) {
        return compilePrepared(key, corridor, writeRadius, chunkMinX, chunkMinZ, null);
    }

    /** 只共享同走廊的只读瓦片，每个归属区块仍单独持有掩码域与租约。 */
    static RouteBiomeMask compilePrepared(MaskKey key, CorridorIndex corridor, int writeRadius,
            int chunkMinX, int chunkMinZ, RouteBiomeTileCache sharedTiles) {
        var builder = new Builder(key, corridor, writeRadius, sharedTiles);
        builder.compile(chunkMinX, chunkMinZ);
        return builder.build();
    }
}
