package local.plaincraft.greatwall.generation;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import local.plaincraft.greatwall.model.WallTypes.*;

/**
 * 按 FEATURES 归属区块保存冻结走廊，包围盒粗筛用于快速排除远离长城的查询。
 * 缺少快照时不抑制植被并计入诊断，避免中断区块生成。
 */
public final class VegetationGuard {
    private final ConcurrentHashMap<ChunkKey, CorridorIndex> corridors = new ConcurrentHashMap<>();
    /** 已发布走廊的并集包围盒，顺序为 minX、minZ、maxXExclusive、maxZExclusive。 */
    private volatile int[] envelope;
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong suppresses = new AtomicLong();

    /** 发布归属区块的走廊矩形，重复发布直接替换同一归属项。 */
    public void publish(ChunkKey featuresOwner, PlanWindow plans) {
        publishPrepared(featuresOwner, CorridorIndex.prepare(plans, featuresOwner.dimension()));
    }

    /** 按区块保留发布和释放语义，只共享不随区块改变的空间证据。 */
    public void publishPrepared(ChunkKey featuresOwner, CorridorIndex snapshot) {
        if (!snapshot.dimension().equals(featuresOwner.dimension())) {
            throw new IllegalArgumentException("植被保护索引与区块维度不一致");
        }
        corridors.put(featuresOwner, snapshot);
        var bounds = snapshot.envelope();
        if (bounds != null) growEnvelope(bounds);
    }

    /** 归属区块可能包含接触已发布走廊的树时返回真。 */
    public boolean mayAffect(ChunkKey featuresOwner, int marginBlocks) {
        int[] box = envelope;
        if (box == null) return false;
        int minX = featuresOwner.x() << 4;
        int minZ = featuresOwner.z() << 4;
        int maxX = minX + 16;
        int maxZ = minZ + 16;
        return minX - marginBlocks < box[2] && maxX + marginBlocks > box[0]
                && minZ - marginBlocks < box[3] && maxZ + marginBlocks > box[1];
    }

    public boolean intersects(ChunkKey featuresOwner, Bounds completeFeatureBounds) {
        var snapshot = corridors.get(featuresOwner);
        if (snapshot == null) {
            // 缺快照时继续生成并计数，使保护窗口内的遗漏可从诊断发现。
            misses.incrementAndGet();
            return false;
        }
        if (!snapshot.intersects(completeFeatureBounds)) return false;
        suppresses.incrementAndGet();
        return true;
    }

    public void release(ChunkKey featuresOwner) { corridors.remove(featuresOwner); }
    public int leases() { return corridors.size(); }
    /** 查询缺少快照的次数，预热窗口外也会累计。 */
    public long misses() { return misses.get(); }
    /** 查询与走廊相交、需要抑制植被的次数。 */
    public long suppressed() { return suppresses.get(); }

    private synchronized void growEnvelope(Bounds box) {
        int[] current = envelope;
        // 同一窗口已登记时无需再分配边界数组。
        if (current == null) {
            envelope = new int[] {box.minX(), box.minZ(), box.maxXExclusive(), box.maxZExclusive()};
        } else if (box.minX() < current[0] || box.minZ() < current[1]
                || box.maxXExclusive() > current[2] || box.maxZExclusive() > current[3]) {
            envelope = new int[] {Math.min(current[0], box.minX()), Math.min(current[1], box.minZ()),
                    Math.max(current[2], box.maxXExclusive()), Math.max(current[3], box.maxZExclusive())};
        }
    }
}
