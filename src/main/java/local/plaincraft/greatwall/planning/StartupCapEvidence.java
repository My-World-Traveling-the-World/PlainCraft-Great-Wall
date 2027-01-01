package local.plaincraft.greatwall.planning;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.component.ImportedGateAccess;
import local.plaincraft.greatwall.component.ImportedRibbonFootprint;
import local.plaincraft.greatwall.diagnostics.CompileWindowMemory;
import local.plaincraft.greatwall.generation.ChunkPlanCompiler;
import local.plaincraft.greatwall.generation.CoveragePlanner;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import local.plaincraft.greatwall.terrain.GroundExitResolver;
import local.plaincraft.greatwall.terrain.RealizationPlanner;
import local.plaincraft.greatwall.terrain.RealizationWindow;

/** 先补齐墙体投影，再发现真实收口并补列重建归属，完整取证后才进入生产发布。 */
public final class StartupCapEvidence {
    /** 补列轮次只在真实采样期间非零。分段预检与列采样各自使用本轮分母。 */
    public record Progress(int pass, int inspected, int segments, int round, int completed, int requested, int reused) {
        public static final Progress EMPTY = new Progress(0, 0, 0, 0, 0, 0, 0);
    }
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
    private final java.util.function.Consumer<Progress> progress;
    private final java.util.concurrent.Executor executor;
    private final local.plaincraft.greatwall.terrain.FineSampleCache supplementalCache;
    private final List<local.plaincraft.greatwall.terrain.FineSampleCache.Entry> supplements = new ArrayList<>();
    private final PlanningRequest<Prepared> request = new PlanningRequest<>();
    private final long started=System.nanoTime();
    private final Set<CapEvidenceDemand.Edge> checked = new HashSet<>();
    private int passes,inspected,added,rounds,reused;

    private StartupCapEvidence(List<SegmentPlan> plans,List<Bounds> structures,PlannerScheduler scheduler,
            RealizationWindow realization,Runnable active,java.util.function.Consumer<Progress> progress,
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
        return prepare(plans, terrain, structures, realization, scheduler, active, value -> {
            if (value.round() == 0) progress.accept(value.inspected(), value.segments());
        }, executor, supplementalCache);
    }

    public static CompletableFuture<Prepared> prepare(List<SegmentPlan> plans,FineHeightIndex terrain,List<Bounds> structures,
            RealizationPlanner realization,PlannerScheduler scheduler,Runnable active,
            java.util.function.Consumer<Progress> progress,java.util.concurrent.Executor executor,
            local.plaincraft.greatwall.terrain.FineSampleCache supplementalCache) {
        var work=new StartupCapEvidence(plans,structures,scheduler,realization.openWindow(),active,progress,executor,supplementalCache);
        // 预检由独立线程执行，保留规划推进器供后续补采使用。
        CompletableFuture<Prepared> result;
        try {
            var bounds = realization.gateApproachBounds();
            if (terrain.exact() && bounds.isPresent()) {
                result = CompletableFuture.completedFuture(terrain).thenComposeAsync(
                        index -> work.gateApproaches(index, bounds.get(), new LinkedHashMap<>()), executor);
            } else result = work.pass(terrain, Map.of());
        }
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

    /** 楼台已经定高。先沿低侧补到天然地面，再把真实外延交给取证和施工两个归属表。 */
    private CompletableFuture<Prepared> gateApproaches(FineHeightIndex terrain, DimensionBounds limits,
            Map<Long, WallFinePlanner.FineColumn> extra) {
        checkActive();
        var extensions = new HashMap<Long, List<ImportedSamplingFootprint.Attachment>>();
        var missing = new ArrayList<Bounds>();
        for (var plan : plans) {
            var attachments = new ArrayList<ImportedSamplingFootprint.Attachment>();
            for (var site : plan.sites()) {
                if (site.state() != SiteState.PLANNED || !ImportedGateAccess.hasStairs(site, realization.templateVersion())
                        || site.globalSQ8() >= WallRecipeRules.activeEnd(plan)) continue;
                checkActive();
                var survey = ImportedGateAccess.survey(site, plan.stations().stations(), plan.sites(), realization.templateVersion(), limits, p -> {
                    var sample = terrain.at(p.x(), p.z());
                    if (sample == null) {
                        var added = extra.get(FineSampleCache.pack(p.x(), p.z()));
                        if (added == null) return null;
                        sample = added.sample();
                    }
                    return new PlanningColumnView(p.x(), p.z(), sample);
                });
                missing.addAll(survey.missing());
                for (var box : survey.extensions())
                    attachments.add(new ImportedSamplingFootprint.Attachment(site.globalSQ8(), box));
            }
            if (!attachments.isEmpty()) extensions.put(plan.geometry().key().index(), List.copyOf(attachments));
        }
        if (missing.isEmpty()) {
            // 分轮仅累加新列，全部命中后一次合并整窗，避免每轮复制数十万列。
            if (!extensions.isEmpty()) GreatWallMod.LOGGER.info(
                    "[GreatWall:门楼] WALL_GATE_ACCESS extensions={} addedColumns={} rounds={}",
                    extensions.values().stream().mapToInt(List::size).sum(), extra.size(), rounds);
            return pass(terrain.withSupplemental(List.copyOf(extra.values())), Map.copyOf(extensions));
        }
        var targets = SupplementalColumns.missing(missing,
                (x, z) -> terrain.contains(x, z) || extra.containsKey(FineSampleCache.pack(x, z)));
        return sample(targets).thenComposeAsync(columns -> {
            for (var column : columns) extra.put(FineSampleCache.pack(column.x(), column.z()), column);
            return gateApproaches(terrain, limits, extra);
        }, executor);
    }

    private CompletableFuture<Prepared> pass(FineHeightIndex terrain,Map<Long,List<ImportedSamplingFootprint.Attachment>> extra) {
        return CompletableFuture.supplyAsync(()->inspect(terrain,extra),executor).thenComposeAsync(next->{
            checkActive();
            var resolved = next.demand() == null
                    ? supplement(terrain, next.boxes()) : advance(next.demand());
            return resolved.thenComposeAsync(updated -> {
                checkActive();
                // 新附件也会改变取证区块。补齐后用最终输入复核，继续处理新出现的缺口。
                if (updated != terrain || !next.extra().equals(extra)) return pass(updated, next.extra());
                GreatWallMod.LOGGER.info("[GreatWall:收口补采] 预检完成 passes={} plans={} edges={} rounds={} addedColumns={} reused={} elapsedMs={}",
                        passes,inspected,checked.size(),rounds,added,reused,(System.nanoTime()-started)/1_000_000);
                return finishCache(updated).thenApply(saved->new Prepared(updated,next.coverage(),realization,passes,inspected,added));
            },executor);
        },executor);
    }

    private CompletableFuture<FineHeightIndex> supplement(FineHeightIndex terrain, List<Bounds> boxes) {
        var targets = SupplementalColumns.missing(boxes, terrain);
        if (targets.isEmpty()) return CompletableFuture.completedFuture(terrain);
        return sample(targets).thenApplyAsync(terrain::withSupplemental, executor);
    }

    private CompletableFuture<FineHeightIndex> advance(CapEvidenceDemand demand) {
        var targets = demand.next(this::checkActive);
        if (targets.isEmpty()) return CompletableFuture.completedFuture(demand.finish());
        return sample(targets).thenComposeAsync(columns -> {
            checkActive();
            demand.accept(columns);
            return advance(demand);
        }, executor);
    }

    private CompletableFuture<List<WallFinePlanner.FineColumn>> sample(List<WallFinePlanner.Target> targets) {
        checkActive();
        int round = ++rounds, pass = passes;
        GreatWallMod.LOGGER.info("[GreatWall:收口补采] 仅补缺失地形列 pass={} round={} missing={}",pass,round,targets.size());
        progress.accept(new Progress(pass, 0, 0, round, 0, targets.size(), 0));
        var result = scheduler.requireSupplementalColumns(targets, Priority.PLAYER_PREFETCH, supplementalCache,
                (done, hits) -> {
                    if (done == targets.size()) reused += hits;
                    progress.accept(new Progress(pass, 0, 0, round, done, targets.size(), hits));
                });
        return request.track(result).thenApplyAsync(columns -> {
            checkActive();
            added += columns.size();
            if (supplementalCache != null) for (var column : columns) supplements.add(
                    new local.plaincraft.greatwall.terrain.FineSampleCache.Entry(column.x(),column.z(),column.sample()));
            return columns;
        }, executor);
    }

    private CompletableFuture<Boolean> finishCache(FineHeightIndex terrain) {
        if(supplementalCache==null)return scheduler.finishFineSampleCache(terrain);
        if(supplementalCache.misses()==0)return CompletableFuture.completedFuture(true);
        return CompletableFuture.supplyAsync(()->{
            checkActive();
            return supplementalCache.tryStore(supplements);
        },executor);
    }

    private record Inspection(Map<Long,List<ImportedSamplingFootprint.Attachment>> extra,CoveragePlanner coverage,
            List<Bounds> boxes, CapEvidenceDemand demand) {}

    private Inspection inspect(FineHeightIndex terrain,Map<Long,List<ImportedSamplingFootprint.Attachment>> previous) {
        checkActive();passes++;
        var coverage=new CoveragePlanner(realization.templateVersion(),terrain.exact(),previous);
        // 老横截面已包含完整附件带；新版精确窄带才需要动态扩列。
        if(!terrain.exact())return new Inspection(previous,coverage,List.of(),null);
        progress.accept(new Progress(passes, 0, 0, 0, 0, 0, 0));
        // 定高后的站带和楼址已冻结，后续仅追加地形列，转角缺列只需枚举一次。
        if (passes == 1) {
            var ribbon=missingRibbonColumns(terrain,previous);
            if(ribbon!=null)return ribbon;
        }
        // 新墙沿站带直收。楼梯在上一步已补齐，不再为不存在的侧梯试编整段和扩采陆侧平台。
        if (WallRecipeRules.hasAuthoredAccess(realization.templateVersion()))
            return new Inspection(previous, coverage, List.of(), null);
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
        int completed = 0;
        progress.accept(new Progress(passes, 0, firstCell.size(), 0, 0, 0, 0));
        for (var plan : plans) {
            var cell=firstCell.get(plan);
            if (cell == null) continue;
            checkActive();
            // 空终段没有施工单元。只有整段投影检查返回后才对外计为完成。
            breaks.addAll(realization.inspectPlanBreaks(context.input(cell,provider.columnsFor(captures.get(plan))),ranges.get(plan)));
            inspected++;
            progress.accept(new Progress(passes, ++completed, firstCell.size(), 0, 0, 0, 0));
        }
        // 先合并跨64格单元的片段，否则会把单元缝当成额外收口。
        var merged=GroundExitResolver.merge(breaks);
        var result=new HashMap<Long,List<ImportedSamplingFootprint.Attachment>>();
        var boxes=new ArrayList<Bounds>();
        var demand = coverage.imported() ? new CapEvidenceDemand(terrain, realization, context, checked) : null;
        for(var plan:plans) {
            long segment = plan.geometry().key().index();
            var all=new LinkedHashSet<>(previous.getOrDefault(segment,List.of()));
            // 保留每个退让位置的保护归属和空区块凭据。只有当前真正要尝试的位置需要地形。
            if (demand != null && firstCell.containsKey(plan)) demand.add(firstCell.get(plan), merged);
            for (var attachment : ImportedSamplingFootprint.realizedCaps(plan,merged)) {
                if (all.add(attachment) && demand == null) boxes.add(attachment.bounds());
            }
            var attachments=List.copyOf(all);
            if(!attachments.isEmpty())result.put(segment,attachments);
        }
        var frozen=Map.copyOf(result);
        return new Inspection(frozen,new CoveragePlanner(realization.templateVersion(),true,frozen),List.copyOf(boxes),demand);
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
        return new Inspection(frozen,new CoveragePlanner(realization.templateVersion(),true,frozen),List.copyOf(boxes),null);
    }

    private void checkActive() {
        request.active();
        active.run();
    }
}
