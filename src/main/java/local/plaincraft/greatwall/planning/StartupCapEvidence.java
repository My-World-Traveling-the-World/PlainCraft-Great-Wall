package local.plaincraft.greatwall.planning;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.component.ImportedRibbonFootprint;
import local.plaincraft.greatwall.diagnostics.CompileWindowMemory;
import local.plaincraft.greatwall.generation.ChunkPlanCompiler;
import local.plaincraft.greatwall.generation.CoveragePlanner;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.GroundExitResolver;
import local.plaincraft.greatwall.terrain.RealizationPlanner;
import local.plaincraft.greatwall.terrain.RealizationWindow;

/** 先补齐墙体投影，再发现真实收口并补列重建归属，完整取证后才进入生产发布。 */
public final class StartupCapEvidence {
    public record Prepared(FineHeightIndex terrain,CoveragePlanner coverage,RealizationWindow realization,
            int passes,int inspectedPlans,int supplementalColumns) implements AutoCloseable {
        public PlanningChunkCompiler compiler(ChunkPlanCompiler compiler,List<Bounds> structures,CompileWindowMemory memory) {
            return new PlanningChunkCompiler(realization,compiler,terrain,structures,memory,coverage);
        }
        @Override public void close(){realization.close();}
    }
    private final List<SegmentPlan> plans;
    private final List<Bounds> structures;
    private final PlannerScheduler scheduler;
    private final RealizationWindow realization;
    private final Runnable active;
    private final java.util.function.BiConsumer<Integer, Integer> progress;
    private final java.util.concurrent.Executor executor;
    private final local.plaincraft.greatwall.terrain.FineSampleCache supplementalCache;
    private final List<local.plaincraft.greatwall.terrain.FineSampleCache.Entry> supplements = new ArrayList<>();
    private final PlanningRequest<Prepared> request = new PlanningRequest<>();
    private final long started=System.nanoTime();
    private int passes,inspected,added;

    private StartupCapEvidence(List<SegmentPlan> plans,List<Bounds> structures,PlannerScheduler scheduler,
            RealizationWindow realization,Runnable active,java.util.function.BiConsumer<Integer,Integer> progress,
            java.util.concurrent.Executor executor,local.plaincraft.greatwall.terrain.FineSampleCache supplementalCache) {
        this.plans=List.copyOf(plans);this.structures=List.copyOf(structures);this.scheduler=scheduler;
        this.realization=realization;this.active=active;this.progress=progress;this.executor=executor;
        this.supplementalCache=supplementalCache;
    }

    public static CompletableFuture<Prepared> prepare(List<SegmentPlan> plans,FineHeightIndex terrain,List<Bounds> structures,
            RealizationPlanner realization,PlannerScheduler scheduler,Runnable active) {
        return prepare(plans,terrain,structures,realization,scheduler,active,(done,total)->{});
    }

    /** 补采可能触发复核，阶段计数只表示本轮真正检查过的分段。 */
    public static CompletableFuture<Prepared> prepare(List<SegmentPlan> plans,FineHeightIndex terrain,List<Bounds> structures,
            RealizationPlanner realization,PlannerScheduler scheduler,Runnable active,
            java.util.function.BiConsumer<Integer,Integer> progress) {
        return prepare(plans,terrain,structures,realization,scheduler,active,progress,
                java.util.concurrent.ForkJoinPool.commonPool());
    }

    /** 生产会话提供可排空的执行器，补采后的续接不会遗留在公共线程池。 */
    public static CompletableFuture<Prepared> prepare(List<SegmentPlan> plans,FineHeightIndex terrain,List<Bounds> structures,
            RealizationPlanner realization,PlannerScheduler scheduler,Runnable active,
            java.util.function.BiConsumer<Integer,Integer> progress,java.util.concurrent.Executor executor) {
        return prepare(plans,terrain,structures,realization,scheduler,active,progress,executor,null);
    }

    /** 远段附件有独立缓存，不能把其补列写进已经封口的启动缓存。 */
    public static CompletableFuture<Prepared> prepare(List<SegmentPlan> plans,FineHeightIndex terrain,List<Bounds> structures,
            RealizationPlanner realization,PlannerScheduler scheduler,Runnable active,
            java.util.function.BiConsumer<Integer,Integer> progress,java.util.concurrent.Executor executor,
            local.plaincraft.greatwall.terrain.FineSampleCache supplementalCache) {
        var work=new StartupCapEvidence(plans,structures,scheduler,realization.openWindow(),active,progress,executor,supplementalCache);
        // 预检由独立线程执行，保留规划推进器供后续补采使用。
        CompletableFuture<Prepared> result;
        try { result=work.pass(terrain,Map.of()); }
        catch (RuntimeException | Error failure) { work.realization.close(); throw failure; }
        result.whenComplete((value,error)->{
            if(error!=null) {
                work.realization.close();
                work.request.completeExceptionally(error);
            } else if(!work.request.complete(value)) {
                // 取消时让正在执行的预检先退出，避免在其他线程清空其窗口缓存。
                work.realization.close();
            }
        });
        return work.request;
    }

    private CompletableFuture<Prepared> pass(FineHeightIndex terrain,Map<Long,List<ImportedSamplingFootprint.Attachment>> extra) {
        return CompletableFuture.supplyAsync(()->inspect(terrain,extra),executor).thenComposeAsync(next->{
            checkActive();
            var targets=SupplementalColumns.missing(next.boxes(),terrain);
            if(targets.isEmpty()) {
                // 已有列也可能首次进入这个单元的captureOwners；归属变化后仍须按最终输入复核一次。
                if(!next.extra().equals(extra))return pass(terrain,next.extra());
                GreatWallMod.LOGGER.info("[GreatWall:收口补采] 预检完成 passes={} plans={} addedColumns={} elapsedMs={}",
                        passes,inspected,added,(System.nanoTime()-started)/1_000_000);
                // 缓存失败只影响下次复用，不得丢弃本次已齐全的施工证据。
                return finishCache().thenApply(saved->new Prepared(terrain,next.coverage(),realization,passes,inspected,added));
            }
            GreatWallMod.LOGGER.info("[GreatWall:收口补采] 仅补缺失地形列 pass={} missing={} retained={}",passes,targets.size(),terrain.size());
            return request.track(scheduler.requireSupplementalColumns(targets,Priority.PLAYER_PREFETCH,supplementalCache)).thenComposeAsync(columns->{
                checkActive();added+=columns.size();
                if(supplementalCache!=null)for(var column:columns)supplements.add(
                        new local.plaincraft.greatwall.terrain.FineSampleCache.Entry(column.x(),column.z(),column.sample()));
                // 新附件可能把邻列带入保护判定；补采后再次检查，直到没有新的缺列，而非冻结首次缺口。
                return pass(terrain.withSupplemental(columns),next.extra());
            },executor);
        },executor);
    }

    private CompletableFuture<Boolean> finishCache() {
        if(supplementalCache==null)return scheduler.finishFineSampleCache();
        if(supplementalCache.misses()==0)return CompletableFuture.completedFuture(true);
        return CompletableFuture.supplyAsync(()->{
            checkActive();
            return supplementalCache.tryStore(supplements);
        },executor);
    }

    private record Inspection(Map<Long,List<ImportedSamplingFootprint.Attachment>> extra,CoveragePlanner coverage,List<Bounds> boxes) {}

    private Inspection inspect(FineHeightIndex terrain,Map<Long,List<ImportedSamplingFootprint.Attachment>> previous) {
        checkActive();passes++;
        var coverage=new CoveragePlanner(realization.templateVersion(),terrain.exact(),previous);
        // 老横截面已包含完整附件带；新版精确窄带才需要动态扩列。
        if(!terrain.exact())return new Inspection(previous,coverage,List.of());
        var ribbon=missingRibbonColumns(terrain,previous);
        if(ribbon!=null)return ribbon;
        var first=plans.getFirst().geometry().key();
        var owners=PlanningOwnerIndex.prepare(new PlanWindow(plans),first.recipeHash(),first.dimension(),coverage);
        var provider=new PlanningColumnProvider(terrain);
        var context=new PlanningCompileContext(terrain,structures);
        var seen=Collections.newSetFromMap(new IdentityHashMap<PlanningOwnerIndex.CellWork,Boolean>());
        var captures=new IdentityHashMap<SegmentPlan,Set<ChunkKey>>();
        var firstCell=new IdentityHashMap<SegmentPlan,PlanningOwnerIndex.CellWork>();
        var ranges=new IdentityHashMap<SegmentPlan,ArcInterval>();
        var breaks=new ArrayList<BreakInterval>();
        for(var owner:owners)for(var cell:owner.cells()) {
            if(!seen.add(cell))continue;
            firstCell.putIfAbsent(cell.plan(),cell);
            captures.computeIfAbsent(cell.plan(),ignored->new LinkedHashSet<>()).addAll(cell.captureOwners());
            long from=cell.cell().arcCell()*64L*256,to=from+64L*256;
            ranges.merge(cell.plan(),new ArcInterval(from,to),(a,b)->new ArcInterval(Math.min(a.fromQ8(),b.fromQ8()),Math.max(a.toQ8(),b.toQ8())));
        }
        progress.accept(0,plans.size());
        for(int i=0;i<plans.size();i++) {
            var plan=plans.get(i);
            var cell=firstCell.get(plan);
            if(cell!=null) {
                checkActive();inspected++;
                // 整段只投影一次；只有检查返回后才对外计为完成。
                breaks.addAll(realization.inspectPlanBreaks(context.input(cell,provider.columnsFor(captures.get(plan))),ranges.get(plan)));
            }
            progress.accept(i+1,plans.size());
        }
        // 先合并跨64格单元的片段，否则会把单元缝当成额外收口。
        var merged=GroundExitResolver.merge(breaks);
        var result=new HashMap<Long,List<ImportedSamplingFootprint.Attachment>>();
        var boxes=new ArrayList<Bounds>();
        for(var plan:plans) {
            var all=new LinkedHashSet<>(previous.getOrDefault(plan.geometry().key().index(),List.of()));
            all.addAll(ImportedSamplingFootprint.realizedCaps(plan,merged));
            var attachments=List.copyOf(all);
            if(!attachments.isEmpty())result.put(plan.geometry().key().index(),attachments);
            attachments.forEach(a->boxes.add(a.bounds()));
        }
        var frozen=Map.copyOf(result);
        return new Inspection(frozen,new CoveragePlanner(realization.templateVersion(),true,frozen),List.copyOf(boxes));
    }

    private Inspection missingRibbonColumns(FineHeightIndex terrain,
            Map<Long,List<ImportedSamplingFootprint.Attachment>> previous) {
        var extra=new HashMap<Long,List<ImportedSamplingFootprint.Attachment>>(previous);
        var boxes=new ArrayList<Bounds>();
        int missingCells=0;
        for(var plan:plans) {
            checkActive();
            var stations=plan.stations().stations();
            if(stations.size()<2)continue;
            var footprint=new ImportedRibbonFootprint(stations,plan.sites());
            var attachments=new LinkedHashSet<>(previous.getOrDefault(plan.geometry().key().index(),List.of()));
            long first=stations.getFirst().globalSQ8(),last=Math.min(stations.getLast().globalSQ8(),
                    local.plaincraft.greatwall.model.WallRecipeRules.activeEnd(plan));
            for(long from=Math.floorDiv(first,64L*256)*64L*256;from<last;from+=64L*256) {
                checkActive();
                int before=attachments.size();
                footprint.forEach(Math.max(first,from),Math.min(last,from+64L*256),(x,z,contract)->{
                    if(terrain.contains(x,z))return;
                    var box=new Bounds(x,contract.walkY()-15,z,x+1,contract.walkY()+3,z+1);
                    // 按真实投影弧长登记归属，让新增列同时进入本单元和最终区块输入。
                    var attachment=new ImportedSamplingFootprint.Attachment(contract.globalSQ8(),box);
                    if(attachments.add(attachment))boxes.add(box);
                });
                if(attachments.size()>before)missingCells++;
            }
            if(!attachments.isEmpty())extra.put(plan.geometry().key().index(),List.copyOf(attachments));
        }
        if(boxes.isEmpty())return null;
        var first=boxes.getFirst();
        GreatWallMod.LOGGER.warn("[GreatWall:收口补采] WALL_RIBBON_EVIDENCE_MISSING cells={} columns={} first={},{} retained={}",
                missingCells,boxes.size(),first.minX(),first.minZ(),terrain.size());
        var frozen=Map.copyOf(extra);
        return new Inspection(frozen,new CoveragePlanner(realization.templateVersion(),true,frozen),List.copyOf(boxes));
    }

    private void checkActive() {
        request.active();
        active.run();
    }
}
