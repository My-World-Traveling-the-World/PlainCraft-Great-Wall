package local.plaincraft.greatwall.planning;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import local.plaincraft.greatwall.config.GreatWallConfig;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.Priority;
import local.plaincraft.greatwall.terrain.FineSampleCache;

/** 先复用会话准确列和已载入缓存，仅将去重后的缺列交给原生通道及其原有预算。 */
final class SupplementalColumnStage {
    private SupplementalColumnStage() {}

    static CompletableFuture<List<WallFinePlanner.FineColumn>> sample(PlannerScheduler scheduler,PlannerPump pump,
            List<WallFinePlanner.Target> targets,FineSampleCache cache,Priority priority,int lanes,long segment) {
        return sample(scheduler, pump, targets, cache, priority, lanes, segment, (done, hits) -> {});
    }

    static CompletableFuture<List<WallFinePlanner.FineColumn>> sample(PlannerScheduler scheduler,PlannerPump pump,
            List<WallFinePlanner.Target> targets,FineSampleCache cache,Priority priority,int lanes,long segment,
            java.util.function.BiConsumer<Integer, Integer> progress) {
        if(targets.isEmpty())return CompletableFuture.completedFuture(List.of());
        var frozen=List.copyOf(targets);
        var result=new CompletableFuture<List<WallFinePlanner.FineColumn>>();
        var timer=new AtomicReference<ScheduledFuture<?>>();
        var slices=new ConcurrentLinkedQueue<CompletableFuture<List<WallFinePlanner.FineColumn>>>();
        result.whenComplete((v,e)->{
            var task=timer.get();if(task!=null)task.cancel(false);
            if(e!=null)slices.forEach(slice->slice.cancel(false));
        });
        try {
            pump.execute(()->{
                if(result.isDone())return;
                if(scheduler.closed()){result.completeExceptionally(scheduler.closedFailure());return;}
                try {
                    var samples = new HashMap<Long, ColumnSample>();
                    var missing = new ArrayList<WallFinePlanner.Target>();
                    var memo = scheduler.referenceColumns();
                    for (var target : frozen) {
                        long key = FineSampleCache.pack(target.x(), target.z());
                        if (samples.containsKey(key)) continue;
                        var sample = memo.get(key);
                        // 缓存已在启动阶段载入，此处只查内存，不进行磁盘访问。
                        if (sample == null) sample = cache.get(target.x(), target.z());
                        // 空值登记本次唯一缺列，复用同一索引，避免再建一份坐标哈希表。
                        samples.put(key, sample);
                        if (sample == null) missing.add(target);
                        else memo.putIfAbsent(key, sample);
                    }
                    int hits = samples.size() - missing.size();
                    scheduler.recordSupplementalColumns(frozen.size(), hits, missing.size());
                    progress.accept(hits, hits);
                    if (missing.isEmpty()) {
                        complete(scheduler, frozen, samples, result);
                        return;
                    }
                    var driver=pump.scheduleWithFixedDelay(()->{
                        if(scheduler.closed())result.completeExceptionally(scheduler.closedFailure());
                        else scheduler.driveStartupSlice();
                    },0,GreatWallConfig.get().fineSampleDriverIntervalMs(),TimeUnit.MILLISECONDS);
                    timer.set(driver);
                    // 取消可能早于驱动句柄发布，补查终态以免留下空转定时任务。
                    if(result.isDone())driver.cancel(false);
                    int size=(missing.size()+lanes-1)/lanes;
                    var completed = new java.util.concurrent.atomic.AtomicInteger(hits);
                    var receipts = new ArrayList<CompletableFuture<Void>>();
                    for(int from=0;from<missing.size()&&!result.isDone();from+=size) {
                        var slice=scheduler.enqueueSupplemental(missing.subList(
                                from,Math.min(missing.size(),from+size)),priority,segment);
                        slices.add(slice);
                        // allOf 会等全部兄弟结束，首错必须另行传播，才能及时撤销仍在采样的列。
                        slice.whenComplete((columns,error)->{
                            if(error!=null)result.completeExceptionally(error);
                        });
                        // 只在整片列实际返回后计数，缓存命中无需等慢通道。整轮交付先等计数回调退出。
                        receipts.add(slice.thenAccept(columns -> {
                            if (!result.isDone()) progress.accept(completed.addAndGet(columns.size()), hits);
                        }));
                        if(result.isDone())slice.cancel(false);
                    }
                    CompletableFuture.allOf(receipts.toArray(CompletableFuture[]::new)).whenComplete((ignored,error)->{
                        if(error!=null){result.completeExceptionally(error);return;}
                        slices.forEach(slice -> slice.join().forEach(column -> samples.put(
                                FineSampleCache.pack(column.x(), column.z()), column.sample())));
                        complete(scheduler, frozen, samples, result);
                    });
                } catch(Throwable failure){result.completeExceptionally(failure);}
                // 关闭可能与入队并发，结果先于定时器赋值完成时仍须取消新装定时器。
                if(result.isDone()){var task=timer.get();if(task!=null)task.cancel(false);}
            });
        } catch(RejectedExecutionException closed){result.completeExceptionally(closed);}
        return result;
    }

    /** 同列可属于不同截面，按原顺序恢复各自身份；关闭后的会话不再交付。 */
    private static void complete(PlannerScheduler scheduler, List<WallFinePlanner.Target> targets,
            Map<Long, ColumnSample> samples, CompletableFuture<List<WallFinePlanner.FineColumn>> result) {
        if (scheduler.closed()) result.completeExceptionally(scheduler.closedFailure());
        else result.complete(targets.stream().map(target -> target.resolve(
                samples.get(FineSampleCache.pack(target.x(), target.z())))).toList());
    }
}
