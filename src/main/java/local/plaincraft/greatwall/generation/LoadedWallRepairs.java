package local.plaincraft.greatwall.generation;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.model.WallTypes.ChunkWritePlan;

/** 计划目录保留整条墙；只有已加载且仍需施工的区块参与每刻调度。 */
final class LoadedWallRepairs {
    static final int MAX_ATTEMPTS = 3;
    private static final int IDLE_RECHECK_TICKS = 10;
    private record Failures(String hash, int count) {}

    final Set<ChunkKey> owners = ConcurrentHashMap.newKeySet();
    final Set<ChunkKey> pending = ConcurrentHashMap.newKeySet();
    final BackfillCandidateSelection candidates = new BackfillCandidateSelection();
    final BackfillCompletions completed = new BackfillCompletions();
    private final Map<ChunkKey, Failures> failures = new HashMap<>();
    private final Predicate<ChunkKey> loaded;
    private int idleTicks;

    LoadedWallRepairs(Predicate<ChunkKey> loaded) {
        this.loaded = loaded;
    }

    /** 后台发布、世界生成与加载回调可以交错。锁内只更新索引，不访问世界和磁盘。 */
    synchronized boolean published(ChunkKey key, String hash) {
        owners.add(key);
        if (completed.matches(key, hash)) return false;
        return retry(key);
    }

    synchronized boolean retry(ChunkKey key) {
        completed.forget(key);
        if (!loaded.test(key)) return false;
        candidates.ready(key);
        idleTicks = 0;
        return pending.add(key);
    }

    /** 仅对上一轮仍缺区块或计划的候选节流。加载、异步回执和结案都能唤醒下一刻。 */
    synchronized boolean beginRound() {
        if (pending.isEmpty()) return false;
        if (idleTicks > 0 && !candidates.hasContinuation()) {
            idleTicks--;
            return false;
        }
        idleTicks = IDLE_RECHECK_TICKS - 1;
        return true;
    }

    /** 零体素边缘计划保留在目录中，既不消耗施工游标，也不签发完工凭据。 */
    synchronized boolean dismissEmpty(ChunkWritePlan plan, BooleanSupplier current) {
        if (!plan.voxels().isEmpty() || !current.getAsBoolean()) return false;
        ChunkKey key = plan.owner();
        owners.add(key);
        completed.forget(key);
        clearPending(key);
        return true;
    }

    /** 完成章属于实际写入的计划。晚到的旧回调不能清除新版本的待办。 */
    synchronized boolean finish(ChunkKey key, String hash, BooleanSupplier current) {
        if (!current.getAsBoolean()) return false;
        owners.add(key);
        clearPending(key);
        completed.record(key, hash);
        return true;
    }

    /** 仅当本次失败耗尽当前计划重试次数时返回 true。迟到的失败不能移除新待办。 */
    synchronized boolean recordFailure(ChunkKey key, String hash, BooleanSupplier current) {
        if (!pending.contains(key) || !current.getAsBoolean()) return false;
        var previous = failures.get(key);
        int count = previous != null && hash.equals(previous.hash()) ? previous.count() + 1 : 1;
        if (count < MAX_ATTEMPTS) {
            failures.put(key, new Failures(hash, count));
            return false;
        }
        clearPending(key);
        return true;
    }

    synchronized void unload(ChunkKey key) {
        clearPending(key);
    }

    private void clearPending(ChunkKey key) {
        failures.remove(key);
        if (pending.remove(key)) idleTicks = 0;
        candidates.ready(key);
    }
}
