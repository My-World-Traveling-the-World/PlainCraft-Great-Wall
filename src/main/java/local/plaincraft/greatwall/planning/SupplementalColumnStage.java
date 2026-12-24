package local.plaincraft.greatwall.planning;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import local.plaincraft.greatwall.config.GreatWallConfig;
import local.plaincraft.greatwall.model.WallTypes.Priority;
import local.plaincraft.greatwall.terrain.FineSampleCache;

/** 初轮精采已停表，补列单独持有推进信号；实际工作仍由原调度器和原OracleLane执行。 */
final class SupplementalColumnStage {
    private SupplementalColumnStage() {}

    static CompletableFuture<List<WallFinePlanner.FineColumn>> sample(PlannerScheduler scheduler,PlannerPump pump,
            List<WallFinePlanner.Target> targets,FineSampleCache cache,Priority priority,int lanes,long segment) {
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
                    var driver=pump.scheduleWithFixedDelay(()->{
                        if(scheduler.closed())result.completeExceptionally(scheduler.closedFailure());
                        else scheduler.driveStartupSlice();
                    },0,GreatWallConfig.get().fineSampleDriverIntervalMs(),TimeUnit.MILLISECONDS);
                    timer.set(driver);
                    // 取消可能早于驱动句柄发布，补查终态以免留下空转定时任务。
                    if(result.isDone())driver.cancel(false);
                    int size=(frozen.size()+lanes-1)/lanes;
                    for(int from=0;from<frozen.size()&&!result.isDone();from+=size) {
                        var slice=scheduler.enqueueSupplemental(frozen.subList(from,Math.min(frozen.size(),from+size)),cache,priority,segment);
                        slices.add(slice);
                        // allOf 会等全部兄弟结束，首错必须另行传播，才能及时撤销仍在采样的列。
                        slice.whenComplete((columns,error)->{
                            if(error!=null)result.completeExceptionally(error);
                        });
                        if(result.isDone())slice.cancel(false);
                    }
                    CompletableFuture.allOf(slices.toArray(CompletableFuture[]::new)).whenComplete((ignored,error)->{
                        if(error!=null){result.completeExceptionally(error);return;}
                        var columns=new ArrayList<WallFinePlanner.FineColumn>(frozen.size());
                        slices.forEach(slice->columns.addAll(slice.join()));
                        result.complete(List.copyOf(columns));
                    });
                } catch(Throwable failure){result.completeExceptionally(failure);}
                // 关闭可能与入队并发，结果先于定时器赋值完成时仍须取消新装定时器。
                if(result.isDone()){var task=timer.get();if(task!=null)task.cancel(false);}
            });
        } catch(RejectedExecutionException closed){result.completeExceptionally(closed);}
        return result;
    }
}
