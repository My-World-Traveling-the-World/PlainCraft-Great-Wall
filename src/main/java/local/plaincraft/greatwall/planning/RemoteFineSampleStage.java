package local.plaincraft.greatwall.planning;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.model.WallTypes.Priority;
import local.plaincraft.greatwall.model.WallTypes.SegmentPlan;
import local.plaincraft.greatwall.model.WallTypes.WorldRecipe;
import local.plaincraft.greatwall.terrain.FineSampleCache;

/** 远段仅领取本段真实占地，用原推进器取证，不重启已经结案的启动精采。 */
final class RemoteFineSampleStage {
    private RemoteFineSampleStage() {}

    static CompletableFuture<FineHeightIndex> prepare(PlannerScheduler scheduler, PlannerPump pump,
            WorldRecipe recipe, SegmentPlan plan, Path file, Executor io, int lanes, Priority priority) {
        var request = new PlanningRequest<FineHeightIndex>();
        String identity = recipe.recipeHash() + '|' + recipe.terrainHash() + '|' + recipe.dimension();
        CompletableFuture<FineSampleCache> loaded;
        try {
            loaded = request.track(CompletableFuture.supplyAsync(() -> {
                request.active();
                if (scheduler.closed()) throw scheduler.closedFailure();
                return FineSampleCache.load(file, identity);
            }, io));
        } catch (RejectedExecutionException rejected) {
            // 可重建文件没有取得读通道时直接精采，不把磁盘读取退回推进器。
            GreatWallMod.LOGGER.warn("[GreatWall] 远段精采缓存读取被拒绝，继续采集完整证据 segment={} reason={}",
                    plan.geometry().key().index(), rejected.toString());
            loaded = CompletableFuture.completedFuture(FineSampleCache.none());
        }
        var prepared = loaded.thenCompose(cache -> request.track(CompletableFuture.supplyAsync(() -> {
            request.active();
            if (scheduler.closed()) throw scheduler.closedFailure();
            return sample(scheduler, pump, plan, cache, priority, lanes, request);
        }, pump)).thenCompose(result -> result).thenCompose(index -> {
            request.active();
            if (scheduler.closed()) throw scheduler.closedFailure();
            var saved = CompletableFuture.<Void>completedFuture(null);
            // 每段独立缓存；全命中无需再派磁盘任务，写失败也保留本次完整的内存证据。
            if (cache.persistent() && (cache.misses() > 0 || cache.hits() < index.size())) {
                try {
                    saved = request.track(CompletableFuture.runAsync(() -> {
                        request.active();
                        if (scheduler.closed()) throw scheduler.closedFailure();
                        cache.tryStore(index.columns().stream()
                                .map(column -> new FineSampleCache.Entry(column.x(), column.z(), column.sample())).toList());
                    }, io));
                } catch (RejectedExecutionException rejected) {
                    GreatWallMod.LOGGER.warn("[GreatWall] 远段精采缓存写入被拒绝，保留已完成证据 segment={} reason={}",
                            plan.geometry().key().index(), rejected.toString());
                }
            }
            return saved.thenApply(ignored -> {
                request.active();
                if (scheduler.closed()) throw scheduler.closedFailure();
                GreatWallMod.LOGGER.info("[GreatWall] REMOTE_FINE_READY segment={} columns={} hits={} misses={}",
                        plan.geometry().key().index(), index.size(), cache.hits(), cache.misses());
                return index;
            });
        }));
        request.finishWith(prepared);
        return request;
    }

    private static CompletableFuture<FineHeightIndex> sample(PlannerScheduler scheduler, PlannerPump pump,
            SegmentPlan plan, FineSampleCache cache, Priority priority, int lanes, PlanningRequest<?> request) {
        var candidate = ImportedSamplePath.forSampling(plan, true, scheduler.proceduralCaps());
        if (candidate.isEmpty()) return CompletableFuture.completedFuture(FineHeightIndex.of(List.of(), true));
        var path = (ImportedSamplePath) candidate.orElseThrow();
        var targets = new LinkedHashMap<Long, WallFinePlanner.Target>();
        for (int i = 0; i < path.points().size(); i++) {
            long arc = plan.prefix().lengthBeforeQ8() + path.localSQ8().get(i);
            for (var target : path.footprint().section(path, i, arc)) {
                targets.putIfAbsent(FineSampleCache.pack(target.x(), target.z()), target);
            }
        }
        // 墙宽和附件用同一坐标集合去重，每一列都走 REFERENCE，结果可直接供正式编译器使用。
        return request.track(SupplementalColumnStage.sample(scheduler, pump, List.copyOf(targets.values()), cache,
                priority, lanes, plan.geometry().key().index()))
                .thenApply(columns -> FineHeightIndex.of(columns, true));
    }
}
