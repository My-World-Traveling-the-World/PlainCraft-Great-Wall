package local.plaincraft.greatwall.compat.biome;

import java.util.LinkedHashMap;
import java.util.function.Supplier;
import local.plaincraft.greatwall.generation.CorridorIndex;

/** 同一冻结走廊内复用只读瓦片；走廊换版立即清空，容量不随长城长度增长。 */
final class RouteBiomeTileCache {
    private final int capacity;
    private final LinkedHashMap<Long, RouteBiomeMask.TileBits> tiles = new LinkedHashMap<>(16, 0.75f, true);
    private CorridorIndex corridor;
    private long compiled;
    private long reused;

    RouteBiomeTileCache(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("瓦片缓存容量必须为正");
        this.capacity = capacity;
    }

    synchronized RouteBiomeMask.TileBits get(CorridorIndex requested, long key,
            Supplier<RouteBiomeMask.TileBits> compile) {
        // 盒集合相同也不能复用其他版本，避免远段刷新后漏掉新增保护范围。
        if (corridor != requested) {
            tiles.clear();
            corridor = requested;
        }
        var tile = tiles.get(key);
        if (tile != null) {
            reused++;
            return tile;
        }
        tile = compile.get();
        compiled++;
        tiles.put(key, tile);
        if (tiles.size() > capacity) tiles.pollFirstEntry();
        return tile;
    }

    synchronized Stats stats() { return new Stats(tiles.size(), compiled, reused); }

    synchronized void clear() {
        tiles.clear();
        corridor = null;
    }

    record Stats(int retained, long compiled, long reused) { }
}
