/* 文件职责：记录长城启动各阶段的进度与耗时，向加载界面、启动线程和道路联动提供当前会话的状态。 */
package local.plaincraft.greatwall.lifecycle;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.planning.StartupCapEvidence;

/**
 * 分段采样结束后，启动线程可以推进编译。整窗计划发布并恢复道路保护后，才允许道路开始施工。
 * 预热失败时唤醒内部等待者，保留失败状态并保持道路施工门关闭。
 */
public final class PrewarmProgress {
    private static final AtomicBoolean ACTIVE = new AtomicBoolean();
    private static final AtomicInteger TOTAL_SEGMENTS = new AtomicInteger();
    private static final AtomicInteger COMPLETED_SEGMENTS = new AtomicInteger();
    private static final AtomicInteger LANES = new AtomicInteger();
    // 整窗占地尚未确定时，按已验收切片数和切片上限估算精采进展。
    private static volatile int fineSlicesDone, fineSliceLimit;
    public static synchronized void fineSliceAccepted(int done, int limit) {
        if (FINISHED.get()) return;
        fineSlicesDone = Math.max(fineSlicesDone, done);
        fineSliceLimit = limit;
    }
    private static final AtomicLong STARTED_AT_NANOS = new AtomicLong();
    private static final AtomicBoolean FAILED = new AtomicBoolean();
    /** 本会话是否实际进入过选址或分段预热。 */
    private static final AtomicBoolean EVER_STARTED = new AtomicBoolean();
    /** 请求可能早于配方冻结和选址。此时还没有分段进度，等待者仍需等候。 */
    private static final AtomicBoolean REQUESTED = new AtomicBoolean();
    private static final ConcurrentHashMap<String, Boolean> STATE = new ConcurrentHashMap<>();
    private static final Object LATCH_LOCK = new Object();
    /** 内部等待分段采样结束，随后才能推进编译。 */
    private static volatile CountDownLatch settled = new CountDownLatch(1);
    /** 道路单独等待整窗发布及保护恢复完成。 */
    private static volatile CountDownLatch worldgenReady = new CountDownLatch(1);
    /** 只在创建新会话时递增，后台回调持有旧编号时不得改写当前世界。 */
    private static long epoch;
    public static synchronized long epoch() { return epoch; }
    public static synchronized void ifCurrent(long expected, Runnable action) {
        if (epoch == expected) action.run();
    }
    /** 同一轮预热仅接纳第一次结案。 */
    private static final java.util.concurrent.atomic.AtomicBoolean FINISHED =
            new java.util.concurrent.atomic.AtomicBoolean();
    /** 选址的工作量单位随阶段变化，由界面按 ROOT_PHASE 解释。 */
    private static final AtomicInteger ROOT_CANDIDATE = new AtomicInteger();
    private static final AtomicInteger ROOT_TOTAL = new AtomicInteger();
    /** 大范围粗采按网格单元显示进度。 */
    public static final int ROOT_MACRO_SURVEY = 6;
    // 端楼选址按方向先验地基，再查对应结构。
    public static final int ROOT_ENDPOINT_GROUND = 7, ROOT_ENDPOINT_STRUCTURES = 8;
    private static final AtomicInteger ROOT_PHASE = new AtomicInteger();
    /** 进入原版结构筛查的候选进度。 */
    private static final AtomicInteger STRUCTURE_CANDIDATE = new AtomicInteger();
    private static final AtomicInteger STRUCTURE_TOTAL = new AtomicInteger();

    /** 启动主阶段。并行运行的工序各自上报子进度，界面按当前阶段选择展示内容。 */
    public enum Stage {
        ROOT_SEARCH, STRUCTURE_SCAN, FINE_SAMPLE, PREWARM, COMPILE, BACKFILL, DONE
    }

    /** 编译内部各步骤的工作单位不同，阶段名可以独立于区块计数发布。 */
    public enum CompileStep {
        ASSEMBLE_WINDOW, HEIGHT_ENVELOPE, CAP_EVIDENCE, FREEZE_PLANS, PUBLISH_CHUNKS
    }
    private static final AtomicReference<CompileStep> COMPILE_STEP = new AtomicReference<>(CompileStep.ASSEMBLE_WINDOW);
    private static StartupCapEvidence.Progress cap = StartupCapEvidence.Progress.EMPTY;
    private static int compiled;
    private static int restoredPlans;
    private static int candidates, shortlisted, pendingSlices, supplementRounds;
    private static long columnHits, supplementColumns, plannedSegments;
    private static Point3i origin;

    /** 选线及补采按各自的单位保存，切换到下一工序后仍可核对上一阶段的结果。 */
    public record PlanningDetails(int candidates, int shortlisted, Point3i origin, long segments,
            long columnHits, int pendingSlices, int rounds, long supplementColumns, int restoredPlans) {
        static final PlanningDetails EMPTY = new PlanningDetails(0, 0, null, 0, 0L, 0, 0, 0L, 0);
    }

    static synchronized void startStructureScan(Point3i selected, long segments) {
        if (FINISHED.get()) return;
        origin = selected;
        plannedSegments = segments;
        setStage(Stage.STRUCTURE_SCAN);
        setSubProgress(0, 0);
    }
    private static long compileStepSince;

    public static synchronized void setCompileStep(CompileStep step) {
        if (FINISHED.get()) return;
        if (COMPILE_STEP.getAndSet(step) != step || compileStepSince == 0) {
            SUB_BY_STAGE.remove(Stage.COMPILE);
            compileStepSince = System.nanoTime();
            if (step == CompileStep.CAP_EVIDENCE) cap = StartupCapEvidence.Progress.EMPTY;
            if (step == CompileStep.PUBLISH_CHUNKS) {
                compiled = 0;
                restoredPlans = 0;
            }
        }
    }

    /** 补采轮次和预检轮次都有独立分母，迟到的切片不能回写已经结案的轮次。 */
    public static synchronized void recordCap(StartupCapEvidence.Progress update) {
        if (FINISHED.get() || COMPILE_STEP.get() != CompileStep.CAP_EVIDENCE) return;
        if (update.pass() < cap.pass()) return;
        if (update.pass() == cap.pass()) {
            if (update.round() < cap.round()) return;
            if (update.round() == cap.round() && (update.completed() < cap.completed()
                    || update.inspected() < cap.inspected())) return;
        }
        if (update.pass() != cap.pass() || update.round() != cap.round()) compileStepSince = System.nanoTime();
        if (update.round() > 0) {
            // 轮内回调是累计值，只加相邻两次的差。轮号跨遍递增。
            int before = cap.pass() == update.pass() && cap.round() == update.round() ? cap.completed() : 0;
            supplementColumns += update.completed() - before;
            supplementRounds = update.round();
        }
        cap = update;
        if (update.round() > 0) setSubProgress(Stage.COMPILE, update.completed(), update.requested());
        else setSubProgress(Stage.COMPILE, update.inspected(), update.segments());
    }

    static synchronized void recordRestored(int count) {
        if (FINISHED.get() || COMPILE_STEP.get() != CompileStep.PUBLISH_CHUNKS) return;
        restoredPlans = Math.max(restoredPlans, Math.min(count, subTotalFor(Stage.COMPILE)));
    }

    /** 独立记录已准备好的计划数，保护发布量在有序提交侧更新。 */
    public static synchronized void recordCompiled(int done, int total) {
        if (FINISHED.get() || COMPILE_STEP.get() != CompileStep.PUBLISH_CHUNKS) return;
        if (total != subTotalFor(Stage.COMPILE)) return;
        compiled = Math.max(compiled, Math.min(done, total));
    }
    /** 已显示的总进度峰值，开始新一轮选址或清理会话时归零。 */
    private static final java.util.concurrent.atomic.AtomicInteger PEAK_OVERALL_PERCENT =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final AtomicReference<Stage> STAGE = new AtomicReference<>(Stage.ROOT_SEARCH);
    /** 按主阶段累计实际经过的纳秒数，阶段切换和会话结束时入账。 */
    private static final java.util.concurrent.atomic.AtomicLongArray STAGE_NANOS =
            new java.util.concurrent.atomic.AtomicLongArray(Stage.values().length);
    /** 当前主阶段的计时起点，零表示尚未开始或已经结算。 */
    private static volatile long stageSinceNanos;
    /** 总耗时从最早的启动阶段算起，包含选址和结构筛查。 */
    private static final java.util.concurrent.atomic.AtomicLong SESSION_START_NANOS =
            new java.util.concurrent.atomic.AtomicLong();
    // 终态卡片可能继续显示，停留时长不能加到本次预热耗时里。
    private static volatile long endedAtNanos;
    private static final StageWorkClock WORK_CLOCK = new StageWorkClock();
    private static java.util.function.IntSupplier laneActivity;

    /** 只绑定当前世界的真实通道，通道上限与正在执行的通道数分别展示。 */
    public static synchronized void observeLanes(long expectedEpoch, java.util.function.IntSupplier activity) {
        if (epoch == expectedEpoch && !FINISHED.get()) laneActivity = activity;
    }

    public static synchronized void finishWork(Stage stage) {
        WORK_CLOCK.finish(stage, endedAtNanos == 0L ? System.nanoTime() : endedAtNanos);
    }
    /** 并发更新按阶段存放完成量和总量，避免后到的回调覆盖其他工序。 */
    private static final java.util.concurrent.ConcurrentHashMap<Stage, int[]> SUB_BY_STAGE =
            new java.util.concurrent.ConcurrentHashMap<>();

    private PrewarmProgress() {
    }

    private static void resetStageAccount() {
        for (int i = 0; i < STAGE_NANOS.length(); i++) STAGE_NANOS.set(i, 0L);
        long now = System.nanoTime();
        SESSION_START_NANOS.compareAndSet(0L, now);
        stageSinceNanos = now;
        WORK_CLOCK.start(STAGE.get(), now);
    }

    /** 结算当前主阶段，重复关闭时不再累计。 */
    private static synchronized void closeStageAccount() {
        long since = stageSinceNanos;
        if (since == 0L) return;
        STAGE_NANOS.addAndGet(STAGE.get().ordinal(), Math.max(0L, System.nanoTime() - since));
        stageSinceNanos = 0L;
    }

    /** 返回已结算的毫秒数。当前阶段尚在运行的时间由快照补入。 */
    static long accountedMillis(Stage stage) {
        return STAGE_NANOS.get(stage.ordinal()) / 1_000_000L;
    }

    /** 切换主阶段，同时结算上一阶段的耗时。 */
    public static synchronized void setStage(Stage stage) {
        if (FINISHED.get()) return;
        Stage next = stage == null ? Stage.ROOT_SEARCH : stage;
        Stage previous = STAGE.getAndSet(next);
        // 同一阶段反复上报时保留原计时起点。
        if (previous == next) return;
        long now = System.nanoTime();
        WORK_CLOCK.start(next, now);
        // 规划与精采可能并行，切换主显示阶段不能提前结束它们的工序时钟。
        if (previous != Stage.PREWARM && previous != Stage.FINE_SAMPLE) WORK_CLOCK.finish(previous, now);
        if (next == Stage.COMPILE) {
            WORK_CLOCK.finish(Stage.PREWARM, now);
            WORK_CLOCK.finish(Stage.FINE_SAMPLE, now);
        }
        long since = stageSinceNanos;
        long heldMs = since == 0L ? -1L : Math.max(0L, (now - since) / 1_000_000L);
        if (since != 0L) STAGE_NANOS.addAndGet(previous.ordinal(), Math.max(0L, now - since));
        stageSinceNanos = now;
        // 尚无上一阶段的计时起点时，耗时记为 -1。
        GreatWallMod.LOGGER.info("[GreatWall:diag] STAGE {}->{} heldMs={} at={} thread={}",
                previous, next, heldMs, java.time.Instant.now(), Thread.currentThread().getName());
    }

    /** 并行工序显式指定所属阶段。总量为零时，界面暂不计算完成比例。 */
    public static synchronized void setSubProgress(Stage stage, int done, int total) {
        if (FINISHED.get()) return;
        WORK_CLOCK.start(stage, System.nanoTime());
        if (stage == Stage.STRUCTURE_SCAN) {
            // 多个扫描线程会乱序送达，固定分母内只推进已完成数。
            SUB_BY_STAGE.compute(stage, (key, before) -> before != null && before[1] == total && before[0] > done
                    ? before : new int[] {Math.max(0, done), Math.max(0, total)});
        } else {
            SUB_BY_STAGE.put(stage, new int[] {Math.max(0, done), Math.max(0, total)});
        }
    }

    public static void setSubProgress(int done, int total) {
        setSubProgress(STAGE.get(), done, total);
    }

    /** 通道工作量独立于分段完成数，精采继续探测时不能重启已经结束的规划时钟。 */
    public static synchronized void recordTerrainCells(int cells) {
        recordTerrainWork(cells, 0);
    }

    /** 完整单元和选线单列分别计数，命中缓存不重复计入实际计算量。 */
    public static synchronized void recordTerrainWork(int cells, int routeColumns, long hits, int pending) {
        if (FINISHED.get()) return;
        columnHits = Math.max(0L, hits);
        pendingSlices = Math.max(0, pending);
        recordTerrainWork(cells, routeColumns);
    }

    public static synchronized void recordTerrainWork(int cells, int routeColumns) {
        if (!FINISHED.get()) SUB_BY_STAGE.put(Stage.PREWARM,
                new int[] {Math.max(0, cells), Math.max(0, routeColumns)});
    }

    /** 河流就绪和准备世界可能重复通知。登记请求时保留已经发布、正在恢复保护的整窗。 */
    public static void request() {
        REQUESTED.set(true);
    }

    /** 选址或直接分段都能开始一轮。保留提前到达的等待者，只替换上一轮已放行的闩锁。 */
    private static boolean beginPhase() {
        if (FINISHED.get()) return false;
        endedAtNanos = 0L;
        FINISHED.set(false);
        FAILED.set(false);
        PUBLISHED.set(false);
        synchronized (LATCH_LOCK) {
            if (settled.getCount() == 0L) settled = new CountDownLatch(1);
            if (worldgenReady.getCount() == 0L) worldgenReady = new CountDownLatch(1);
        }
        REQUESTED.set(true);
        EVER_STARTED.set(true);
        STATE.clear();
        return true;
    }

    /** 进入分段预热，登记目标段数与工作通道数。 */
    public static synchronized void begin(int totalSegments, int lanes) {
        if (!beginPhase()) return;
        TOTAL_SEGMENTS.set(Math.max(0, totalSegments));
        COMPLETED_SEGMENTS.set(0);
        LANES.set(Math.max(1, lanes));
        STARTED_AT_NANOS.set(System.nanoTime());
        WORK_CLOCK.start(Stage.PREWARM, System.nanoTime());
        // 选址和结构筛查可能先于分段预热开始，沿用已有计时。
        if (stageSinceNanos == 0L) resetStageAccount();
        ACTIVE.set(totalSegments > 0);
    }

    public static void enterRootSearch() {
        STATE.put("root-search", true);
    }

    /** 选址时段数尚未确定，先启用加载界面并记录本次启动的计时起点。 */
    public static synchronized void beginRootSearch(int lanes) {
        if (!beginPhase()) return;
        PEAK_OVERALL_PERCENT.set(0);
        fineSlicesDone = fineSliceLimit = 0;
        SESSION_START_NANOS.set(0L);
        WORK_CLOCK.clear();
        TOTAL_SEGMENTS.set(0);
        COMPLETED_SEGMENTS.set(0);
        LANES.set(Math.max(1, lanes));
        STARTED_AT_NANOS.set(System.nanoTime());
        STATE.put("root-search", true);
        resetStageAccount();
        ACTIVE.set(true);
    }

    public static void enterPlanning() {
        STATE.remove("root-search");
    }

    /** 发布当前选址阶段的已完成量与总量。 */
    public static void setRootProgress(int candidate, int total) {
        ROOT_CANDIDATE.set(Math.max(0, candidate));
        ROOT_TOTAL.set(Math.max(0, total));
    }

    /** 选择加载界面显示的选址步骤。 */
    public static void setRootPhase(int phase) {
        ROOT_PHASE.set(Math.max(0, phase));
    }

    /** 一起发布阶段和计数，避免客户端把粗采列数当成候选数。 */
    static synchronized void setRootDisplay(int phase, int done, int total, int examined, int selected) {
        if (FINISHED.get()) return;
        candidates = examined;
        shortlisted = selected;
        setRootDisplay(phase, done, total);
    }

    static synchronized void setRootDisplay(int phase, int done, int total) {
        setRootProgress(done, total);
        setRootPhase(phase);
    }

    /** 发布原版结构筛查的候选进度。 */
    public static void setStructureProgress(int candidate, int total) {
        STRUCTURE_CANDIDATE.set(Math.max(0, candidate));
        STRUCTURE_TOTAL.set(Math.max(0, total));
    }

    /** 上报累计完成的分段数。 */
    public static synchronized void setCompleted(int completedSegments) {
        if (FINISHED.get()) return;
        // 分段在不同工作线程结案，较早的回调可能晚到；已完成计数不能从 8 退回 7。
        COMPLETED_SEGMENTS.accumulateAndGet(Math.clamp(completedSegments, 0, TOTAL_SEGMENTS.get()), Math::max);
        if (TOTAL_SEGMENTS.get() > 0 && COMPLETED_SEGMENTS.get() == TOTAL_SEGMENTS.get()) finishWork(Stage.PREWARM);
    }

    /** 结算加载进度与计时。预热成功时放行道路，失败时保留实际工作量。 */
    public static synchronized void finish(boolean success) {
        // 编译完成、会话失败和超时处理都可能结案，仅首次调用发布结果。
        if (!FINISHED.compareAndSet(false, true)) {
            GreatWallMod.LOGGER.info("[GreatWall:S1C] PREWARM_FINISH_REPEATED success={} - already finished, "
                    + "this call changes nothing", success);
            return;
        }
        endedAtNanos = System.nanoTime();
        for (Stage stage : Stage.values()) WORK_CLOCK.finish(stage, endedAtNanos);
        if (ACTIVE.get() || EVER_STARTED.get()) {
            var snap = snapshot();
            closeStageAccount();
            if (success) {
                local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                        "[GreatWall:S1C] ROAD_GATE_OPENED success=true stage={} completed={}/{} elapsedMs={} - a "
                                + "startup peer (RoadWeaver) may now begin",
                        snap.stage(), snap.completed(), snap.total(), snap.elapsedMillis());
            }
            // 汇总从选址开始的总耗时，以及各阶段实际占用主进度的时间。
            long sessionStart = SESSION_START_NANOS.get();
            long totalMs = sessionStart == 0L ? snap.elapsedMillis()
                    : (System.nanoTime() - sessionStart) / 1_000_000L;
            local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                    "[GreatWall:S1C] WALL_STARTUP_ACCOUNT totalMs={} rootMs={} scanMs={} fineMs={} "
                            + "prewarmMs={} compileMs={} segments={}/{} lanes={}",
                    totalMs,
                    accountedMillis(Stage.ROOT_SEARCH), accountedMillis(Stage.STRUCTURE_SCAN),
                    accountedMillis(Stage.FINE_SAMPLE), accountedMillis(Stage.PREWARM),
                    accountedMillis(Stage.COMPILE), snap.completed(), snap.total(), snap.lanes());
            GreatWallMod.LOGGER.info("[GreatWall:S1C] WALL_WORK_ACCOUNT scope=overlapping_elapsed "
                            + "rootMs={} scanMs={} planningMs={} fineMs={} compileMs={}",
                    snap.workElapsedMillis(Stage.ROOT_SEARCH), snap.workElapsedMillis(Stage.STRUCTURE_SCAN),
                    snap.workElapsedMillis(Stage.PREWARM), snap.workElapsedMillis(Stage.FINE_SAMPLE),
                    snap.workElapsedMillis(Stage.COMPILE));
        }
        laneActivity = null;
        // 失败保留真实完成量，不能把错误包装成所有分段都已完成。
        if (success) COMPLETED_SEGMENTS.set(TOTAL_SEGMENTS.get());
        FAILED.set(!success);
        ACTIVE.set(false);
        STATE.clear();
        var latch = settled;
        if (latch != null) latch.countDown();
        if (success) {
            signalWorldgenReady();
        } else {
            // 失败由 API 单独发布，施工门继续关闭，因为无法证明未发布的墙体占地安全。
            local.plaincraft.greatwall.GreatWallMod.LOGGER.warn(
                    "[GreatWall:S1C] ROAD_GATE_HELD success=false stage={}；长城预热失败，未开放道路施工门", STAGE.get());
        }
    }

    /** 解除启动线程对分段采样的等待，精采和编译仍可继续。 */
    public static void signalReady() {
        var latch = settled;
        if (latch != null) latch.countDown();
    }

    /** 唤醒等待道路放行的调用方。清理会话也会调用，严格等待者须复核闩锁身份。 */
    public static void signalWorldgenReady() {
        var latch = worldgenReady;
        if (latch != null) latch.countDown();
    }

    /** 道路使用严格等待。即使预热尚未登记请求，也需等当前会话明确放行。 */
    public static boolean awaitWorldgenReadyStrict(long timeout, TimeUnit unit) {
        var latch = worldgenReady;
        if (latch == null) return false;
        try {
            if (!latch.await(Math.max(0L, timeout), unit)) return false;
            synchronized (LATCH_LOCK) {
                // 清理会话会唤醒旧等待者，只有当前会话的闩锁放行才算成功。
                return latch == worldgenReady;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 兼容允许缺省预热的调用方，尚未登记请求时直接返回成功。 */
    public static boolean awaitWorldgenReady(long timeout, TimeUnit unit) {
        if (!REQUESTED.get()) return true;
        var latch = worldgenReady;
        if (latch == null) return true;
        try {
            boolean ready = latch.await(timeout, unit);
            if (!ready && timeout != 0L) {
                GreatWallMod.LOGGER.warn("[GreatWall:S1C] WORLDGEN_GATE_TIMEOUT waitedMs={} active={} "
                                + "stage={} completed={}/{} ; proceeding without waiting further",
                        unit.toMillis(timeout), ACTIVE.get(), STAGE.get(),
                        COMPLETED_SEGMENTS.get(), TOTAL_SEGMENTS.get());
            }
            return ready;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 切换世界时清空进度、计时和发布状态，唤醒仍在等待上一会话的调用方。 */
    public static synchronized void clear() {
        epoch++;
        FINISHED.set(false);
        ACTIVE.set(false);
        SESSION_START_NANOS.set(0L);
        TOTAL_SEGMENTS.set(0);
        COMPLETED_SEGMENTS.set(0);
        LANES.set(0);
        STARTED_AT_NANOS.set(0L);
        FAILED.set(false);
        PEAK_OVERALL_PERCENT.set(0);
        fineSlicesDone = fineSliceLimit = 0;
        STATE.clear();
        ROOT_CANDIDATE.set(0);
        ROOT_TOTAL.set(0);
        ROOT_PHASE.set(0);
        STRUCTURE_CANDIDATE.set(0);
        STRUCTURE_TOTAL.set(0);
        EVER_STARTED.set(false);
        REQUESTED.set(false);
        PUBLISHED.set(false);
        STAGE.set(Stage.ROOT_SEARCH);
        COMPILE_STEP.set(CompileStep.ASSEMBLE_WINDOW);
        cap = StartupCapEvidence.Progress.EMPTY;
        compiled = 0;
        restoredPlans = 0;
        candidates = shortlisted = pendingSlices = supplementRounds = 0;
        columnHits = supplementColumns = plannedSegments = 0L;
        origin = null;
        compileStepSince = 0L;
        endedAtNanos = 0L;
        WORK_CLOCK.clear();
        laneActivity = null;
        SUB_BY_STAGE.clear();
        stageSinceNanos = 0L;
        for (int i = 0; i < STAGE_NANOS.length(); i++) STAGE_NANOS.set(i, 0L);
        synchronized (LATCH_LOCK) {
            // 先唤醒旧引用上的等待者，再为新世界建立两个尚未放行的闩锁。
            settled.countDown();
            settled = new CountDownLatch(1);
            signalWorldgenReady();
            worldgenReady = new CountDownLatch(1);
        }
    }

    /** 整窗计划已发布，启动线程可以开始核验道路保护。 */
    private static final java.util.concurrent.atomic.AtomicBoolean PUBLISHED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** 按指定阶段读取子进度，未上报的计数为零。 */
    public static int subDoneFor(Stage stage) { int[] pair = SUB_BY_STAGE.get(stage); return pair == null ? 0 : pair[0]; }
    public static int subTotalFor(Stage stage) { int[] pair = SUB_BY_STAGE.get(stage); return pair == null ? 0 : pair[1]; }

    public static synchronized void markPublished() { if (!FINISHED.get()) PUBLISHED.set(true); }
    public static boolean isPublished() { return PUBLISHED.get(); }

    public static boolean isActive() { return ACTIVE.get(); }

    /** 本轮已进入终态，调用方还需读取失败标记区分结果。 */
    public static boolean isFinished() { return FINISHED.get(); }

    /** 与 isFinished 一起判断终态失败，避免继续等待无法发布的计划。 */
    public static boolean isFailed() { return FAILED.get(); }

    /** 等待分段采样结束或本轮预热结案。尚未登记请求时立即返回，超时或中断时返回 false。 */
    public static boolean awaitCompletion(long timeout, TimeUnit unit) {
        if (!REQUESTED.get()) return true;
        var latch = settled;
        if (latch == null) return true;
        try {
            boolean finished = latch.await(timeout, unit);
            if (!finished && timeout != 0L) {
                // 零超时用于逐轮查询，仅记录实际等待超时。
                GreatWallMod.LOGGER.warn("[GreatWall:S1C] PREWARM_AWAIT_TIMEOUT waitedMs={} active={} "
                                + "completed={}/{} ; proceeding without waiting further",
                        unit.toMillis(timeout), ACTIVE.get(), COMPLETED_SEGMENTS.get(), TOTAL_SEGMENTS.get());
            }
            return finished;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 进入并行规划时，若结构扫描期间已有精采切片入队则沿用其进度。 */
    public static synchronized void beginParallelPlanning() {
        setStage(SUB_BY_STAGE.containsKey(Stage.FINE_SAMPLE) ? Stage.FINE_SAMPLE : Stage.PREWARM);
    }

    /** 首个带真实占地的切片入队后开始精采计时，等待路线时仍属于规划阶段。 */
    public static synchronized void fineSliceScheduled() {
        if (FINISHED.get() || !ACTIVE.get()) return;
        WORK_CLOCK.start(Stage.FINE_SAMPLE, System.nanoTime());
        SUB_BY_STAGE.putIfAbsent(Stage.FINE_SAMPLE, new int[] {0, 0});
        if (STAGE.get() == Stage.PREWARM) setStage(Stage.FINE_SAMPLE);
    }

    public static synchronized Snapshot snapshot() {
        int total = TOTAL_SEGMENTS.get();
        int completed = Math.min(total, COMPLETED_SEGMENTS.get());
        long startedAt = SESSION_START_NANOS.get();
        if (startedAt == 0L) startedAt = STARTED_AT_NANOS.get();
        long end = endedAtNanos;
        long now = end == 0L ? System.nanoTime() : end;
        long elapsedMillis = startedAt == 0L
                ? 0L
                : TimeUnit.NANOSECONDS.toMillis(Math.max(0L, now - startedAt));
        // 阶段速率使用自己的累计时间，不能拿总会话时间混算。
        var elapsedByStage = new java.util.EnumMap<Stage, Long>(Stage.class);
        for (Stage stage : Stage.values()) {
            long nanos = STAGE_NANOS.get(stage.ordinal());
            if (stage == STAGE.get() && stageSinceNanos != 0L) nanos += Math.max(0L, now - stageSinceNanos);
            elapsedByStage.put(stage, nanos / 1_000_000L);
        }
        var stage = STAGE.get();
        var counts = java.util.Map.copyOf(SUB_BY_STAGE);
        var current = counts.get(stage);
        var result = new Snapshot(ACTIVE.get(), total, completed, LANES.get(), elapsedMillis,
                STATE.containsKey("root-search"), FAILED.get(), ROOT_CANDIDATE.get(), ROOT_TOTAL.get(),
                ROOT_PHASE.get(), STRUCTURE_CANDIDATE.get(), STRUCTURE_TOTAL.get(),
                stage, current == null ? 0 : current[0], current == null ? 0 : current[1],
                counts, java.util.Map.copyOf(elapsedByStage), COMPILE_STEP.get(), PEAK_OVERALL_PERCENT.get(), FINISHED.get(),
                fineSlicesDone, fineSliceLimit, WORK_CLOCK.snapshot(now),
                FINISHED.get() ? 0 : laneActivity == null ? -1 : Math.clamp(laneActivity.getAsInt(), 0, LANES.get()),
                cap, compiled, compileStepSince == 0L || stage != Stage.COMPILE ? 0L
                        : Math.max(0, now - compileStepSince) / 1_000_000L,
                new PlanningDetails(candidates, shortlisted, origin, plannedSegments, columnHits, pendingSlices,
                        supplementRounds, supplementColumns, restoredPlans));
        // 峰值属于生成这份快照的会话。旧界面晚一帧读取旧快照时不能写回新世界。
        if (result.active() || result.failed()) PEAK_OVERALL_PERCENT.set(result.overallPercent());
        return result;
    }

    /** 本次读取的阶段、工作量、耗时和结案状态。主进度使用快照携带的峰值，避免跨会话回写。 */
    public record Snapshot(boolean active, int total, int completed, int lanes, long elapsedMillis,
                           boolean rootSearch, boolean failed, int rootCandidate, int rootTotal,
                           int rootPhase, int structureCandidate, int structureTotal,
                           Stage stage, int subDone, int subTotal,
                            java.util.Map<Stage, int[]> subByStage,
                            java.util.Map<Stage, Long> elapsedByStage, CompileStep compileStep, int previousPeak, boolean finished,
                           int fineSlicesDone, int fineSliceLimit, Map<Stage, Long> workElapsedByStage, int activeLanes,
                           StartupCapEvidence.Progress cap, int compiled, long compileStepElapsedMillis, PlanningDetails details) {
        /** 无阶段时钟的测试数据保持速率未知。 */
        public Snapshot(boolean active, int total, int completed, int lanes, long elapsedMillis,
                        boolean rootSearch, boolean failed, int rootCandidate, int rootTotal,
                        int rootPhase, int structureCandidate, int structureTotal,
                        Stage stage, int subDone, int subTotal, java.util.Map<Stage, int[]> subByStage) {
            this(active, total, completed, lanes, elapsedMillis, rootSearch, failed, rootCandidate, rootTotal,
                    rootPhase, structureCandidate, structureTotal, stage, subDone, subTotal, subByStage,
                    java.util.Map.of(), CompileStep.ASSEMBLE_WINDOW, 0, false, 0, 0, Map.of(), -1,
                    StartupCapEvidence.Progress.EMPTY, 0, 0L, PlanningDetails.EMPTY);
        }

        public long stageElapsedMillis(Stage stage) {
            return elapsedByStage.getOrDefault(stage, 0L);
        }

        /** 并行工序的真实经过时间用于速率，不能与互斥的主阶段账本混算。 */
        public long workElapsedMillis(Stage stage) {
            return workElapsedByStage.getOrDefault(stage, 0L);
        }

        /** 同一套工作计数供长城与道路判断停滞，耗时和采样预估的波动不算施工进展。 */
        public String workSignature() {
            String base = active + "|" + failed + "|" + stage + "|" + completed + "|" + rootSearch + "|" + rootCandidate
                    + "|" + rootPhase + "|" + structureCandidate + "|" + subDone + "|" + fineSlicesDone + "|" + compileStep
                    + "|" + (stage == Stage.STRUCTURE_SCAN ? subFor(Stage.FINE_SAMPLE)[0] : 0);
            if (stage != Stage.COMPILE) return base;
            return switch (compileStep) {
                case CAP_EVIDENCE -> base + "|" + cap.pass() + "|" + cap.round();
                case PUBLISH_CHUNKS -> base + "|" + compiled;
                default -> base;
            };
        }

        /** 依次返回指定阶段的完成量和总量，未上报时均为零。 */
        public int[] subFor(Stage which) {
            int[] pair = subByStage.get(which);
            return pair == null ? new int[] {0, 0} : pair;
        }
        public int percent() {
            if (total <= 0) return 0;
            return Math.max(0, Math.min(100, Math.round(completed * 100.0F / total)));
        }

        public int rootPercent() {
            if (rootTotal <= 0) return 0;
            return Math.max(0, Math.min(100, Math.round(rootCandidate * 100.0F / rootTotal)));
        }

        /** 按当前阶段的计数单位换算百分比。选址或规划总量未知时，优先使用已上报的子进度。 */
        public int stagePercent() {
            return switch (stage) {
                case ROOT_SEARCH -> rootTotal > 0
                        ? rootPercent()
                        : (subTotal > 0 ? subPercent() : 0);
                case PREWARM -> total > 0
                        ? percent()
                        : (subTotal > 0 ? subPercent() : 0);
                case STRUCTURE_SCAN, FINE_SAMPLE, COMPILE, BACKFILL -> subPercent();
                case DONE -> 100;
            };
        }

        /** 子任务总量可能只是估算，运行中的子进度最多显示 99%。 */
        private int subPercent() {
            if (subTotal <= 0) return 0;
            if (subDone >= subTotal) return 99;
            return Math.max(0, Math.min(99, Math.round(subDone * 100.0F / subTotal)));
        }

        /** 并行工序按已完成工作量计分，预计总量增加时保留已显示的峰值。 */
        public int overallPercent() {
            // 未开工和零段没有完成证明；100 只由真正结案的当前会话产生。
            if (!active && !failed) return finished ? 100 : 0;
            return Math.max(previousPeak, WallProgressWeights.overall(this));
        }

        /** 兼容旧调用方。工序权重不能推算剩余秒数，总耗时始终由会话时钟给出。 */
        public long etaMillis() {
            return -1L;
        }

        /** 加载界面以秒显示经过时间，保留一位小数。 */
        public String elapsedSeconds() {
            return String.format(java.util.Locale.ROOT, "%.1f", elapsedMillis / 1000.0D);
        }
    }
}
