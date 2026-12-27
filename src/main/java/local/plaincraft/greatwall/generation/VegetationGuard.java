package local.plaincraft.greatwall.generation;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import local.plaincraft.greatwall.model.WallTypes.*;

/**
 * 按 FEATURES 归属区块持有冻结走廊，邻块树冠也向仍有租约的走廊查询。
 * 发布和释放串行维护引用，生成线程只读去重后的不可变索引列表。
 */
public final class VegetationGuard {
    private final ConcurrentHashMap<ChunkKey, CorridorIndex> corridors = new ConcurrentHashMap<>();
    private final IdentityHashMap<CorridorIndex, Integer> references = new IdentityHashMap<>();
    private volatile List<CorridorIndex> published = List.of();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong suppresses = new AtomicLong();
    private final StructurePlacementGuard footprints;

    /** 独立预览只有走廊。正式世界直接引用发布时冻结的逐列施工范围。 */
    public VegetationGuard() { this(null); }

    public VegetationGuard(StructurePlacementGuard footprints) {
        this.footprints = footprints;
    }

    /** 发布归属区块的走廊矩形，重复发布直接替换同一归属项。 */
    public void publish(ChunkKey featuresOwner, PlanWindow plans) {
        publishPrepared(featuresOwner, CorridorIndex.prepare(plans, featuresOwner.dimension()));
    }

    /** 同一索引只查询一份，任一归属区块仍持有它时继续保护相邻树冠。 */
    public synchronized void publishPrepared(ChunkKey featuresOwner, CorridorIndex snapshot) {
        if (!snapshot.dimension().equals(featuresOwner.dimension())) {
            throw new IllegalArgumentException("植被保护索引与区块维度不一致");
        }
        var previous = corridors.put(featuresOwner, snapshot);
        if (previous == snapshot) return;
        if (previous != null) releaseReference(previous);
        references.merge(snapshot, 1, Integer::sum);
        published = List.copyOf(references.keySet());
    }

    /** 归属区块可能包含接触已发布走廊的树时返回真。 */
    public boolean mayAffect(ChunkKey featuresOwner, int marginBlocks) {
        int margin = Math.max(0, marginBlocks);
        int minX = featuresOwner.x() << 4;
        int minZ = featuresOwner.z() << 4;
        return touchesProtected(featuresOwner.dimension(), new Bounds(minX - margin, Integer.MIN_VALUE,
                minZ - margin, minX + 16 + margin, Integer.MAX_VALUE, minZ + 16 + margin));
    }

    public boolean intersects(ChunkKey featuresOwner, Bounds completeFeatureBounds) {
        // 邻块不一定持有施工计划；缺少本块租约不等于缺少已发布的走廊证据。
        if (!corridors.containsKey(featuresOwner)) misses.incrementAndGet();
        if (!touchesProtected(featuresOwner.dimension(), completeFeatureBounds)) return false;
        suppresses.incrementAndGet();
        return true;
    }

    private boolean touchesProtected(String dimension, Bounds bounds) {
        // 群系外扩和潜在端帽只服务规划。实际墙、楼、延长梯和门洞净空均已登记，含邻块树冠。
        if (footprints != null)
            return dimension.equals("minecraft:overworld") && footprints.intersects(bounds, 2);
        for (var corridor : published) {
            if (corridor.dimension().equals(dimension) && corridor.intersects(bounds)) return true;
        }
        return false;
    }

    public synchronized void release(ChunkKey featuresOwner) {
        var previous = corridors.remove(featuresOwner);
        if (previous == null) return;
        releaseReference(previous);
        published = List.copyOf(references.keySet());
    }

    private void releaseReference(CorridorIndex snapshot) {
        int remaining = references.get(snapshot) - 1;
        if (remaining == 0) references.remove(snapshot);
        else references.put(snapshot, remaining);
    }

    public int leases() { return corridors.size(); }
    /** 查询缺少快照的次数，预热窗口外也会累计。 */
    public long misses() { return misses.get(); }
    /** 查询与走廊相交、需要抑制植被的次数。 */
    public long suppressed() { return suppresses.get(); }

}
