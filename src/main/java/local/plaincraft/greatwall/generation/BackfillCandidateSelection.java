package local.plaincraft.greatwall.generation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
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

    void ready(ChunkKey key) {
        deferred.remove(key);
    }

    List<ChunkKey> next(Set<ChunkKey> pending, int limit, boolean hasPlayers, double cx, double cz) {
        // 一轮扫完后重新检查，读盘失败或错过加载事件的候选也能再次入选。
        if (!deferred.isEmpty() && deferred.size() == pending.size()) deferred.clear();
        return select(pending, limit, hasPlayers, cx, cz, deferred);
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
        return inspected;
    }

    static List<ChunkKey> select(Collection<ChunkKey> pending, int limit, boolean hasPlayers, double cx, double cz) {
        return select(pending, limit, hasPlayers, cx, cz, Set.of());
    }

    private static List<ChunkKey> select(Collection<ChunkKey> pending, int limit, boolean hasPlayers,
            double cx, double cz, Set<ChunkKey> deferred) {
        if (limit <= 0 || pending.isEmpty()) return List.of();
        if (!hasPlayers || pending.size() <= limit) {
            var result = new ArrayList<ChunkKey>(Math.min(limit, pending.size()));
            for (var key : pending) {
                if (deferred.contains(key)) continue;
                result.add(key);
                if (result.size() == limit) break;
            }
            if (hasPlayers) result.sort(Comparator.comparingDouble(key -> distance(key, cx, cz)));
            return result;
        }
        // 大队列只保留最近的有限前缀；同距按原集合的遍历顺序取舍。
        var heap = new PriorityQueue<Ranked>(limit, BEST.reversed());
        int ordinal = 0;
        for (var key : pending) {
            if (deferred.contains(key)) continue;
            double distance = distance(key, cx, cz);
            if (heap.size() == limit) {
                if (Double.compare(distance, heap.element().distance()) >= 0) continue;
                heap.remove();
            }
            heap.add(new Ranked(key, distance, ordinal++));
        }
        var sorted = new ArrayList<>(heap);
        sorted.sort(BEST);
        return sorted.stream().map(Ranked::key).toList();
    }

    private static double distance(ChunkKey key, double cx, double cz) {
        double dx = (key.x() << 4) + 8 - cx;
        double dz = (key.z() << 4) + 8 - cz;
        return dx * dx + dz * dz;
    }
}
