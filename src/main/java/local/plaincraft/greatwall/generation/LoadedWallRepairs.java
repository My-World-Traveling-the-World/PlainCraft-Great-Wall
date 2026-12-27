package local.plaincraft.greatwall.generation;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;

/** 计划目录保留整条墙；只有已加载且仍需施工的区块参与每刻调度。 */
final class LoadedWallRepairs {
    final Set<ChunkKey> owners = ConcurrentHashMap.newKeySet();
    final Set<ChunkKey> pending = ConcurrentHashMap.newKeySet();
    final BackfillCandidateSelection candidates = new BackfillCandidateSelection();
    final BackfillCompletions completed = new BackfillCompletions();
    private final Predicate<ChunkKey> loaded;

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
        return pending.add(key);
    }

    /** 完成章属于实际写入的计划。晚到的旧回调不能清除新版本的待办。 */
    synchronized boolean finish(ChunkKey key, String hash, BooleanSupplier current) {
        if (!current.getAsBoolean()) return false;
        owners.add(key);
        pending.remove(key);
        candidates.ready(key);
        completed.record(key, hash);
        return true;
    }

    synchronized void unload(ChunkKey key) {
        pending.remove(key);
        candidates.ready(key);
    }
}
