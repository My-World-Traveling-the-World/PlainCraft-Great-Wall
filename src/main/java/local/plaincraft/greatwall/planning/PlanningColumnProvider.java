package local.plaincraft.greatwall.planning;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.ArrayList;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.component.EntranceColumns;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.model.WallTypes.Point3i;

/**
 * 将精采样索引按区块整理为实现阶段使用的 {@link PlanningColumnView}，取列时无需访问实时地形。
 *
 * <p>调用方须提供构件完整占地及地面出口可能读取的全部区块，结构保护由上层叠加。
 * 精确索引保留真实缺列，旧横截面索引才按 {@link #fillLadderHoles} 用邻近源列填补空隙。
 */
public final class PlanningColumnProvider {
    /** 旧横截面模式的最小填洞半径，兼顾斜线和端点阶梯空隙。 */
    private static final int FILL_RADIUS = 3;

    /** 按采样网格步长扩展旧横截面的填洞半径，至少保留 {@link #FILL_RADIUS}。 */
    private static int fillRadiusFor(int gridStep) {
        return Math.max(FILL_RADIUS, gridStep);
    }

    private final FineHeightIndex index;
    private record Offset(int dx, int dz) { }

    private final List<Offset> offsets;
    private final Long2ObjectMap<List<WallFinePlanner.FineColumn>> byChunk = new Long2ObjectOpenHashMap<>();

    /** 编译只依赖区块取证接口，局部证据不需要持有整条路线的精采样索引。 */
    interface ColumnSource {
        Map<Point3i, SurfaceProbe.ColumnView> columnsFor(Collection<ChunkKey> owners);
    }

    /** 已在整窗完成 XZ 裁决；局部只引用需要的桶，保留折返和隔窗的获胜样本。 */
    ColumnSource restrict(Collection<ChunkKey> captureOwners) {
        var allowed = Set.copyOf(captureOwners);
        var local = new Long2ObjectOpenHashMap<List<WallFinePlanner.FineColumn>>();
        var visited = new LongOpenHashSet();
        int margin = offsets.isEmpty() ? 0 : 1;
        for (var owner : allowed) {
            // 填洞仍要读相邻八个区块；取证范围不能按写入区块或段号裁剪。
            for (int dx = -margin; dx <= margin; dx++) for (int dz = -margin; dz <= margin; dz++) {
                long key = chunkKey(owner.x() + dx, owner.z() + dz);
                if (!visited.add(key)) continue;
                var bucket = byChunk.get(key);
                if (bucket != null) local.put(key, bucket);
            }
        }
        var order = offsets;
        return owners -> {
            // 取证请求遗漏依赖时要结案为失败，不能伪装成走廊外没有采样。
            if (!allowed.containsAll(owners)) throw new IllegalArgumentException("请求超出本窗的取证区块");
            return columnsFor(owners, local, order);
        };
    }

    /** 按当前参数确定旧横截面的填洞半径，精确索引由另一构造器分支保留缺列。 */
    public PlanningColumnProvider(FineHeightIndex index) {
        this(index, fillRadiusFor(
                local.plaincraft.greatwall.config.GreatWallConfig.parameters().fineSampleGridStep()));
    }

    public PlanningColumnProvider(FineHeightIndex index, int fillRadius) {
        this.index = Objects.requireNonNull(index, "index");
        // 新版保留真实缺列，避免把窄水或陡崖伪装成相邻干地。
        this.offsets = index.exact() ? List.of() : orderedOffsets(Math.max(FILL_RADIUS, fillRadius));
        for (var column : index.columns()) {
            byChunk.computeIfAbsent(chunkKey(column.x() >> 4, column.z() >> 4), key -> new ArrayList<>())
                    .add(column);
        }
    }

    /**
     * 返回请求区块内的列视图，旧横截面模式还会按既定半径填洞。
     *
     * @param owners 实现阶段可能读取的全部归属区块，包含构件占地与出口依赖
     */
    public Map<Point3i, SurfaceProbe.ColumnView> columnsFor(Collection<ChunkKey> owners) {
        return columnsFor(owners, byChunk, offsets);
    }

    ColumnSource source() {
        // 列取证只需桶与填洞偏移，避免通过方法引用连带保留整个提供器及路线索引。
        var buckets = byChunk;
        var order = offsets;
        return owners -> columnsFor(owners, buckets, order);
    }

    private static Map<Point3i, SurfaceProbe.ColumnView> columnsFor(Collection<ChunkKey> owners,
            Long2ObjectMap<List<WallFinePlanner.FineColumn>> buckets, List<Offset> offsets) {
        Objects.requireNonNull(owners, "owners");
        if (offsets.isEmpty()) {
            // 精确桶在全窗已经裁决；这里只冻结样本引用，读取实际坐标时才建立列视图。
            var result = new ArrayList<WallFinePlanner.FineColumn>();
            var visited = new LongOpenHashSet();
            for (var owner : owners) {
                long key = chunkKey(owner.x(), owner.z());
                if (!visited.add(key)) continue;
                var columns = buckets.get(key);
                if (columns == null) continue;
                result.addAll(columns);
            }
            return EntranceColumns.sampled(result, column -> new Point3i(column.x(), 0, column.z()),
                    column -> new PlanningColumnView(column.x(), column.z(), column.sample()));
        }
        // 索引已完成 XZ 冲突裁决，每个桶只收集一次。
        var resolved = new Long2ObjectOpenHashMap<WallFinePlanner.FineColumn>();
        var visited = new LongOpenHashSet();
        for (var owner : owners) collectOnce(resolved, visited, buckets, owner.x(), owner.z());
        // 区块边缘的空隙可借用相邻八个区块的源列，但只在请求区块内写入填充列。
        if (!offsets.isEmpty()) {
            var sources = new Long2ObjectOpenHashMap<>(resolved);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    for (var owner : owners) {
                        collectOnce(sources, visited, buckets, owner.x() + dx, owner.z() + dz);
                    }
                }
            }
            fillLadderHoles(resolved, sources, owners, offsets);
        }
        var result = new HashMap<Point3i, SurfaceProbe.ColumnView>(resolved.size() * 2);
        for (var column : resolved.values()) {
            result.put(new Point3i(column.x(), 0, column.z()),
                    new PlanningColumnView(column.x(), column.z(), column.sample()));
        }
        // 局部 HashMap 完成后只发布只读视图，避免打包坐标键在 MapN 中聚集探测。
        return java.util.Collections.unmodifiableMap(result);
    }

    public FineHeightIndex index() {
        return index;
    }

    private static void collectOnce(Long2ObjectMap<WallFinePlanner.FineColumn> into, LongOpenHashSet visited,
            Long2ObjectMap<List<WallFinePlanner.FineColumn>> buckets, int chunkX, int chunkZ) {
        long key = chunkKey(chunkX, chunkZ);
        // 相邻取证区块的填洞邻域重叠；每桶只读一次，不能让同一列反复插表。
        if (!visited.add(key)) return;
        var bucket = buckets.get(key);
        if (bucket == null) return;
        for (var column : bucket) into.put(pack(column.x(), column.z()), column);
    }

    /**
     * 为旧横截面索引填补请求区块内的空列，仅在既定偏移范围内找到源列时填充。
     *
     * <p>已有列保持原值，候选按距离和稳定偏移顺序裁决。源表在填洞前建好，新增填充列不再充当来源。
     */
    private static void fillLadderHoles(Long2ObjectMap<WallFinePlanner.FineColumn> resolved,
            Long2ObjectMap<WallFinePlanner.FineColumn> sources, Collection<ChunkKey> owners, List<Offset> offsets) {
        for (var owner : owners) {
            int minX = owner.x() << 4, minZ = owner.z() << 4;
            for (int x = minX; x < minX + 16; x++) {
                for (int z = minZ; z < minZ + 16; z++) {
                    long key = pack(x, z);
                    if (resolved.containsKey(key)) continue;
                    var source = nearestSource(sources, x, z, offsets);
                    if (source == null) continue;
                    resolved.put(key, new WallFinePlanner.FineColumn(x, z, source.lateral(), source.sample()));
                }
            }
        }
    }

    private static WallFinePlanner.FineColumn nearestSource(Long2ObjectMap<WallFinePlanner.FineColumn> sources,
            int x, int z, List<Offset> offsets) {
        for (var offset : offsets) {
            var column = sources.get(pack(x + offset.dx(), z + offset.dz()));
            if (column != null) return column;
        }
        return null;
    }

    private static List<Offset> orderedOffsets(int radius) {
        var offsets = new ArrayList<Offset>();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (dx == 0 && dz == 0) continue;
                offsets.add(new Offset(dx, dz));
            }
        }
        // 稳定排序令较近的探测先命中；同距仍按旧循环的 dx、dz 顺序裁决。
        offsets.sort(Comparator.comparingInt(offset -> offset.dx() * offset.dx() + offset.dz() * offset.dz()));
        return List.copyOf(offsets);
    }

    private static long pack(int x, int z) {
        return ((long) x << 32) ^ (z & 0xFFFFFFFFL);
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return pack(chunkX, chunkZ);
    }
}
