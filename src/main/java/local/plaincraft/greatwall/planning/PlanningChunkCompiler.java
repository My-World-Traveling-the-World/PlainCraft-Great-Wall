package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import local.plaincraft.greatwall.generation.ChunkPlanCompiler;
import local.plaincraft.greatwall.generation.CoveragePlanner;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.PreparedPlan;
import local.plaincraft.greatwall.persistence.StartupProofCache;
import local.plaincraft.greatwall.terrain.RealizationPlanner;
import local.plaincraft.greatwall.terrain.RealizationWindow;
import local.plaincraft.greatwall.diagnostics.CompileWindowMemory;

/**
 * 在规划阶段完成构件解析和区块写入计划编译，落块阶段消费编译结果。
 * 整窗共享精采索引、结构上下文与覆盖信息，按归属区块组织输入。
 */
public final class PlanningChunkCompiler {
    // 限制同时保留的区块取证快照；区块的完整输入仍从整个窗口确定。
    private static final int OWNER_BATCH_SIZE = 64;
    private static final long PROOF_BUFFER_BYTES = 16L * 1024 * 1024;
    private final CellResolver realization;
    private final ChunkPlanCompiler compiler;
    private CoveragePlanner coverage = new CoveragePlanner();
    private final PlanningColumnProvider.ColumnSource columns;
    private final PlanningCompileContext context;
    private RealizationWindow realizationWindow;
    private CompileWindowMemory memory = new CompileWindowMemory();

    public PlanningChunkCompiler(RealizationPlanner realization, ChunkPlanCompiler compiler,
            FineHeightIndex index, List<Bounds> structures) {
        this(realization.openWindow(),compiler,index,structures);
    }

    PlanningChunkCompiler(RealizationWindow window,ChunkPlanCompiler compiler,FineHeightIndex index,List<Bounds> structures){
        this(window::resolve,compiler,index,structures);
        // 捕获区块也必须选择同一版模板，否则新楼的高屋顶和宽底板不在证据范围内。
        coverage = new CoveragePlanner(window.templateVersion(), index.exact());
        realizationWindow = window;
    }

    /** 同一会话的多个编译器共享观测器，避免把每窗口64MiB误读为整个会话的总额。 */
    public PlanningChunkCompiler(RealizationPlanner realization, ChunkPlanCompiler compiler,
            FineHeightIndex index, List<Bounds> structures, CompileWindowMemory memory) {
        this(realization,compiler,index,structures);
        this.memory=Objects.requireNonNull(memory);
    }

    PlanningChunkCompiler(RealizationWindow window,ChunkPlanCompiler compiler,FineHeightIndex index,
            List<Bounds> structures,CompileWindowMemory memory){
        this(window,compiler,index,structures);this.memory=Objects.requireNonNull(memory);
    }

    /** 最终补采索引与最终归属一起安装，旧提供器和旧覆盖信息均须失效。 */
    PlanningChunkCompiler(RealizationWindow window,ChunkPlanCompiler compiler,FineHeightIndex index,
            List<Bounds> structures,CompileWindowMemory memory,CoveragePlanner coverage){
        this(window,compiler,index,structures,memory);this.coverage=Objects.requireNonNull(coverage);
    }

    @FunctionalInterface
    interface CellResolver {
        RealizationCell resolve(RealizationPlanner.Input input);
    }

    PlanningChunkCompiler(CellResolver realization, ChunkPlanCompiler compiler,
            FineHeightIndex index, List<Bounds> structures) {
        this(realization, compiler, new PlanningColumnProvider(index).source(),
                new PlanningCompileContext(index, structures));
    }

    // 局部编译只接收所需采样桶；覆盖、保护和地基裁决仍共享同一份整窗上下文。
    PlanningChunkCompiler(CellResolver realization, ChunkPlanCompiler compiler,
            PlanningColumnProvider.ColumnSource columns, PlanningCompileContext context) {
        this.realization = Objects.requireNonNull(realization, "realization");
        this.compiler = Objects.requireNonNull(compiler, "compiler");
        this.columns = Objects.requireNonNull(columns, "columns");
        this.context = Objects.requireNonNull(context, "context");
    }

    /** 报告本窗口已编译及总归属区块数，总数来自预先枚举的实际区块清单。 */
    @FunctionalInterface
    public interface OwnerProgress {
        void accept(int done, int total);
        /** 启动编译的成功结果可乱序完成，调用方按累计值取大。 */
        default void compiled(int done, int total) {}
        default void restored(int count) {}
    }

    /** 空覆盖可以正常结案；只能用明确的失败计数，不能拿区块总数减产出推断失败。 */
    public record CompileReport(int owners, int emitted, int failed) {}

    /** 将给定窗口涉及的全部归属区块编译为 ChunkWritePlan。 */
    public Map<ChunkKey, ChunkWritePlan> compileWindow(PlanWindow plans, String recipeHash, String dimension) {
        return compileWindow(plans, recipeHash, dimension, null);
    }

    /** 先枚举覆盖到的归属区块，再编译并报告确定总量的进度。 */
    public Map<ChunkKey, ChunkWritePlan> compileWindow(PlanWindow plans, String recipeHash,
                                                       String dimension, OwnerProgress progress) {
        return compileWindow(plans, recipeHash, dimension, progress, OWNER_BATCH_SIZE, compileWorkers());
    }

    Map<ChunkKey, ChunkWritePlan> compileWindow(PlanWindow plans, String recipeHash,
            String dimension, OwnerProgress progress, int batchSize, int workers) {
        // 需要整窗快照的调用才收集整窗；启动发布直接消费每个已结案区块。
        var result = new HashMap<ChunkKey, ChunkWritePlan>();
        compileInto(plans, recipeHash, dimension, progress, batchSize, workers, plan -> result.put(plan.owner(), plan));
        return java.util.Collections.unmodifiableMap(result);
    }

    /** 同步交付编译计划，回调运行在调用线程；返回实际交付的计划数。 */
    public int compileInto(PlanWindow plans, String recipeHash, String dimension,
            OwnerProgress progress, Consumer<ChunkWritePlan> output) {
        return compileInto(plans, recipeHash, dimension, progress, OWNER_BATCH_SIZE, compileWorkers(), output);
    }

    int compileInto(PlanWindow plans, String recipeHash, String dimension, OwnerProgress progress,
            int batchSize, int workers, Consumer<ChunkWritePlan> output) {
        return compileInto(plans,recipeHash,dimension,progress,batchSize,workers,Output.plain(output),new CompileCancellation()).emitted();
    }

    /** 正式会话关闭检查贯穿枚举、实现和工作项认领，不只停在发布边界。 */
    public int compileInto(PlanWindow plans,String recipeHash,String dimension,OwnerProgress progress,
            Consumer<ChunkWritePlan> output,Runnable active) {
        return compileIntoReport(plans,recipeHash,dimension,progress,output,active).emitted();
    }

    /** 启动放行使用结案报告；只传产出数会吞掉正式编译失败。 */
    public CompileReport compileIntoReport(PlanWindow plans,String recipeHash,String dimension,OwnerProgress progress,
            Consumer<ChunkWritePlan> output,Runnable active) {
        return compileInto(plans,recipeHash,dimension,progress,OWNER_BATCH_SIZE,compileWorkers(),Output.plain(output),
                new CompileCancellation(active));
    }

    /** 仅在启动发布时预编码。普通快照和需要比较旧版的远段继续交付计划本身。 */
    public CompileReport compileStartup(PlanWindow plans, String recipeHash, String dimension, OwnerProgress progress,
            Consumer<PreparedPlan> output, Runnable active) {
        return compileStartup(plans, recipeHash, dimension, progress, output, active, null);
    }

    public CompileReport compileStartup(PlanWindow plans, String recipeHash, String dimension, OwnerProgress progress,
            Consumer<PreparedPlan> output, Runnable active, StartupProofCache cache) {
        var proofs = new PreparedPlan.Batch(PROOF_BUFFER_BYTES);
        try (proofs) {
            return compileInto(plans, recipeHash, dimension, progress, OWNER_BATCH_SIZE, compileWorkers(),
                    new Output(output, proofs, cache), new CompileCancellation(active));
        } finally {
            local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                    "[GreatWall:编译] WALL_PLAN_ENCODING encoded={} streamed={} peakBytes={} limitBytes={} retainedBytes={}",
                    proofs.encoded(), proofs.streamed(), proofs.peakBytes(), PROOF_BUFFER_BYTES, proofs.usedBytes());
        }
    }

    private record Output(Consumer<PreparedPlan> sink, PreparedPlan.Batch proofs, StartupProofCache cache) {
        static Output plain(Consumer<ChunkWritePlan> sink) {
            Objects.requireNonNull(sink, "output");
            return new Output(proof -> sink.accept(proof.plan()), null, null);
        }

        PreparedPlan prepare(ChunkWritePlan plan, CompileCancellation cancellation) throws java.io.IOException {
            return proofs == null ? PreparedPlan.streaming(plan) : proofs.prepare(plan, cancellation::check);
        }

        void publish(PreparedPlan proof) {
            try (proof) { sink.accept(proof); }
        }
    }

    /** 先按完整相邻窗口装配区块，再筛选受更新段影响的区块，保留接缝两侧的全部施工输入。 */
    public CompileReport compileRemote(PlanWindow plans, String recipeHash, String dimension,
            long firstUpdated, Consumer<ChunkWritePlan> output, Runnable active) {
        var cancellation = new CompileCancellation(active);
        try {
            var owners = PlanningOwnerIndex.prepare(plans, recipeHash, dimension, coverage, cancellation).stream()
                    .filter(owner -> owner.cells().stream().anyMatch(cell ->
                            cell.plan().geometry().key().index() >= firstUpdated)).toList();
            return compileOwners(owners, recipeHash, (done, total) -> {}, OWNER_BATCH_SIZE,
                    compileWorkers(), Output.plain(output), cancellation);
        } finally {
            if (realizationWindow != null) realizationWindow.close();
        }
    }

    private CompileReport compileInto(PlanWindow plans,String recipeHash,String dimension,OwnerProgress progress,
            int batchSize,int workers,Output output,CompileCancellation cancellation) {
        List<PlanningOwnerIndex.OwnerWork> owners;
        try{owners=PlanningOwnerIndex.prepare(plans,recipeHash,dimension,coverage,cancellation);}
        catch(RuntimeException|Error failure){
            // 枚举阶段也需在结束时归还调用方预先填充的窗口状态。
            if(realizationWindow!=null)realizationWindow.close();
            throw failure;
        }
        return compileOwners(owners,recipeHash,progress,batchSize,workers,output,cancellation);
    }

    // 只切分已冻结的区块工作项；不能先按段过滤再重算接缝归属。
    int compileOwners(List<PlanningOwnerIndex.OwnerWork> owners, String recipeHash, OwnerProgress progress,
            int batchSize, int workers, Consumer<ChunkWritePlan> output) {
        return compileOwners(owners,recipeHash,progress,batchSize,workers,Output.plain(output),new CompileCancellation()).emitted();
    }

    private CompileReport compileOwners(List<PlanningOwnerIndex.OwnerWork> owners,String recipeHash,OwnerProgress progress,
            int batchSize,int workers,Output output,CompileCancellation cancellation) {
        try(var retained=memory.open()) {
            try {
                sampleMemory(retained);
                return compileOwnersWindow(owners,recipeHash,progress,batchSize,workers,output,retained,cancellation);
            } finally {
                if(realizationWindow!=null) {
                    var stats=realizationWindow.buildingMemoStats();
                    realizationWindow.clearCompiledBuildings();
                    local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                            "[GreatWall:编译] 实物楼体复用 编译={} 命中={} 峰值保留字节={} 窗口结束已释放",
                            stats.loads(),stats.hits(),stats.peak());
                }
            }
        } finally {
            var stats=memory.snapshot();
            local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                    "[GreatWall:编译] 会话窗口缓存保留估算 活动窗口={} 峰值窗口={} 当前字节={} 检查点峰值字节={} 已结束窗口={} 不含输出及原生地形",
                    stats.activeWindows(),stats.peakWindows(),stats.totalBytes(),stats.peakBytes(),stats.closedWindows());
        }
    }

    private void sampleMemory(CompileWindowMemory.Window retained) {
        if(realizationWindow!=null)retained.sample(realizationWindow.windowMemoStats());
    }

    // 大楼体仅在当前窗口循环中保留，发布回调抛错时也由外层清理归还。
    private CompileReport compileOwnersWindow(List<PlanningOwnerIndex.OwnerWork> owners, String recipeHash, OwnerProgress progress,
            int batchSize, int workers, Output output, CompileWindowMemory.Window retained, CompileCancellation cancellation) {
        Objects.requireNonNull(output, "output");
        // PlanningOwnerIndex 已按区块合并同一窗口内的全部构件，每个归属区块只编译一次。
        int ownerCount = owners.size();
        publishProgress(progress, 0, ownerCount);
        var windowBounds = context.bounds();
        // 同一弧长单元能被相邻段分别收录。按枚举时共享的工作项复用，区分两份段窗口和取证范围。
        record CellWork(Map<Point3i, SurfaceProbe.ColumnView> columns, RealizationCell cell, CellVoxelOwners voxels) { }
        var cellWork = new java.util.IdentityHashMap<PlanningOwnerIndex.CellWork, CellWork>();
        var cellFailures = new java.util.IdentityHashMap<PlanningOwnerIndex.CellWork, Throwable>();
        int failedCells = 0;
        // 按完整归属表标记最后一次使用，批次边界和区块失败都不决定共享证据的寿命。
        var lastOwner = new java.util.IdentityHashMap<PlanningOwnerIndex.CellWork, Integer>();
        int ordinal = 0;
        for (var owner : owners) {
            cancellation.check();
            for (var item : owner.cells()) lastOwner.put(item, ordinal);
            ordinal++;
        }
        long indexedVoxels = 0;
        long previousVoxelChecks = 0;
        int indexedCells = 0;
        int peakCells = 0;
        var tally = new FailureTally(FAILURE_DETAIL_LIMIT);
        var failedCounter = new java.util.concurrent.atomic.AtomicInteger();
        var doneCounter = new java.util.concurrent.atomic.AtomicInteger();
        var preparedCounter = new java.util.concurrent.atomic.AtomicInteger();
        int ownerJobs = 0;
        int emitted;
        long outputNanos;
        int peakQueued;
        // 一个窗口共享完整构件的冲突解析，取证和覆盖哈希仍按区块独立计算。
        var windowCompiler = compiler.window();
        // 采集串行维护共享取证缓存；编译只读各自的输入，每批可并行裁切到对应区块。
        // 进度由采集线程在批次结案后发布，避免多个工作线程把较旧的计数覆盖在较新的计数上。
        int reported = 0;
        long started = System.nanoTime();
        ordinal = 0;
        var restored = new HashMap<ChunkKey, PreparedPlan>();
        var cache = output.cache();
        try (var reads = new OwnerCompileBatch<PreparedPlan>(batchSize, workers, cancellation,
                     proof -> restored.put(proof.plan().owner(), proof));
             var pending = new OwnerCompileBatch<PreparedPlan>(batchSize, workers, cancellation, output::publish)) {
            for (var entry : owners) {
                cancellation.check();
                if (cache != null && cache.available() && ordinal % batchSize == 0) {
                    // 只预读下一批；生产者按原顺序领取，缺项仍用整窗的完整邻段证据。
                    for (var work : owners.subList(ordinal, Math.min(ownerCount, ordinal + batchSize))) {
                        reads.add(() -> cache.restore(work.owner()));
                    }
                    reads.drain();
                    if (progress != null) progress.restored(cache.restored());
                }
                var owner = entry.owner();
                var items = entry.cells();
                var cached = restored.remove(owner);
                var cells = new java.util.ArrayList<RealizationCell>();
                // 覆盖哈希按区块计算，只传入实际参与这个区块编译的段。
                var ownerPlans = new java.util.ArrayList<SegmentPlan>();
                var before = new HashMap<Point3i, String>();
                Throwable cellFailure = null;
                for (var item : items) {
                    if (cached != null) break;
                    cancellation.check();
                    if (ownerPlans.isEmpty() || ownerPlans.getLast() != item.plan()) ownerPlans.add(item.plan());
                    var failure = cellFailures.get(item);
                    if (failure != null) {
                        cellFailure = failure;
                        break;
                    }
                    var work = cellWork.get(item);
                    if (work == null) {
                        int evidenceColumns = 0;
                        try {
                            // 单元只读取枚举它的段的列，不能拿整窗路线去这一小片证据中找出口。
                            var evidence = columns.columnsFor(item.captureOwners());
                            evidenceColumns = evidence.size();
                            RealizationCell cell;
                            try { cell = realization.resolve(context.input(item, evidence)); }
                            finally { sampleMemory(retained); }
                            if (item.captureOwners().size() > 256)
                                local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                                        "[GreatWall:取证] WALL_COLUMN_DEMAND segment={} arcCell={} captureOwners={} availableColumns={} resolvedColumns={}",
                                        item.plan().geometry().key().index(), item.cell().arcCell(),
                                        item.captureOwners().size(), evidenceColumns,
                                        local.plaincraft.greatwall.component.EntranceColumns.resolvedSize(evidence));
                            cancellation.check();
                            work = new CellWork(evidence, cell, new CellVoxelOwners(cell));
                            cellWork.put(item, work);
                            indexedCells++;
                            peakCells = Math.max(peakCells, cellWork.size());
                            indexedVoxels += work.voxels().indexedVoxels();
                        } catch (Throwable unavailable) {
                            cancellation.rethrowCancellation(unavailable);
                            failedCells++;
                            if (failedCells <= FAILURE_DETAIL_LIMIT) {
                                local.plaincraft.greatwall.GreatWallMod.LOGGER.error(
                                        "[GreatWall:S1C] PLANNING_COMPILE_CELL_FAILED segment={} arcCell={} "
                                                + "captureOwners={} evidenceColumns={} failure={}",
                                        item.plan().geometry().key().index(), item.cell().arcCell(),
                                        item.captureOwners().size(), evidenceColumns, summarize(unavailable));
                            }
                            // 同一工作项共享失败，另一段即使同弧长也可以独立编译。
                            cellFailures.put(item, unavailable);
                            cellFailure = unavailable;
                            break;
                        }
                    }
                    cells.add(work.cell());
                    previousVoxelChecks += work.voxels().indexedVoxels();
                    work.voxels().collectBefore(owner, work.columns(), before);
                }
                // 单区块取证失败要计入进度和诊断，但不能让其他区块丢失计划。
                if (cached != null) {
                    // 直接交付已校验的存档凭证。与重编结果同序发布保护，跳过构件、编码和压缩。
                    pending.add(() -> cached);
                    int ready = preparedCounter.incrementAndGet();
                    if (progress != null) progress.compiled(ready, ownerCount);
                    doneCounter.incrementAndGet();
                } else if (cellFailure != null) {
                    recordFailure(owner, cellFailure, tally, failedCounter);
                    doneCounter.incrementAndGet();
                } else {
                    // 快照只交给本区块任务，采集端不再改写，避免再复制一份证据表。
                    ownerJobs++;
                    pending.add(() -> {
                        try {
                            var plan = windowCompiler.compileWithCoverage(owner, recipeHash, cells, before,
                                    () -> coverage.forChunk(owner, new PlanWindow(ownerPlans), windowBounds).hash());
                            if (!owner.equals(plan.owner()) || !recipeHash.equals(plan.recipeHash()))
                                throw new IllegalStateException("区块施工计划归属或配方不匹配");
                            var proof = output.prepare(plan, cancellation);
                            if (progress != null && output.proofs() != null) {
                                try { progress.compiled(preparedCounter.incrementAndGet(), ownerCount); }
                                catch (RuntimeException ignored) { /* 显示故障不影响凭据交付。 */ }
                            }
                            return proof;
                        } catch (Throwable failure) {
                            cancellation.rethrowCancellation(failure);
                            recordFailure(owner, failure, tally, failedCounter);
                            return null;
                        } finally {
                            doneCounter.incrementAndGet();
                        }
                    });
                }
                for (var item : items) {
                    // 最后一次可能使用后即可归还取证列；已入队区块只持构件和自身的施工前状态。
                    // 即使本区块在前一个单元失败，后续单元也要按最后使用次序归还。
                    if (lastOwner.getOrDefault(item, -1) == ordinal) {
                        cellWork.remove(item);
                        cellFailures.remove(item);
                        lastOwner.remove(item);
                    }
                }
                ordinal++;
                int complete = doneCounter.get();
                if (complete < ownerCount && complete - reported >= 32) {
                    publishProgress(progress, complete, ownerCount);
                    reported = complete;
                }
            }
            // 尾批可能没凑满，必须显式结案后才能返回完整结果。
            pending.drain();
            emitted = pending.emitted();
            outputNanos = pending.outputNanos();
            peakQueued = pending.peak();
        }
        local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                "[GreatWall:编译] 施工前状态体素分桶 cells={} indexedVoxels={} previousVoxelChecks={} peakCells={} peakQueued={}",
                indexedCells, indexedVoxels, previousVoxelChecks, peakCells, peakQueued);
        local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                "[GreatWall:编译] 构件解析次数 resolutions={} ownerJobs={} componentChecks={}",
                windowCompiler.resolutions(), ownerJobs, windowCompiler.componentChecks());
        int done = doneCounter.get();
        int failed = failedCounter.get();
        publishProgress(progress, done, ownerCount);
        // 编译与发布存在重叠，扣除发布后只表示调用线程在发布之外花费的时间。
        long elapsedNanos = System.nanoTime() - started;
        long compileNanos = elapsedNanos - outputNanos;
        double seconds = Math.max(0.001, compileNanos / 1_000_000_000.0);
        // 完成数包含失败，计划数单列；避免把所有区块已处理误读为全部成功。
        local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                "[GreatWall:S1C] PLANNING_COMPILE_PROGRESS owners={}/{} completed={} failed={} elapsedMs={} msPerOwner={}",
                done, ownerCount, done, failed, Math.round(seconds * 1000.0),
                String.format(java.util.Locale.ROOT, "%.1f", 1000.0 * seconds / Math.max(1, done)));
        if (failed > 0) {
            local.plaincraft.greatwall.GreatWallMod.LOGGER.warn(
                    "[GreatWall:S1C] PLANNING_COMPILE_PARTIAL owners={} failed={}", emitted, failed);
            // 按原因汇总失败数量，明细堆栈受每类原因的上限控制。
            local.plaincraft.greatwall.GreatWallMod.LOGGER.warn(
                    "[GreatWall:S1C] COMPILE_FAILURES failed={} distinct={} failedCells={} {}", failed, tally.distinct(),
                    failedCells, tally.summary(FAILURE_SUMMARY_LIMIT));
        }
        local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                "[GreatWall:S1C] PLANNING_COMPILE_DONE owners={} plans={} failed={} elapsedMs={} publishMs={}",
                ownerCount, emitted, failed, Math.round(elapsedNanos / 1_000_000.0D), Math.round(outputNanos / 1_000_000.0D));
        return new CompileReport(ownerCount, emitted, failed);
    }

    /** 进度包含失败区块；显示端故障不能阻止其余施工计划结案。 */
    private static void publishProgress(OwnerProgress progress, int done, int total) {
        if (progress != null) {
            try { progress.accept(done, total); } catch (Throwable ignored) { }
        }
    }

    private static void recordFailure(ChunkKey owner, Throwable failure, FailureTally tally,
                                      java.util.concurrent.atomic.AtomicInteger failed) {
        int n = failed.incrementAndGet();
        String kind = tally.record(failure);
        if (tally.shouldLogDetail(kind)) {
            local.plaincraft.greatwall.GreatWallMod.LOGGER.error(
                    "[GreatWall:S1C] PLANNING_COMPILE_OWNER_FAILED owner=[{},{}] failed={}/{} failure={}",
                    owner.x(), owner.z(), n, tally.total(), kind, failure);
        } else if (tally.suppressed(kind) == 1) {
            local.plaincraft.greatwall.GreatWallMod.LOGGER.error(
                    "[GreatWall:S1C] PLANNING_COMPILE_OWNER_FAILED owner=[{},{}] failed={}/{} failure={} "
                            + "(stack trace suppressed from here; see COMPILE_FAILURES at the end)",
                    owner.x(), owner.z(), n, tally.total(), kind);
        }
    }

    /**
     * 决定同时编译的归属区块数。默认最多 8 个，可由 greatwall.compileWorkers 覆盖，
     * 最终至少为 1，且最多使用可用处理器数减 1。
     */
    private static int compileWorkers() {
        int available = Runtime.getRuntime().availableProcessors();
        int requested = Integer.getInteger("greatwall.compileWorkers", Math.min(8, available));
        return Math.max(1, Math.min(requested, Math.max(1, available - 1)));
    }

    /** 同类原因保留堆栈明细的失败次数上限，后续仅累计数量。 */
    static final int FAILURE_DETAIL_LIMIT = 5;
    /** 窗口结束汇总时列出的不同原因数量上限。 */
    static final int FAILURE_SUMMARY_LIMIT = 5;

    /** 按单行原因统计编译失败，多线程写入通过同步方法保护有序映射。 */
    static final class FailureTally {
        private final java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        private final int detailLimit;

        FailureTally(int detailLimit) {
            this.detailLimit = Math.max(0, detailLimit);
        }

        synchronized String record(Throwable failure) {
            String kind = summarize(failure);
            counts.merge(kind, 1, Integer::sum);
            return kind;
        }

        /** {@return 本次失败是否仍需记录完整堆栈} */
        synchronized boolean shouldLogDetail(String kind) {
            return count(kind) <= detailLimit;
        }

        /** {@return 此类原因已被省略堆栈的失败次数} */
        synchronized int suppressed(String kind) {
            return Math.max(0, count(kind) - detailLimit);
        }

        synchronized int distinct() {
            return counts.size();
        }

        synchronized int total() {
            int total = 0;
            for (int value : counts.values()) total += value;
            return total;
        }

        /** {@return 各原因的次数与摘要，超出上限时附加剩余原因数} */
        synchronized String summary(int limit) {
            var sorted = new java.util.ArrayList<>(counts.entrySet());
            sorted.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < Math.min(Math.max(0, limit), sorted.size()); i++) {
                if (i > 0) text.append(" | ");
                text.append(sorted.get(i).getValue()).append('x').append(' ').append(sorted.get(i).getKey());
            }
            if (sorted.size() > limit) text.append(" | +").append(sorted.size() - Math.max(0, limit)).append(" more");
            return text.toString();
        }

        private int count(String kind) {
            return counts.getOrDefault(kind, 0);
        }
    }

    /** 提取单行异常类型和消息，便于日志检索、统计和截断后的原因定位。 */
    static String summarize(Throwable failure) {
        if (failure == null) return "null";
        String type = failure.getClass().getSimpleName();
        String message = failure.getMessage();
        if (message == null || message.isBlank()) return type;
        String line = type + ": " + message.replace('\n', ' ').replace('\r', ' ');
        return line.length() <= 240 ? line : line.substring(0, 240) + "...";
    }

}
