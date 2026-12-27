package local.plaincraft.greatwall.lifecycle;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.model.WallTypes.ChunkWritePlan;

/** 启动发布仅保留区块及哈希；完整施工表交给现有缓存与存储。 */
final class StartupPlanPublication {
    private final Map<ChunkKey, String> queuedHashes = new LinkedHashMap<>();
    private int published;
    private int empty;
    private int failed;
    private Throwable firstFailure;
    private long publishNanos;
    private long installNanos;
    private long footprintNanos;

    void accept(ChunkWritePlan plan, Consumer<ChunkWritePlan> install,
            Consumer<ChunkWritePlan> publishFootprint) {
        long start = System.nanoTime();
        long installedAt = 0L;
        try {
            install.accept(plan);
            installedAt = System.nanoTime();
            // 缓存接纳后仍须按原契约排队；若后续足迹失败，单独统计为发布失败。
            queuedHashes.put(plan.owner(), plan.hash());
            publishFootprint.accept(plan);
            published++;
            if (plan.voxels().isEmpty()) empty++;
        } catch (Throwable failure) {
            failed++;
            if (firstFailure == null) firstFailure = failure;
            GreatWallMod.LOGGER.warn("[GreatWall:S1C] PLANNING_COMPILE_OWNER_FAILED owner={},{} reason={}",
                    plan.owner().x(), plan.owner().z(), failure.toString());
        } finally {
            long endedAt = System.nanoTime();
            publishNanos += endedAt - start;
            // 安装失败的耗时仍归写盘/缓存侧，不能被归入从未执行的保护发布。
            installNanos += (installedAt == 0L ? endedAt : installedAt) - start;
            if (installedAt != 0L) footprintNanos += endedAt - installedAt;
        }
    }

    int published() { return published; }
    int empty() { return empty; }
    int failed() { return failed; }
    Throwable firstFailure() { return firstFailure; }
    long publishNanos() { return publishNanos; }
    long installNanos() { return installNanos; }
    long footprintNanos() { return footprintNanos; }
    Map<ChunkKey, String> queuedHashes() { return java.util.Collections.unmodifiableMap(queuedHashes); }
}
