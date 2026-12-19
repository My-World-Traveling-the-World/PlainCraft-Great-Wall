package local.plaincraft.greatwall.generation;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import local.plaincraft.greatwall.GreatWallMod;
import net.minecraft.server.level.ServerLevel;

/**
 * 使用独立工作池完成规划期走廊结构扫描。
 *
 * <p>结构拼装需要读取世界注册表、生成器和结构管理器，因此不占用只运行纯噪声采样的
 * {@code OracleLane}。调用方异步取得完整包围盒，再安装避让索引；会话关闭时统一调用
 * {@link #close} 取消尚未完成的扫描。
 */
public final class CorridorStructureScanner implements AutoCloseable {
    private final ExecutorService pool;
    private final ExecutorService workPool;
    private final int workParallelism;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Set<CompletableFuture<?>> pending = ConcurrentHashMap.newKeySet();

    public CorridorStructureScanner() {
        // 外层限制同时扫描的走廊数，单次扫描的拼装并发也按硬件能力分配。
        this(CorridorStructureScan.adaptiveScanWorkers());
    }

    public CorridorStructureScanner(int threads) {
        pool = Executors.newFixedThreadPool(Math.max(1, threads), task -> {
            Thread thread = new Thread(task, "pgw-corridor-scan");
            thread.setDaemon(true);
            return thread;
        });
        workParallelism = CorridorStructureScan.adaptiveScanWorkers();
        // 外层扫描等待内层结果，两池必须独立；所有走廊共用同一组内层工作线程。
        workPool = Executors.newFixedThreadPool(workParallelism, task -> {
            Thread thread = new Thread(task, "pgw-corridor-work");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * 扫描长城轴线附近走廊，返回实际拼装后的结构包围盒。
     *
     * @param level       规划期间只读的主世界
     * @param minChunkX   走廊西侧区块边界
     * @param minChunkZ   走廊北侧区块边界
     * @param maxChunkX   走廊东侧区块边界
     * @param maxChunkZ   走廊南侧区块边界
     * @return 扫描完整结果；世界无效或扫描关闭时异常结案，空列表仅表示成功但无结构
     */
    public CompletableFuture<List<CorridorStructureScan.OwnedBox>> scan(
            ServerLevel level, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ) {
        return scan(level, minChunkX, minChunkZ, maxChunkX, maxChunkZ, null);
    }

    /** 指定走廊时，先排除带外候选结构，减少实际拼装。 */
    public CompletableFuture<List<CorridorStructureScan.OwnedBox>> scan(
            ServerLevel level, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ,
            CorridorStructureScan.Corridor corridor) {
        return scan(level, minChunkX, minChunkZ, maxChunkX, maxChunkZ, corridor, "");
    }

    public CompletableFuture<List<CorridorStructureScan.OwnedBox>> scan(
            ServerLevel level, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ,
            CorridorStructureScan.Corridor corridor, String recipeScope) {
        return scan(level, minChunkX, minChunkZ, maxChunkX, maxChunkZ, corridor, recipeScope, true);
    }

    /** 远端实扫复用原版预测和模板拼装，不改写已经结束的开局进度。 */
    public CompletableFuture<List<CorridorStructureScan.OwnedBox>> scanBackground(
            ServerLevel level, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ,
            CorridorStructureScan.Corridor corridor, String recipeScope) {
        return scan(level, minChunkX, minChunkZ, maxChunkX, maxChunkZ, corridor, recipeScope, false);
    }

    private CompletableFuture<List<CorridorStructureScan.OwnedBox>> scan(
            ServerLevel level, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ,
            CorridorStructureScan.Corridor corridor, String recipeScope, boolean reportProgress) {
        if (level == null || !net.minecraft.world.level.Level.OVERWORLD.equals(level.dimension())
                || minChunkX > maxChunkX || minChunkZ > maxChunkZ) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("结构扫描需要有效的主世界和区块范围"));
        }
        return submit(() -> {
            long startedAt = System.nanoTime();
            // 相同种子、结构输入和起点区块可复用完整拼装结果，避免重开时重复扫描。
            // 相同 AABB 可以包含不同走廊，注册表键相同也不代表数据包内容相同。
            String cacheKey = StructureScanCache.key(level, minChunkX, minChunkZ, maxChunkX, maxChunkZ, corridor, recipeScope);
            var cached = StructureScanCache.load(level, cacheKey);
            if (cached.isPresent()) {
                GreatWallMod.LOGGER.info(
                        "[GreatWall:corridor] structure scan cache hit corridor=[{},{}]..[{},{}] boxes={} elapsedMs={}",
                        minChunkX, minChunkZ, maxChunkX, maxChunkZ, cached.get().size(),
                        (System.nanoTime() - startedAt) / 1_000_000L);
                return cached.get();
            }
            // 候选筛选与原版拼装的成本不同，分开计时才能决定下一步该优化哪一段。
            long predictStarted = System.nanoTime();
            var candidates = CorridorStructureScan.predictCandidates(
                    level, minChunkX, minChunkZ, maxChunkX, maxChunkZ, corridor, workPool, workParallelism);
            long resolveStarted = System.nanoTime();
            // 开局进度按候选数推进；后台续段不覆盖已经完成的开局进度。
            if (reportProgress) local.plaincraft.greatwall.lifecycle.PrewarmProgress.setSubProgress(
                    local.plaincraft.greatwall.lifecycle.PrewarmProgress.Stage.STRUCTURE_SCAN,
                    0, candidates.size());
            var boxes = CorridorStructureScan.resolveBoxes(level, candidates,
                    done -> {
                        if (reportProgress) local.plaincraft.greatwall.lifecycle.PrewarmProgress.setSubProgress(
                                local.plaincraft.greatwall.lifecycle.PrewarmProgress.Stage.STRUCTURE_SCAN,
                                done, candidates.size());
                    }, workPool, workParallelism);
            long resolveFinished = System.nanoTime();
            // 完成时仍按候选数结算，避免改报较小的结构盒数量导致进度倒退。
            if (reportProgress) local.plaincraft.greatwall.lifecycle.PrewarmProgress.setSubProgress(
                    local.plaincraft.greatwall.lifecycle.PrewarmProgress.Stage.STRUCTURE_SCAN,
                    candidates.size(), candidates.size());
            long[] yield = CorridorStructureScan.scanYield();
            long[] filter = CorridorStructureScan.filterYield();
            GreatWallMod.LOGGER.info(
                    "[GreatWall:corridor] 结构扫描完成 corridor=[{},{}]..[{},{}] candidates={} boxes={} "
                            + "starts={} emptyCandidates={} pieces={} filterWouldSkip={}/{} elapsedMs={} predictMs={} resolveMs={}",
                    minChunkX, minChunkZ, maxChunkX, maxChunkZ, candidates.size(), boxes.size(),
                    yield[0], yield[1], yield[2], filter[1], filter[0],
                    (resolveFinished - startedAt) / 1_000_000L,
                    (resolveStarted - predictStarted) / 1_000_000L,
                    (resolveFinished - resolveStarted) / 1_000_000L);
            if (closed.get()) throw new CancellationException("结构扫描已关闭");
            StructureScanCache.store(level, cacheKey, boxes);
            return boxes;
        });
    }

    <T> CompletableFuture<T> submit(Callable<T> scan) {
        var future = new CompletableFuture<T>();
        var task = new FutureTask<Void>(() -> {
                if (future.isDone() || closed.get()) {
                    future.cancel(false);
                    return;
                }
                try {
                    T result = scan.call();
                    if (closed.get()) future.cancel(false);
                    else future.complete(result);
                } catch (Throwable failure) {
                    future.completeExceptionally(failure);
                }
            }, null);
        pending.add(future);
        future.whenComplete((result, error) -> {
            pending.remove(future);
            // 通知取消的同时中断实际任务，使其归还本次扫描的内层工作。
            if (future.isCancelled()) task.cancel(true);
        });
        // 注册后再核对关闭：被 shutdownNow 从队列移除的任务也必须通知调用方。
        if (closed.get()) {
            future.cancel(false);
            return future;
        }
        try {
            pool.execute(task);
        } catch (RejectedExecutionException stopped) {
            if (closed.get()) future.cancel(false);
            else future.completeExceptionally(stopped);
        }
        return future;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        pending.forEach(future -> future.cancel(false));
        pool.shutdownNow();
        workPool.shutdownNow();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            pool.awaitTermination(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            long remaining = deadline - System.nanoTime();
            if (remaining > 0) workPool.awaitTermination(remaining, TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
