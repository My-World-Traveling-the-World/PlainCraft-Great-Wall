package local.plaincraft.greatwall.generation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;

/** 每个世界独立轮询待建区块。暂缺区块或计划只影响本轮顺序，待建集合仍保留原任务。 */
final class BackfillCandidateSelection {
    private record Ranked(ChunkKey key, double distance, int ordinal) {}

    private static final Comparator<Ranked> BEST = Comparator.comparingDouble(Ranked::distance)
            .thenComparingInt(Ranked::ordinal);

    // 施工线程暂缓，区块加载和计划发布都可提前唤醒。
    private final Set<ChunkKey> deferred = ConcurrentHashMap.newKeySet();
    // 仅服务端施工线程推进扫描。异步发布可更新待建集合，跨刻交付前再检查成员资格。
    private Scan scan;
    private List<ChunkKey> uninspected = List.of();

    void ready(ChunkKey key) {
        deferred.remove(key);
    }

    boolean hasContinuation() {
        return scan != null || !uninspected.isEmpty();
    }

    List<ChunkKey> next(Set<ChunkKey> pending, int limit, boolean hasPlayers, double cx, double cz,
            BooleanSupplier expired) {
        if (!uninspected.isEmpty()) {
            var batch = uninspected;
            uninspected = List.of();
            return batch.stream().filter(pending::contains).toList();
        }
        boolean resumed = scan != null;
        if (!resumed) {
            // 一轮扫完后重新检查，读盘失败或错过加载事件的候选也能再次入选。
            if (!deferred.isEmpty() && deferred.size() == pending.size()) deferred.clear();
            if (limit <= 0 || pending.isEmpty()) return List.of();
            scan = new Scan(pending, limit, hasPlayers, cx, cz);
        }
        if (!scan.advance(deferred, expired)) return List.of();
        var result = scan.ordered();
        scan = null;
        if (result.isEmpty()) deferred.clear();
        return resumed ? result.stream().filter(pending::contains).toList() : result;
    }

    /** 只暂缓实际检查过的缺项。预算耗尽和尚未检查的候选下轮仍按距离竞争。 */
    int inspect(List<ChunkKey> candidates, BooleanSupplier expired, Predicate<ChunkKey> tryStart) {
        int inspected = 0;
        for (ChunkKey key : candidates) {
            if (expired.getAsBoolean()) break;
            inspected++;
            if (tryStart.test(key)) break;
            deferred.add(key);
        }
        // 排完序恰好用完本刻额度时，下刻直接查块，避免大队列反复支付选择成本。
        if (inspected == 0) uninspected = candidates;
        return inspected;
    }

    static List<ChunkKey> select(Collection<ChunkKey> pending, int limit, boolean hasPlayers, double cx, double cz) {
        if (limit <= 0 || pending.isEmpty()) return List.of();
        var scan = new Scan(pending, limit, hasPlayers, cx, cz);
        scan.advance(Set.of(), () -> false);
        return scan.ordered();
    }

    /** 每轮固定一个玩家中心和稳定顺序。玩家移动后下一轮换中心，避免连续移动使扫描永远重启。 */
    private static final class Scan {
        private final Iterator<ChunkKey> keys;
        private final int limit;
        private final boolean hasPlayers;
        private final double cx, cz;
        private final List<ChunkKey> prefix;
        private final PriorityQueue<Ranked> heap;
        private int ordinal;

        Scan(Collection<ChunkKey> pending, int limit, boolean hasPlayers, double cx, double cz) {
            keys = pending.iterator();
            this.limit = limit;
            this.hasPlayers = hasPlayers;
            this.cx = cx;
            this.cz = cz;
            heap = hasPlayers && pending.size() > limit ? new PriorityQueue<>(limit, BEST.reversed()) : null;
            prefix = heap == null ? new ArrayList<>(Math.min(limit, pending.size())) : null;
        }

        boolean advance(Set<ChunkKey> deferred, BooleanSupplier expired) {
            int examined = 0;
            while (keys.hasNext()) {
                if (examined++ % 64 == 0 && expired.getAsBoolean()) return false;
                var key = keys.next();
                if (deferred.contains(key)) continue;
                if (heap == null) {
                    prefix.add(key);
                    if (prefix.size() == limit) break;
                    continue;
                }
                double distance = distance(key, cx, cz);
                if (heap.size() == limit) {
                    if (Double.compare(distance, heap.element().distance()) >= 0) continue;
                    heap.remove();
                }
                heap.add(new Ranked(key, distance, ordinal++));
            }
            return true;
        }

        List<ChunkKey> ordered() {
            if (heap == null) {
                if (hasPlayers) prefix.sort(Comparator.comparingDouble(key -> distance(key, cx, cz)));
                return prefix;
            }
            var sorted = new ArrayList<>(heap);
            sorted.sort(BEST);
            return sorted.stream().map(Ranked::key).toList();
        }
    }

    private static double distance(ChunkKey key, double cx, double cz) {
        double dx = (key.x() << 4) + 8 - cx;
        double dz = (key.z() << 4) + 8 - cz;
        return dx * dx + dz * dz;
    }
}
