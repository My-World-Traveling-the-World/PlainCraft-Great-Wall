package local.plaincraft.greatwall.generation;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.Function;
import local.plaincraft.greatwall.generation.CorridorStructureScan.Candidate;
import local.plaincraft.greatwall.generation.CorridorStructureScan.OwnedBox;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;

/**
 * 同一会话的相邻走廊按生成状态、结构集和原始起点区块复用原版拼装。
 * 空列表表示该候选已完整尝试过所有结构。每个窗口仍独立执行定位点和放置规则筛选。
 */
final class StructureCandidateCache implements AutoCloseable {
    private record Key(ChunkGeneratorStructureState state, Candidate candidate) {}

    private final LinkedHashMap<Key, List<OwnedBox>> ready = new LinkedHashMap<>(256, 0.75F, true);
    private final Set<Key> running = new HashSet<>();
    private final int limit;
    private int weight;
    private boolean closed;

    StructureCandidateCache(int limit) {
        this.limit = limit;
    }

    List<OwnedBox> resolve(ChunkGeneratorStructureState state, Candidate candidate,
                           Function<Candidate, List<OwnedBox>> generate) {
        var key = new Key(state, candidate);
        synchronized (this) {
            while (true) {
                checkActive();
                var cached = ready.get(key);
                if (cached != null) return cached;
                if (running.add(key)) break;
                // 另一个窗口正在拼装同一起点。它被取消或失败时，等待方可以重新认领。
                try {
                    wait();
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException("等待同一起点的结构扫描已取消");
                }
            }
        }
        try {
            // 拼装与群系查询在锁外进行，避免不同区块相互阻塞。
            var boxes = List.copyOf(generate.apply(candidate));
            synchronized (this) {
                checkActive();
                // 空结果也占一个位置。大遗迹按实际部件数计费，避免无限墙长期持有整张地图。
                if (boxes.size() < limit) {
                    ready.put(key, boxes);
                    weight += 1 + boxes.size();
                    while (weight > limit) weight -= 1 + ready.pollFirstEntry().getValue().size();
                }
            }
            return boxes;
        } finally {
            synchronized (this) {
                running.remove(key);
                notifyAll();
            }
        }
    }

    private void checkActive() {
        if (closed || Thread.currentThread().isInterrupted()) throw new CancellationException("结构扫描已取消");
    }

    @Override public synchronized void close() {
        closed = true;
        ready.clear();
        running.clear();
        weight = 0;
        notifyAll();
    }
}
