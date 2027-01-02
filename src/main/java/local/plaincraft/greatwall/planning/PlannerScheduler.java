package local.plaincraft.greatwall.planning;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.function.LongFunction;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.config.GreatWallConfig;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.geometry.Projection;
import local.plaincraft.greatwall.model.PlanLease;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.terrain.ConcurrencyPlan;
import local.plaincraft.greatwall.terrain.HydrologyClassifier;
import local.plaincraft.greatwall.terrain.LanePolicy;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;
import local.plaincraft.greatwall.terrain.OracleLane;

/** 所有规划任务共用同一个推进器；集成方须在持有 FEATURES 区域锁前获取未来结果。 */
public final class PlannerScheduler implements AutoCloseable {
    public record FailureEvidence(String phase, long segment, long operations, FailureCode code,
            String exceptionType, String message, String originalStack) {}
    private static final long MIB = 1024L * 1024;
    private final WorldRecipe recipe;
    private final ConcurrentHashMap<SegmentKey, CompletableFuture<RouteShape>> routeFlights = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SegmentKey, CompletableFuture<SegmentGeometry>> geometryFlights = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SegmentKey, CompletableFuture<SegmentPlan>> planFlights = new ConcurrentHashMap<>();
    private final FinalPlanStage finalPlans;
    private final ConcurrentHashMap<UUID, JobProgress> progress = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> state = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, FailureEvidence> failures = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicReference<Throwable> firstFailure =
            new java.util.concurrent.atomic.AtomicReference<>();
    private final PlannerPump pump;
    private final ContractStage contracts;
    private final FineSampleStage fineSamples;
    // 世界、维度、算法和精度随本调度器冻结，禁止跨会话共享坐标命中。
    private final ReferenceColumnMemo referenceColumns = new ReferenceColumnMemo(65_536);
    private final SiteProbeBatch.Dispatch siteSurveys;
    private final BulkPrewarmStage bulkPrewarm;
    private final RemoteSegmentPrefetch remote;
    private final PrefixSummaryIndex prefixes;
    private final PlannerCacheIo cacheIo;
    private final Executor io;
    private final AnchorField anchors;
    private final RidgePlanner ridge;
    private final HydrologyClassifier hydrology;
    /** 单段水文需要设操作上限，避免极端水面阻塞整个启动；保留已认证的证据。 */
    private static final long HYDROLOGY_OPERATION_CEILING = 4_000_000L;
    private final StartupWallRange startupRange;
    private final int maxGeometryInflight;
    private final long configuredWallLength;
    private final boolean usesLocalWaterBreaks;
    /** 通过线程名前缀识别执行资源，防止任务阻塞等待自身。 */
    private static final String pumpThreadPrefix = "pgw-planner-";
    private static final String laneThreadPrefix = "pgw-oracle-";
    private final HeightContractPlanner heights;
    private final SiteScheduler sites;
    private volatile StructureObstacleIndex siteObstacles = StructureObstacleIndex.empty(8);
    // 生产会话在接收查询前绑定扫描门；邻段请求与命中磁盘缓存也必须经过同一入口。
    private volatile LongFunction<CompletableFuture<Void>> structurePreparation =
            ignored -> CompletableFuture.completedFuture(null);
    // 准入状态和缓存归协作类拥有，调度器只负责任务推进及生命周期次序。
    private final PlannerAdmissions admissions;
    private final List<OracleLane> lanes;
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private final List<Lane> laneState;
    private final PriorityQueue<PlannerJob<?>> pending = new PriorityQueue<>(Comparator.<PlannerJob<?>, Priority>comparing(j -> j.priority)
            .thenComparingLong(j -> j.sequence));
    private final ArrayDeque<Runnable> geometryQueue = new ArrayDeque<>();
    /** 调用线程入队、推进线程出队；持锁仅操作队列，在锁外执行几何计算。 */
    private final Object geometryLock = new Object();
    private final Map<UUID, PlannerJob<?>> activeJobs = new HashMap<>();
    /** 有界保存最近请求的提权，供尚未入队的站表、补采和远段后续阶段继承。 */
    private final java.util.LinkedHashMap<Long, Priority> requestedPriorities = new java.util.LinkedHashMap<>();
    private int activeGeometry, credits;
    /** 限制并发初始化，防止多个原生噪声状态同时扩大工作集。 */
    private int initializing;
    private final int gameplayLanes = LanePolicy.resolve().gameplayLaneCount();
    private long deadline, sequence;
    private ScheduledFuture<?> startupTimer;
    public PlannerScheduler(WorldRecipe recipe, Supplier<NaturalTerrainOracle> oracleFactory, SegmentCacheStore cache, Executor io) {
        this(recipe, Objects.requireNonNull(oracleFactory), null, cache, io, GreatWallConfig.settings());
    }

    public PlannerScheduler(WorldRecipe recipe, List<OracleLane> bootstrapLanes, SegmentCacheStore cache, Executor io) {
        this(recipe, bootstrapLanes, cache, io, GreatWallConfig.settings());
    }

    /** 接管启动通道和选轴时的参数，重开时按本机环境重新分配并发。 */
    public PlannerScheduler(WorldRecipe recipe, List<OracleLane> bootstrapLanes, SegmentCacheStore cache, Executor io,
            GreatWallConfig.WorldSettings settings) {
        this(recipe, null, List.copyOf(bootstrapLanes), cache, io, settings);
    }

    private PlannerScheduler(WorldRecipe recipe, Supplier<NaturalTerrainOracle> oracleFactory,
            List<OracleLane> bootstrapLanes, SegmentCacheStore cache, Executor io, GreatWallConfig.WorldSettings settings) {
        this.recipe = Objects.requireNonNull(recipe);
        Objects.requireNonNull(cache); this.io = Objects.requireNonNull(io);
        if (!"minecraft:overworld".equals(recipe.dimension())) {
            throw new WallFailure(FailureCode.INVALID_RESOURCE, "only the overworld may own a wall planner");
        }
        if (!DeterministicHash.sha256(CanonicalCodec.recipe(recipe)).equals(recipe.recipeHash())) {
            throw new WallFailure(FailureCode.RECIPE_MISMATCH, "recipe semantic hash is not canonical");
        }
        if (!cache.recipeHash().equals(recipe.recipeHash())) throw new IllegalArgumentException("cache recipe mismatch");
        if (bootstrapLanes != null) {
            if (bootstrapLanes.size() < LanePolicy.MIN_LANES) {
                throw new IllegalArgumentException("at least " + LanePolicy.MIN_LANES + " bootstrap lanes required");
            }
            for (int index = 0; index < bootstrapLanes.size(); index++) {
                var lane = bootstrapLanes.get(index);
                if (lane.index() != index || !lane.session().equals(recipe.instance())
                        || !lane.fingerprint().equals(recipe.terrainHash())
                        || lane.diagnostics().containsKey("closed")) {
                    throw new WallFailure(FailureCode.STALE_SESSION, "bootstrap lane identity/settings/owner mismatch");
                }
            }
        }
        this.maxGeometryInflight = ConcurrencyPlan.startupGeometryInflight();
        long wallLength = settings.parameters().wallLengthBlocks();
        this.configuredWallLength = wallLength;
        int oceanLimit = settings.parameters().oceanBreakLengthBlocks();
        this.hydrology = WallRecipeRules.waterPassRouting(recipe.config())
                ? HydrologyClassifier.withOceanCrossingLimit(oceanLimit, wallLength)
                : new HydrologyClassifier(landFirstPlanning() ? oceanLimit : 0);
        this.usesLocalWaterBreaks = recipe.config().templateVersion()
                >= local.plaincraft.greatwall.model.WallRecipeRules.INTACT;
        long configuredSegments = GreatWallConfig.segmentsFor(wallLength);
        this.startupRange = StartupWallRange.resolve(wallLength, settings.unlimitedPrewarmBlocks(),
                segment -> StartupWallRange.segmentFits(recipe, configuredSegments, segment));
        this.remote = new RemoteSegmentPrefetch(startupRange.segments());
        this.anchors = new AnchorField(recipe);
        this.ridge = new RidgePlanner(recipe, anchors, settings.parameters(), referenceColumns);
        this.heights = new HeightContractPlanner(recipe); this.sites = new SiteScheduler(recipe);
        this.pump = new PlannerPump(factory("pgw-planner-" + recipe.instance()));
        this.siteSurveys = new SiteProbeBatch.Dispatch(pump, referenceColumns);
        pump.setRemoveOnCancelPolicy(true);
        this.contracts = new ContractStage(pump, recipe.instance(), state, progress, (segment, failure) -> {
            recordFailure(failure, "HEIGHT_CONTRACT", segment, 1);
            state.merge("job-failures", 1L, Long::sum);
            GreatWallMod.LOGGER.warn("[GreatWall:S1C] JOB_FAILED phase=HEIGHT_CONTRACT segment={} reason={}",
                    segment, failure.toString());
        }, this::closedFailure);
        this.lanes = bootstrapLanes != null ? List.copyOf(bootstrapLanes)
                : lanes(recipe, oracleFactory, LanePolicy.resolve().startupLaneCount());
        this.laneState = this.lanes.stream().map(ignored -> new Lane()).toList();
        this.admissions = new PlannerAdmissions(recipe.config().segmentBytes(), pump, state, this::closed,
                this::closedFailure, PlannerScheduler::retainedBytes);
        this.cacheIo = new PlannerCacheIo(pump, io, cache, state, this::failCacheIo);
        this.finalPlans = new FinalPlanStage(pump, cacheIo::persistFinalPlans, this::closed, this::closedFailure, state);
        this.prefixes = new PrefixSummaryIndex(i -> requireGeometry(i, Priority.PLAYER_PREFETCH),
                pump, cacheIo::readPrefix, cacheIo::persistPrefix);
        this.bulkPrewarm = new BulkPrewarmStage(this, pump, state, laneState.size(), maxGeometryInflight);
        this.fineSamples = new FineSampleStage(this, pump, prefixes, sites, laneState.size(), geometryFlights::get, io,
                bulkPrewarm::scheduledPlan);
    }

    private static List<OracleLane> lanes(WorldRecipe recipe, Supplier<NaturalTerrainOracle> oracleFactory,
                                          int count) {
        var built = new java.util.ArrayList<OracleLane>(count);
        for (int index = 0; index < count; index++) {
            built.add(new OracleLane(recipe.instance(), index, recipe.terrainHash(), oracleFactory));
        }
        return List.copyOf(built);
    }

    /** 分段阶段相互交叠，时长从本阶段可调度算起，包含队列等待。 */
    private void timeStartup(long segment, String stage, CompletableFuture<?> completion) {
        if (state.containsKey("startup-handoff")) return;
        long started = System.nanoTime();
        completion.thenRun(() -> GreatWallMod.LOGGER.info(
                "[GreatWall:分段] WALL_SEGMENT_STAGE segment={} stage={} elapsedMs={}",
                segment, stage, (System.nanoTime() - started) / 1_000_000L));
    }

    public PlanLease<RouteShape> requireRoute(long segment, Priority priority) {
        var key = key(segment);
        promote(segment, priority);
        return admissions.acquire(new PlannerAdmissions.Key("route", segment), MIB, RouteShape.class, () -> {
            var result = flight(routeFlights, key);
            afterStructurePreparation(segment, result, () -> {
                // 给余下的一段也预留足够分片。实际同时执行的任务数由现有共享通道和预算决定。
                int stripes = landFirstPlanning() && !state.containsKey("startup-handoff") ? lanes.size() : 1;
                timeStartup(segment, "route", result);
                new RouteStage(key, priority, ridge, pump, this::enqueue, () -> sequence++).start(stripes, result);
            });
            return result.thenApply(v -> v);
        });
    }

    public PlanLease<SegmentGeometry> requireGeometry(long segment, Priority priority) {
        var key = key(segment);
        promote(segment, priority);
        return admissions.acquire(new PlannerAdmissions.Key("geometry", segment), 2 * MIB, SegmentGeometry.class, () -> {
            var result = flight(geometryFlights, key);
            afterStructurePreparation(segment, result, () -> {
                synchronized (geometryLock) { geometryQueue.add(() -> startGeometry(key, priority, result)); }
                drainGeometry();
            });
            return result.thenApply(v -> v);
        });
    }

    public PlanLease<SegmentPlan> requirePlan(long segment, Priority priority) {
        var key = key(segment);
        promote(segment, priority);
        var lease = admissions.acquire(new PlannerAdmissions.Key("plan", segment), 4 * MIB, SegmentPlan.class, () -> {
            var result = flight(planFlights, key);
            afterStructurePreparation(segment, result, () -> startPlan(key, priority, result));
            return result.thenApply(v -> v);
        });
        return new PlanLease<>(lease.id(), lease.future().thenApply(finalPlans::published), lease::close);
    }

    private void startPlan(SegmentKey key, Priority priority, CompletableFuture<SegmentPlan> result) {
        long segment = key.index();
        var geometry = requireGeometry(segment, priority);
        var prefix = prefixes.requireBefore(segment);
        geometry.future().thenCombineAsync(prefix.future(), Pair::new, pump).whenCompleteAsync((inputs, error) -> {
            if (error != null) { geometry.close(); prefix.close(); result.completeExceptionally(error); return; }
            if (closed()) { geometry.close(); prefix.close(); result.completeExceptionally(closedFailure()); return; }
            if (inputs.prefix.terminal().isPresent() && inputs.prefix.terminal().get().segment() < segment) {
                // 终止后的段保留几何供编译墙身，但不生成站点、断点及建筑。
                local.plaincraft.greatwall.GreatWallMod.LOGGER.warn(
                        "[GreatWall:diag] PLAN_DEAD segment={} terminatedBySegment={} terminalSQ8={} "
                                + "ownTerminalSQ8={} routeSQ8={} ratioPct={} - body still compiles, "
                                + "stations/breaks/sites/components all empty",
                        segment, inputs.prefix.terminal().get().segment(),
                        inputs.prefix.terminal().get().localSQ8(),
                        inputs.geometry.terminal().map(Terminal::localSQ8).orElse(-1L),
                        inputs.geometry.localSQ8().getLast(),
                        inputs.geometry.localSQ8().getLast() == 0L ? 0L
                                : Math.round(100.0 * inputs.prefix.terminal().get().localSQ8()
                                        / inputs.geometry.localSQ8().getLast()));
                var table = new StationTable(List.of(), List.of(), "0".repeat(64));
                table = new StationTable(List.of(), List.of(), DeterministicHash.sha256(CanonicalCodec.stations(table)));
                result.complete(hashedPlan(inputs.geometry, inputs.prefix, table, List.of()));
                geometry.close(); prefix.close(); return;
            }
            cacheIo.readPlan(key).whenCompleteAsync((cached, cacheError) -> {
                if (closed()) { geometry.close(); prefix.close(); result.completeExceptionally(closedFailure()); return; }
                if (cacheError == null && cached.isPresent() && cached.get().prefix().equals(inputs.prefix)
                        && cached.get().geometry().hash().equals(inputs.geometry.hash())) {
                    result.complete(cached.get()); geometry.close(); prefix.close(); return;
                }
                preparePlan(key, priority, inputs, result, List.of(geometry, prefix));
            }, pump);
        }, pump);
    }

    /** 必须在首次请求前绑定；远段及其邻段先取得真实结构证据，再读缓存或选线。 */
    public void prepareStructuresWith(LongFunction<CompletableFuture<Void>> preparation) {
        structurePreparation = Objects.requireNonNull(preparation);
    }

    /** 启动时清掉尚未重新核对结构的远段累计摘要，保留已施工启动段的缓存。 */
    public CompletableFuture<Void> resetRemoteStructurePrefixes() {
        return cacheIo.resetRemoteStructurePrefixes(startupRange.segments());
    }

    /** 实扫证据变化才撤销该段的草稿与累计摘要，证据相同的重开继续命中缓存。 */
    public CompletableFuture<Void> verifyStructureEvidence(long segment, String hash) {
        key(segment);
        return cacheIo.verifyStructureEvidence(segment, hash);
    }

    private void afterStructurePreparation(long segment, CompletableFuture<?> result, Runnable continuation) {
        try {
            structurePreparation.apply(segment).whenCompleteAsync((ignored, error) -> {
                if (error != null) { result.completeExceptionally(error); return; }
                if (closed()) { result.completeExceptionally(closedFailure()); return; }
                try { continuation.run(); }
                catch (Throwable failure) { result.completeExceptionally(failure); }
            }, pump);
        } catch (Throwable failure) { result.completeExceptionally(failure); }
    }

    /** 最终缓坡先持久化再交给施工；重进档和运行中查询共享同一版站线。 */
    public CompletableFuture<Void> freezeStartupPlans(List<SegmentPlan> plans) {
        return finalPlans.freeze(plans);
    }

    /** 对外保留原调度入口；精采样和批量预热不创建额外线程池。 */
    public CompletableFuture<FineHeightIndex> requireFineSamples(Priority priority) {
        return fineSamples.requireFineSamplesOrdered(priority);
    }

    /** 远段草稿单独取齐占地证据，每段独立读写缓存，避免追加到已封口的启动批次。 */
    public CompletableFuture<FineHeightIndex> prepareRemoteSamples(SegmentPlan plan, java.nio.file.Path file) {
        return prepareRemoteSamples(plan, file, Priority.BACKGROUND);
    }

    public CompletableFuture<FineHeightIndex> prepareRemoteSamples(SegmentPlan plan, java.nio.file.Path file,
            Priority priority) {
        if (closed()) return CompletableFuture.failedFuture(closedFailure());
        if (!plan.geometry().key().equals(key(plan.geometry().key().index())) || !landFirstPlanning())
            return CompletableFuture.failedFuture(new IllegalArgumentException("远段精采需要本世界的正式陆地优先计划"));
        promote(plan.geometry().key().index(), priority);
        return RemoteFineSampleStage.prepare(this, pump, recipe, plan, file, io, laneState.size(), priority);
    }

    public void setFineSampleCache(local.plaincraft.greatwall.terrain.FineSampleCache cache) {
        fineSamples.setFineSampleCache(cache);
    }

    public void afterRoadBulk() { bulkPrewarm.afterRoadBulk(); }
    public void onBulkReady(Runnable hook) { bulkPrewarm.onBulkReady(hook); }
    public List<PlanLease<SegmentPlan>> prewarmLeases() { return bulkPrewarm.prewarmLeases(); }
    public void releasePrewarmLeases() { bulkPrewarm.releasePrewarmLeases(); }

    /** 启动轮询和每刻检查只读状态位，完整通道快照留给诊断与汇总日志。 */
    public boolean bulkReady() { return state.containsKey("bulk-ready"); }
    public boolean startupFailed() { return state.containsKey("startup-failed") || state.containsKey("bulk-failed"); }

    /** 启动状态是计数，真实异常另行保留，避免会话把业务失败误升级为程序错误。 */
    public Throwable startupFailure() {
        var bulkFailure = bulkPrewarm.failure();
        return bulkFailure == null ? firstFailure.get() : bulkFailure;
    }

    void driveStartupSlice() {
        // 交给游戏刻后，补采定时器只能检查关闭状态，不能重置已耗尽的刻预算。
        if (state.containsKey("startup-handoff")) return;
        // 预热和精采样共享原推进预算，避免新增互相抢占的调度器。
        credits = 4096;
        deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(25);
        dispatch();
    }

    /** 动态收口只提交缺列，服务端游戏刻和初采定时器停止时仍按原预算推进。 */
    CompletableFuture<List<WallFinePlanner.FineColumn>> requireSupplementalColumns(
            List<WallFinePlanner.Target> targets,Priority priority) {
        return requireSupplementalColumns(targets,priority,null);
    }

    CompletableFuture<List<WallFinePlanner.FineColumn>> requireSupplementalColumns(
            List<WallFinePlanner.Target> targets,Priority priority,
            local.plaincraft.greatwall.terrain.FineSampleCache cache) {
        return requireSupplementalColumns(targets,priority,cache,-1L);
    }

    CompletableFuture<List<WallFinePlanner.FineColumn>> requireSupplementalColumns(
            List<WallFinePlanner.Target> targets, Priority priority,
            local.plaincraft.greatwall.terrain.FineSampleCache cache,
            java.util.function.BiConsumer<Integer, Integer> progress) {
        return SupplementalColumnStage.sample(this, pump, targets, cache == null ? fineSamples.cache() : cache,
                priority, laneState.size(), -1L, progress);
    }

    private CompletableFuture<List<WallFinePlanner.FineColumn>> requireSupplementalColumns(
            List<WallFinePlanner.Target> targets,Priority priority,
            local.plaincraft.greatwall.terrain.FineSampleCache cache,long segment) {
        return SupplementalColumnStage.sample(this,pump,targets,
                cache==null?fineSamples.cache():cache,priority,laneState.size(),segment);
    }

    /** 收口足迹稳定后再合并提交，正常启动只写一次初采与补采的并集。 */
    CompletableFuture<Boolean> finishFineSampleCache(FineHeightIndex terrain){return fineSamples.finishCache(terrain);}

    ReferenceColumnMemo referenceColumns() { return referenceColumns; }

    /** 请求数保留截面重复项，命中和缺列数均按本次请求的唯一坐标统计。 */
    void recordSupplementalColumns(int requested, int cached, int missing) {
        state.merge("supplemental-requested-targets", (long) requested, Long::sum);
        state.merge("supplemental-cached-columns", (long) cached, Long::sum);
        state.merge("supplemental-missing-columns", (long) missing, Long::sum);
    }

    CompletableFuture<List<WallFinePlanner.FineColumn>> enqueueSupplemental(List<WallFinePlanner.Target> targets,
            Priority priority,long segment) {
        var result=new CompletableFuture<List<WallFinePlanner.FineColumn>>();
        enqueue(new SupplementalJob(targets,priority,result,segment));
        return result;
    }

    void cancelDemandTimer() {
        if (startupTimer != null) startupTimer.cancel(false);
    }

    public PlanLease<PlanWindow> requireWindow(ChunkKey chunk, int marginBlocks, Priority priority) {
        if (closed()) throw closedFailure();
        if (marginBlocks < 0 || marginBlocks > 512) throw new IllegalArgumentException("window margin 0..512");
        if (!chunk.dimension().equals(recipe.dimension())) {
            return new PlanLease<>(UUID.randomUUID(), CompletableFuture.completedFuture(new PlanWindow(List.of())), () -> {});
        }
        int x0 = Math.toIntExact(Math.multiplyExact((long) chunk.x(), 16));
        int z0 = Math.toIntExact(Math.multiplyExact((long) chunk.z(), 16));
        long minU = Long.MAX_VALUE, maxU = Long.MIN_VALUE, minB = Long.MAX_VALUE, maxB = Long.MIN_VALUE;
        for (int dx : new int[] {0, 15}) for (int dz : new int[] {0, 15}) {
            int x = Math.addExact(x0, dx), z = Math.addExact(z0, dz);
            long u = Projection.axisUQ8(recipe.axis(), x, z);
            minU = Math.min(minU, u); maxU = Math.max(maxU, u);
            long side = Math.addExact(-Math.multiplyExact((long) x - recipe.axis().origin().x(), recipe.axis().ezQ30()),
                    Math.multiplyExact((long) z - recipe.axis().origin().z(), recipe.axis().exQ30()));
            long b = FixedMath.roundDiv(side, 1L << 22);
            minB = Math.min(minB, b); maxB = Math.max(maxB, b);
        }
        long lateral = (512L + 512 + 96 + marginBlocks) * 256;
        if (minB > lateral || maxB < -lateral || maxU + (96L + marginBlocks) * 256 < 0) {
            return new PlanLease<>(UUID.randomUUID(), CompletableFuture.completedFuture(new PlanWindow(List.of())), () -> {});
        }
        long first = Math.max(0, Projection.segmentAt(minU - (96L + marginBlocks) * 256));
        long last = Math.max(0, Projection.segmentAt(maxU + (96L + marginBlocks) * 256));
        if (last - first >= 5) throw new WallFailure(FailureCode.OUT_OF_BOUNDS, "window requires more than five segments");
        var leases = new ArrayList<PlanLease<SegmentPlan>>();
        CompletableFuture<List<SegmentPlan>> chain = CompletableFuture.completedFuture(List.of());
        try {
            for (long i = first; i <= last; i++) {
                if (!safeSegment(i)) break;
                var lease = requirePlan(i, priority); leases.add(lease);
                chain = chain.thenCombineAsync(lease.future(), (list, plan) -> {
                    var copy = new ArrayList<>(list); copy.add(plan); return List.copyOf(copy);
                }, pump);
            }
        } catch (Throwable failure) {
            leases.forEach(PlanLease::close);
            return new PlanLease<>(UUID.randomUUID(), CompletableFuture.failedFuture(failure), () -> {});
        }
        return admissions.outer(chain.thenApply(list -> new PlanWindow(list.stream().filter(p -> p.prefix().terminal().isEmpty()
                || p.prefix().terminal().get().segment() >= p.geometry().key().index()).toList())), () -> leases.forEach(PlanLease::close));
    }

    /** 先启动按需推进供入口查询；结构索引安装后再开始批量预热。 */
    public void startupPump() {
        if (closed()) throw closedFailure();
        if (state.putIfAbsent("startup", 1L) != null) return;
        state.put("demand-only", 1L);
        pump.execute(() -> {
            startupTimer = pump.scheduleWithFixedDelay(() -> {
                state.merge("startup-pump-iterations", 1L, Long::sum);
                driveStartupSlice();
            }, 0, 1, TimeUnit.MILLISECONDS);
            // 此处就绪只表示按需推进可用，不表示首批计划已完成。
            state.put("startup-ready", 1L);
            // 服务端游戏刻暂停时由看门狗继续推进规划。
            startWatchdog();
        });
    }

    /** 初始化中的通道也算忙，精采样不能因此误判停滞。 */
    boolean lanesIdle() {
        for (var lane : laneState) {
            if (lane.busy || lane.initializing) return false;
        }
        return true;
    }

    long completedBatches() { return state.getOrDefault("batch-count", 0L); }

    /** 切片整片交付才增加列数。分批续跑及等待读盘、定高回调期间都可能暂时没有忙通道。 */
    boolean idleForFineSample(long previousBatches) {
        return completedBatches() == previousBatches && lanesIdle()
                && state.getOrDefault("io-pending", 0L) == 0
                && state.getOrDefault("contract-active", 0L) == 0;
    }

    /** 统一聚合原生通道日志指标，便于定位地形成本。 */
    long laneDiagnostic(String key) {        long total = 0L;
        for (var lane : lanes) total += lane.diagnostics().getOrDefault(key, 0L);
        return total;
    }

    /** 一次收集全部通道，阶段日志按同一份采样值计算差分。 */
    Map<String, Long> laneDiagnostics() {
        var totals = new HashMap<String, Long>();
        for (var lane : lanes) lane.diagnostics().forEach((key, value) -> totals.merge(key, value, Long::sum));
        return Map.copyOf(totals);
    }

    public StartupWallRange startupRange() { return startupRange; }

    long prewarmTargetSegments() { return startupRange.segments(); }

    /** 服务端每秒交接一次主世界玩家的最远需求，推进器仅接收段号。 */
    public void prefetchThrough(long target,
            java.util.function.Function<SegmentPlan, CompletableFuture<?>> prepare) {
        if (configuredWallLength != 0 || target < startupRange.segments() || closed()) return;
        pump.execute(() -> {
            if (closed() || !bulkReady()) return;
            remote.advance(target, this::safeSegment, index -> requirePlan(index, Priority.BACKGROUND),
                    prepare, pump, state);
        });
    }

    public void tick(SliceBudget budget) {
        Objects.requireNonNull(budget);
        if (closed()) return;
        // 仅保留最新游戏刻预算，避免推进暂时阻塞时累积待处理任务。
        state.put("tick-operations", (long) budget.maxOperations()); state.put("tick-deadline", budget.deadlineNanos());
        state.put("last-tick-nanos", System.nanoTime());
        if (state.putIfAbsent("tick-enqueued", 1L) != null) return;
        pump.execute(() -> {
            state.remove("tick-enqueued");
            if (state.putIfAbsent("startup-handoff", 1L) == null) referenceColumns.finishSurvey();
            if (startupTimer != null) {
                startupTimer.cancel(false);
                startupTimer = null;
            }
            credits = Math.toIntExact(Math.min(65536, state.getOrDefault("tick-operations", 0L)));
            deadline = state.getOrDefault("tick-deadline", 0L);
            dispatch();
        });
    }

    /** 首个游戏刻撤销启动定时器，随后由看门狗补足服务端暂停时的推进。 */
    private static final long WATCHDOG_STALL_NANOS =
            java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                    Math.max(500L, Long.getLong("greatwall.planner.watchdogStallMs", 3_000L)));
    private ScheduledFuture<?> watchdogTimer;

    /** 每轮先检查游戏刻时间，仅在停滞时领取预算。 */
    public void startWatchdog() {
        if (closed()) throw closedFailure();
        if (state.putIfAbsent("watchdog", 1L) != null) return;
        pump.execute(() -> {
            try {
                watchdogTimer = pump.scheduleWithFixedDelay(this::watchdogCheck, 1, 1,
                        java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.RejectedExecutionException stopped) {
                if (!closed()) state.put("watchdog-rejected", 1L);
            }
        });
    }

    private void watchdogCheck() {
        if (closed()) return;
        long last = state.getOrDefault("last-tick-nanos", 0L);
        // 首个游戏刻前仍有初始化定时器，无需额外驱动。
        if (last == 0L) return;
        if (System.nanoTime() - last < WATCHDOG_STALL_NANOS) return;
        // 游戏刻停止时补充预算，恢复后交还服务端驱动。
        state.merge("watchdog-rescues", 1L, Long::sum);
        credits = 4096;
        deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(25);
        dispatch();
    }

    public Map<UUID, JobProgress> progress() { return Map.copyOf(progress); }
    public Map<String, FailureEvidence> failures() { return Map.copyOf(failures); }
    public Map<String, Long> diagnostics() {
        var result = new HashMap<>(state);
        result.put("max-geometry-inflight", (long) maxGeometryInflight);
        for (var lane : lanes) lane.diagnostics().forEach((key, value) -> result.put("lane-" + lane.index() + "-" + key, value));
        return Map.copyOf(result);
    }
    public CompletableFuture<Void> drain() { return drained.copy(); }

    /** 结构扫描结束后才能安装索引并启动批量任务，避免先算出不绕行路线。 */
    public void setObstacles(StructureObstacleIndex index) {
        ridge.setObstacles(index);
        siteObstacles = index;
    }

    /** 终态楼高必须对照选线时安装的同一批结构，而不是再读不同窗口的世界。 */
    public StructureObstacleIndex siteObstacles() { return siteObstacles; }

    boolean landFirstPlanning() { return local.plaincraft.greatwall.model.WallRecipeRules.landFirst(recipe.config()); }
    boolean proceduralCaps() { return !local.plaincraft.greatwall.model.WallRecipeRules.hasAuthoredAccess(recipe.config().templateVersion()); }

    public SegmentGeometry computeGeometryNow(long segment, NaturalTerrainOracle diagnosticOracle) {
        key(segment);
        if (!diagnosticOracle.supportsSynchronousDiagnostics()) {
            throw new IllegalStateException("synchronous geometry is restricted to explicitly supplied analytic fixtures");
        }
        String thread = Thread.currentThread().getName().toLowerCase(java.util.Locale.ROOT);
        if (thread.contains("worldgen") || thread.contains("c2me")) {
            throw new IllegalStateException("synchronous diagnostic computation is forbidden on worldgen threads");
        }
        long started = System.nanoTime();
        try (var oracle = diagnosticOracle) {
            var center = computeRoute(segment, oracle);
            var previous = segment == 0 ? Optional.<RouteShape>empty() : Optional.of(computeRoute(segment - 1, oracle));
            var next = safeSegment(segment + 1) ? Optional.of(computeRoute(segment + 1, oracle)) : Optional.<RouteShape>empty();
            var cursor = hydrology.begin(new RouteNeighborhood(center, previous, next), oracle, 96000,
                    usesLocalWaterBreaks);
            while (hydrology.advance(cursor, 64) != WorkState.DONE) if (closed()) throw closedFailure();
            return geometry(center, hydrology.finish(cursor), cursor.logicalColumns(), next.isEmpty(),
                    usesLocalWaterBreaks ? List.of() : oceanRuns(center, oracle));
        } finally {
            state.merge("synchronous-count", 1L, Long::sum);
            state.merge("synchronous-max-nanos", System.nanoTime() - started, Math::max);
        }
    }

    private RouteShape computeRoute(long segment, NaturalTerrainOracle oracle) {
        var c = ridge.begin(key(segment), oracle);
        while (ridge.advance(c, 64) != WorkState.DONE) if (closed()) throw closedFailure();
        return ridge.finish(c);
    }

    private void startGeometry(SegmentKey key, Priority priority, CompletableFuture<SegmentGeometry> result) {
        activeGeometry++;
        result.whenCompleteAsync((v, error) -> { activeGeometry--; drainGeometry(); }, pump);
        cacheIo.readGeometry(key).whenCompleteAsync((cached, error) -> {
            if (closed()) { result.completeExceptionally(closedFailure()); return; }
            if (error == null && cached.isPresent()) { result.complete(cached.get()); return; }
            var center = requireRoute(key.index(), priority);
            var previous = key.index() == 0 ? null : requireRoute(key.index() - 1, priority);
            var next = safeSegment(key.index() + 1) ? requireRoute(key.index() + 1, priority) : null;
            var previousFuture = previous == null ? CompletableFuture.<RouteShape>completedFuture(null) : previous.future();
            var nextFuture = next == null ? CompletableFuture.<RouteShape>completedFuture(null) : next.future();
            var owned = new ArrayList<PlanLease<?>>(); owned.add(center); if (previous != null) owned.add(previous); if (next != null) owned.add(next);
            center.future().thenCombineAsync(previousFuture, (a, b) -> new RouteNeighborhood(a, Optional.ofNullable(b), Optional.empty()), pump)
                    .thenCombineAsync(nextFuture, (a, b) -> new RouteNeighborhood(a.center(), a.previous(), Optional.ofNullable(b)), pump)
                    .whenCompleteAsync((routes, failure) -> {
                        if (failure != null) { owned.forEach(PlanLease::close); result.completeExceptionally(failure); return; }
                        result.whenComplete((v, e) -> owned.forEach(PlanLease::close));
                        new HydroJob(routes, priority, result).start();
                    }, pump);
        }, pump);
    }

    private void drainGeometry() {
        while (!closed() && activeGeometry < maxGeometryInflight) {
            Runnable next;
            // 持锁出队后才执行，避免几何计算堵住调用线程。
            synchronized (geometryLock) { next = geometryQueue.pollFirst(); }
            if (next == null) return;
            next.run();
        }
    }

    private void preparePlan(SegmentKey key, Priority priority, Pair inputs, CompletableFuture<SegmentPlan> result, List<PlanLease<?>> initial) {
        var owned = new ArrayList<PlanLease<?>>(initial);
        CompletableFuture<GeometryWindow> window = CompletableFuture.completedFuture(new GeometryWindow(List.of(inputs.geometry), List.of(inputs.prefix)));
        for (long neighbor : new long[] {key.index() - 1, key.index() + 1}) {
            if (neighbor < 0 || !safeSegment(neighbor) || inputs.geometry.terminal().isPresent() && neighbor > key.index()) continue;
            var geometry = requireGeometry(neighbor, priority); var prefix = prefixes.requireBefore(neighbor);
            owned.add(geometry); owned.add(prefix);
            var pair = geometry.future().thenCombineAsync(prefix.future(), Pair::new, pump);
            window = window.thenCombineAsync(pair, (w, p) -> {
                if (p.prefix.beforeSegment() != p.geometry.key().index()) return w;
                var gs = new ArrayList<>(w.segments()); gs.add(p.geometry);
                var ps = new ArrayList<>(w.prefixes()); ps.add(p.prefix);
                return new GeometryWindow(gs, ps);
            }, pump);
        }
        result.whenComplete((v, e) -> owned.forEach(PlanLease::close));
        window.whenCompleteAsync((w, error) -> {
            if (error != null) { result.completeExceptionally(error); return; }
            try {
                long from = inputs.prefix.lengthBeforeQ8(), to = from + inputs.geometry.localSQ8().getLast();
                if (landFirstPlanning()) {
                    // 楼址依赖冻结水文，在地形通道上分批抽查，不能卡住调度线程。
                    var selection = new SiteSelection(inputs, new AdaptiveSiteSearch(recipe, sites, siteObstacles,
                            w, from, to), priority);
                    var selected = selection.result;
                    timeStartup(inputs.geometry.key().index(), "sites", selected);
                    result.whenComplete((value, failure) -> { if (!selected.isDone()) selected.cancel(false); });
                    selected.whenCompleteAsync((choice, failure) -> {
                        if (result.isDone()) return;
                        if (failure != null) result.completeExceptionally(failure);
                        else prepareHeightContract(inputs, choice, priority, result);
                    }, pump);
                    selection.next();
                    return;
                }
                prepareHeightContract(inputs, new SelectedSites(sites.schedule(w, from, to), Map.of()), priority, result);
            } catch (Throwable failure) { result.completeExceptionally(failure); }
        }, pump);
    }

    /** 只有楼址与站表已确定的独立查询才拆片；等待批采时不占用原生通道。 */
    private void prepareHeightContract(Pair inputs, SelectedSites choice, Priority priority,
            CompletableFuture<SegmentPlan> result) {
        if (result.isDone()) return;
        try {
            timeStartup(inputs.geometry.key().index(), "heightContract", result);
            var points = heights.samplePoints(inputs.geometry, inputs.prefix, choice.sites());
            var columns = requireSupplementalColumns(ContractColumnSamples.missing(points, choice.columns()),
                    priority,null,inputs.geometry.key().index());
            result.whenComplete((value, failure) -> { if (!columns.isDone()) columns.cancel(false); });
            columns.whenCompleteAsync((sampled, failure) -> {
                if (result.isDone()) return;
                if (failure != null) { result.completeExceptionally(failure); return; }
                try {
                    var resolved = ContractColumnSamples.resolve(points, choice.columns(), sampled);
                    // 列已冻结，求解不再初始化原生地形或领取采样预算。
                    long segment = inputs.geometry.key().index();
                    result.thenAcceptAsync(plan -> cacheIo.persist(finalPlans.forPersistence(plan)), pump);
                    var requested = requestedPriorities.getOrDefault(segment, priority);
                    contracts.submit(segment, requested.compareTo(priority) < 0 ? requested : priority, result, () -> {
                        var solved = heights.solveWithSites(inputs.geometry, inputs.prefix, choice.sites(), resolved);
                        return hashedPlan(inputs.geometry, inputs.prefix, solved.stations(),
                                sites.bindHeights(solved.sites(), solved.stations()));
                    });
                } catch (Throwable error) { result.completeExceptionally(error); }
            }, pump);
        } catch (Throwable failure) { result.completeExceptionally(failure); }
    }

    static java.util.List<local.plaincraft.greatwall.planning.OceanRouteScan.OceanRun> oceanRuns(
            local.plaincraft.greatwall.model.WallTypes.RouteShape route, NaturalTerrainOracle source) {
        if (source == null || route == null) return java.util.List.of();
        var points = route.points();
        var arcs = route.localSQ8();
        if (points.isEmpty() || arcs.size() != points.size()) return java.util.List.of();
        var keys = new java.util.ArrayList<String>(points.size());
        for (var point : points) {
            keys.add(source.biomeKeyAt(local.plaincraft.greatwall.geometry.FixedMath.floorBlock(point.xQ8()),
                    local.plaincraft.greatwall.geometry.FixedMath.floorBlock(point.zQ8())));
        }
        return local.plaincraft.greatwall.planning.OceanRouteScan.scan(keys, arcs);
    }

    private SegmentGeometry geometry(RouteShape route, List<WaterEvidence> water, int hydroColumns, boolean last,
            List<local.plaincraft.greatwall.planning.OceanRouteScan.OceanRun> seas) {
        // 旧地标配方会把有海床的宽海改成连续水墙。新配方保留超限海段，供楼址和两岸收口共用。
        if (WallRecipeRules.hasLandmarks(recipe.config().templateVersion())
                && !WallRecipeRules.waterPassRouting(recipe.config()))
            water = water.stream().map(SiteScheduler::continuousCrossing).toList();
        // 历史配方按首个海面截断；新配方以真实水段局部收口，计划终点只受长度/世界边界限制。
        Optional<Terminal> terminal = usesLocalWaterBreaks ? Optional.empty() : OceanRouteScan
                .firstTerminating(seas)
                .map(run -> new Terminal(route.key().index(),
                        route.localSQ8().get(Math.min(route.localSQ8().size() - 1,
                                local.plaincraft.greatwall.planning.OceanRouteScan.shoreIndex(run))),
                        TerminalKind.OCEAN));
        if (terminal.isPresent()) {
            local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                    "[GreatWall:S1C] OCEAN_ROUTE_SCAN segment={} seas={} terminal=biome localSQ8={}",
                    route.key().index(), seas.size(), terminal.get().localSQ8());
        }
        if (!usesLocalWaterBreaks && terminal.isEmpty()) terminal = water.stream().filter(w -> w.classification() == WaterClass.WIDE
                && w.crossing().fromQ8() >= 0 && w.crossing().fromQ8() < route.localSQ8().getLast())
                .map(w -> new Terminal(route.key().index(), w.crossing().fromQ8(), TerminalKind.OCEAN))
                .min(Comparator.comparingLong(Terminal::localSQ8));
        if (terminal.isEmpty() && last) {
            int index = route.points().size() - 1;
            if (usesLocalWaterBreaks && configuredWallLength > 0) {
                long remainingU = configuredWallLength - route.key().index() * GreatWallConfig.SEGMENT_BLOCKS;
                index = Math.toIntExact(Math.clamp(remainingU, 1, index));
            }
            terminal = Optional.of(new Terminal(route.key().index(), route.localSQ8().get(index), TerminalKind.WORLD_LIMIT));
        }
        // 分别记录群系、测深或窗口边界，便于定位提前终止。
        local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                "[GreatWall:diag] TERMINAL_SOURCE segment={} source={} localSQ8={} routeSQ8={} "
                        + "waterRuns={} wideRuns={} biomeTerminal={} last={}",
                route.key().index(),
                terminal.isEmpty() ? "none" : (terminal.get().kind() == TerminalKind.WORLD_LIMIT
                        ? "world-limit" : (water.stream().anyMatch(w -> w.classification() == WaterClass.WIDE)
                        && !seas.isEmpty() ? "wide-water-or-biome" : "wide-water")),
                terminal.map(Terminal::localSQ8).orElse(-1L), route.localSQ8().getLast(),
                water.size(), water.stream().filter(w -> w.classification() == WaterClass.WIDE).count(),
                !seas.isEmpty(), last);
        var g = new SegmentGeometry(route.key(), route.points(), route.localSQ8(), water, terminal, route.start(), route.end(),
                route.searchColumns() + route.boundaryColumns() + hydroColumns, route.degradation(), "0".repeat(64));
        return new SegmentGeometry(g.key(), g.points(), g.localSQ8(), g.water(), g.terminal(), g.start(), g.end(), g.logicalColumns(), g.degradation(),
                DeterministicHash.sha256(CanonicalCodec.geometry(g)));
    }

    private static SegmentPlan hashedPlan(SegmentGeometry g, PrefixSummary p, StationTable t, List<SiteRecord> sites) {
        var plan = new SegmentPlan(g, p, t, sites, "0".repeat(64));
        return new SegmentPlan(g, p, t, sites, DeterministicHash.sha256(CanonicalCodec.plan(plan)));
    }

    private void enqueue(PlannerJob<?> job) {
        if (closed()) { job.result.completeExceptionally(closedFailure()); return; }
        if (job.result.isDone()) return;
        var requested = requestedPriorities.getOrDefault(segmentOf(job), job.priority);
        if (requested.compareTo(job.priority) < 0) job.priority = requested;
        job.queuedAt = System.nanoTime();
        pending.add(job); activeJobs.put(job.id, job);
        progress.put(job.id, new JobProgress(job.id, job.phase, 0, 1, true));
        job.result.whenComplete((value, failure) -> {
            if (!job.result.isCancelled() || closed()) return;
            try {
                pump.execute(() -> {
                    // 未派发的任务没有游标，取消后直接出队，避免为清理任务等待预算或初始化通道。
                    if (pending.remove(job)) {
                        activeJobs.remove(job.id);
                        progress.remove(job.id);
                    } else dispatch();
                });
            } catch (RejectedExecutionException stopped) { /* 关闭过程统一排空原通道。 */ }
        });
        dispatch();
    }

    private void promote(long segment, Priority priority) {
        Objects.requireNonNull(priority);
        pump.execute(() -> {
            requestedPriorities.merge(segment, priority, (old, next) -> old.compareTo(next) < 0 ? old : next);
            if (requestedPriorities.size() > 4096) requestedPriorities.remove(requestedPriorities.keySet().iterator().next());
            contracts.promote(segment, priority);
            for (var job : activeJobs.values()) {
                long index = segmentOf(job);
                if (index < 0L) continue;
                if (index == segment && priority.compareTo(job.priority) < 0) {
                    boolean queued = pending.remove(job);
                    job.priority = priority;
                    if (queued) pending.add(job);
                }
            }
        });
    }

    private void dispatch() {
        if (closed()) return;
        int capacity = state.containsKey("startup-handoff") ? Math.min(gameplayLanes, laneState.size())
                : LanePolicy.availableLanes(laneState.size());
        int busy = 0;
        int parked = 0;
        for (var slot : laneState) {
            if (slot.busy) busy++;
            else if (slot.job != null) parked++;
        }
        state.put("active-lane-capacity", (long) capacity);
        for (int lane = 0; lane < laneState.size(); lane++) {
            var slot = laneState.get(lane);
            if (slot.busy) continue;
            boolean cancelled = slot.job != null && slot.job.result.isCancelled();
            // 取消只归还原生列，不领取采样预算，预算过期时也不能把列永久留在通道中。
            if (!cancelled && (busy >= capacity || credits <= 0 || System.nanoTime() >= deadline)) continue;
            // 降档前已开始的游标仍在原通道归还；新任务只进入降档后的可用通道。
            if (slot.job == null && lane >= capacity) continue;
            // 先续完降档前停在高编号通道的游标，避免低编号通道不断领取新任务使其饥饿。
            if (slot.job == null && parked > 0) continue;
            if (slot.job == null && pending.isEmpty()) continue;
            var nativeLane = lanes.get(lane);
            if (!slot.ready) {
                // 限制原生地形初始化并发，压住多个噪声状态叠加的工作集。
                if (!slot.initializing && initializing < LanePolicy.MAX_CONCURRENT_INITIALIZATIONS) {
                    slot.initializing = true;
                    initializing++;
                    nativeLane.start().whenCompleteAsync((value, error) -> {
                        initializing--;
                        slot.initializing = false;
                        if (error != null) {
                            state.merge("lane-initialization-failures", 1L, Long::sum);
                            recordFailure(error, "NATIVE_INITIALIZATION", -1, 0);
                            routeFlights.forEach((key, future) -> future.completeExceptionally(error));
                            geometryFlights.forEach((key, future) -> future.completeExceptionally(error));
                            planFlights.forEach((key, future) -> future.completeExceptionally(error));
                            close();
                        } else { slot.ready = true; dispatch(); }
                    }, pump);
                }
                continue;
            }
            while (slot.job == null && !pending.isEmpty()) {
                var next = pending.poll();
                if (next.result.isDone()) {
                    activeJobs.remove(next.id);
                    progress.remove(next.id);
                } else {
                    slot.job = next;
                    // 首次分派等待包含通道初始化与前序任务。续跑同一游标不再计一次排队。
                    long queued = System.nanoTime() - next.queuedAt;
                    state.merge(next.phase + "-queue-nanos", queued, Long::sum);
                    state.merge(next.phase + "-max-queue-nanos", queued, Math::max);
                }
            }
            if (slot.job == null) continue;
            if (parked > 0) parked--;
            int limit = Math.min(GreatWallConfig.get().laneBatchOperations(), credits);
            int operations = cancelled ? 0 : slot.job.reservation(limit);
            credits -= operations;
            var job = slot.job; slot.busy = true;
            busy++;
            nativeLane.submit(oracle -> {
                Throwable error = null; boolean done = false; Object value = null;
                boolean reusable = true;
                long started = System.nanoTime();
                try {
                    if (closed()) throw closedFailure();
                    if (job.result.isDone()) {
                        job.abandon(oracle);
                        return new Batch(true, null, null, true);
                    }
                    // 每轮交付整批预算，避免每个原语都重复检查分派状态。
                    done = job.advance(oracle, operations);
                    if (done) value = job.value();
                } catch (Throwable failure) {
                    error = failure;
                    done = true;
                    // 原生列与任务绑定，清理必须在当前通道执行完再交还调度器。
                    try { job.abandon(oracle); }
                    catch (Throwable cleanupFailure) {
                        if (cleanupFailure != failure) failure.addSuppressed(cleanupFailure);
                        reusable = false;
                    }
                } finally {
                    // 按原生通道实际执行区间计时，包含异常清理和取消归还，跨通道累计值可能重叠。
                    long duration = System.nanoTime() - started;
                    state.merge("max-batch-nanos", duration, Math::max);
                    state.merge("batch-count", 1L, Long::sum);
                    state.merge(job.phase + "-batch-count", 1L, Long::sum);
                    state.merge(job.phase + "-batch-nanos", duration, Long::sum);
                    state.merge(job.phase + "-max-batch-nanos", duration, Math::max);
                    if (duration > TimeUnit.MILLISECONDS.toNanos(40)) state.merge("over-40ms-batches", 1L, Long::sum);
                }
                return new Batch(done, error, value, reusable);
            }).whenComplete((batch, submitError) -> {
                try { pump.execute(() -> {
                    slot.busy = false;
                    if (closed()) { job.result.completeExceptionally(closedFailure()); return; }
                    Throwable failure = submitError != null ? submitError : batch.failure();
                    if (failure != null) {
                        slot.job = null; activeJobs.remove(job.id); progress.remove(job.id);
                        recordFailure(failure, job.phase, segmentOf(job), job.operations);
                        job.result.completeExceptionally(failure);
                        state.merge("job-failures", 1L, Long::sum);
                        GreatWallMod.LOGGER.warn("[GreatWall:S1C] JOB_FAILED phase={} segment={} reason={}",
                                job.phase, segmentOf(job), failure.toString());
                        if (submitError != null || !batch.reusable()) {
                            // 执行器或列释放失败意味着通道状态未知，结束会话并保留原始错误。
                            local.plaincraft.greatwall.lifecycle.PrewarmProgress.finish(false);
                            close();
                        } else dispatch();
                        return;
                    }
                    boolean finished = batch.finished();
                    if (finished) {
                        slot.job = null; activeJobs.remove(job.id); progress.remove(job.id);
                        job.complete(batch.value());
                    } else {
                        progress.put(job.id, new JobProgress(job.id, job.phase, job.operations, Long.MAX_VALUE, true));
                    }
                    dispatch();
                }); } catch (RejectedExecutionException stopped) { job.result.completeExceptionally(closedFailure()); }
            });
        }
    }

    private <T> CompletableFuture<T> flight(ConcurrentHashMap<SegmentKey, CompletableFuture<T>> flights, SegmentKey key) {
        var future = new CompletableFuture<T>();
        if (flights.putIfAbsent(key, future) != null) throw new IllegalStateException("cache started duplicate loader");
        future.whenComplete((v, error) -> flights.remove(key, future)); return future;
    }

    private SegmentKey key(long segment) {
        if (closed()) throw closedFailure();
        if (!safeSegment(segment)) throw new WallFailure(FailureCode.OUT_OF_BOUNDS, "segment exceeds complete frozen envelope");
        return new SegmentKey(recipe.recipeHash(), recipe.dimension(), segment);
    }

    /** 配置长度和冻结包络都必须满足；后台、邻段和终止检查不能绕开。 */
    boolean safeSegment(long segment) {
        return StartupWallRange.segmentFits(recipe, startupRange.configuredSegments(), segment);
    }

    /** 诊断可建段数，零代表没有配置上限。 */
    public long configuredSegmentLimitForDiagnostics() { return startupRange.configuredSegments(); }

    private void failCacheIo(WallFailure failure) {
        // 最终计划或结构证据等必需写入被拒时，结束等待中的请求并保留原始原因。
        recordFailure(failure, "CACHE_IO", -1, 0);
        routeFlights.forEach((key, future) -> future.completeExceptionally(failure));
        geometryFlights.forEach((key, future) -> future.completeExceptionally(failure));
        planFlights.forEach((key, future) -> future.completeExceptionally(failure));
        close();
    }

    private static long retainedBytes(Object value) {
        if (value instanceof RouteShape r) return 4096L + 80L * r.points().size();
        if (value instanceof SegmentGeometry g) {
            long result = 4096L + 80L * g.points().size();
            for (var w : g.water()) result += 512L + 48L * (w.banks().size() + w.piers().size());
            return result;
        }
        if (value instanceof SegmentPlan p) return retainedBytes(p.geometry()) + 4096L + 96L * p.stations().stations().size()
                + 128L * p.stations().breaks().size() + 2048L * p.sites().size();
        throw new IllegalArgumentException("unknown cached object");
    }

    boolean closed() { return state.containsKey("closed"); }
    private void recordFailure(Throwable error, String phase, long segment, long operations) {
        firstFailure.compareAndSet(null, error);
        Throwable root = error;
        FailureCode code = null;
        while (true) {
            if (code == null && root instanceof WallFailure failure) code = failure.code();
            if (root.getCause() == null) break;
            root = root.getCause();
        }
        var text = new java.io.StringWriter();
        error.printStackTrace(new java.io.PrintWriter(text));
        failures.putIfAbsent("first", new FailureEvidence(phase, segment, operations,
                code == null ? FailureCode.INVALID_RESOURCE : code,
                root.getClass().getName(), String.valueOf(root.getMessage()), text.toString()));
    }
    private static long segmentOf(PlannerJob<?> job) {
        return switch (job) {
            case RouteStage.Step<?> route -> route.segment();
            case PlannerScheduler.HydroJob hydro -> hydro.routes.center().key().index();
            case PlannerScheduler.SiteSelection.Step step -> step.segment();
            case PlannerScheduler.SupplementalJob supplemental -> supplemental.segment;
            case FineSampleJob fine -> fine.segment();
            // 未知任务只影响日志标签，不能影响推进器生存。
            default -> -1L;
        };
    }
    WallFailure closedFailure() {
        var first = failures.get("first");
        return first == null ? new WallFailure(FailureCode.CLOSED, "planner session closed")
                : new WallFailure(first.code(), "planner failed in " + first.phase() + " segment="
                        + first.segment() + ": " + first.exceptionType() + ": " + first.message(), firstFailure.get());
    }
    /** 不允许推进线程、地形通道或高度执行线程等待自身调度器。 */
    public void assertOutsidePlanningThread(String purpose) {
        String thread = Thread.currentThread().getName();
        if (thread.startsWith(pumpThreadPrefix) || thread.startsWith(laneThreadPrefix)
                || thread.startsWith(ContractStage.THREAD_PREFIX)) {
            throw new IllegalStateException(purpose + " must not block on the planner from a planner-owned thread: " + thread);
        }
    }

    private static ThreadFactory factory(String name) {
        return runnable -> { Thread thread = new Thread(runnable, name); thread.setDaemon(true); return thread; };
    }

    @Override public void close() {
        if (state.putIfAbsent("closed", 1L) != null) return;
        routeFlights.forEach((key, future) -> future.completeExceptionally(closedFailure()));
        geometryFlights.forEach((key, future) -> future.completeExceptionally(closedFailure()));
        planFlights.forEach((key, future) -> future.completeExceptionally(closedFailure()));
        admissions.failPending();
        prefixes.close(); admissions.closeLeases();
        // 关闭后再遍历一次弱一致租约表，防止并发插入让缓存一直被钉住。
        admissions.closeLeases();
        // 未进入编译就退出时也必须归还预热租约。
        releasePrewarmLeases();
        fineSamples.persistOnClose();
        admissions.closeMemory();
        pump.execute(() -> {
            remote.close();
            if (startupTimer != null) startupTimer.cancel(false);
            if (watchdogTimer != null) watchdogTimer.cancel(false);
            bulkPrewarm.stopPrewarmTimer();
            fineSamples.stopFineSampleDriver();
            pending.forEach(job -> job.result.completeExceptionally(closedFailure()));
            // 已派发任务不在等待队列，关闭时须主动结束它们，避免晚回调被拒后永久挂起。
            activeJobs.values().forEach(job -> job.result.completeExceptionally(closedFailure()));
            pending.clear(); synchronized (geometryLock) { geometryQueue.clear(); }
            finalPlans.close();
            cacheIo.discardQueued();
            admissions.clearQueued();
            activeJobs.clear(); progress.clear();
            requestedPriorities.clear();
            contracts.close();
            lanes.forEach(OracleLane::close);
            List<CompletableFuture<?>> drainFutures = new ArrayList<>(lanes.size() + 2);
            lanes.forEach(lane -> drainFutures.add(lane.drain()));
            drainFutures.add(cacheIo.drain());
            drainFutures.add(contracts.drain());
            CompletableFuture.allOf(drainFutures.toArray(CompletableFuture[]::new))
                    .whenComplete((value, error) -> {
                        if (error == null) drained.complete(null); else drained.completeExceptionally(error);
                    });
            pump.shutdown();
        });
    }

    private record Pair(SegmentGeometry geometry, PrefixSummary prefix) {}
    private record Batch(boolean finished, Throwable failure, Object value, boolean reusable) {}
    private static final class Lane { private PlannerJob<?> job; private boolean busy, initializing, ready; }

    private final class SupplementalJob extends PlannerJob<List<WallFinePlanner.FineColumn>> {
        private final SupplementalColumnCursor cursor;
        private final CompletableFuture<List<WallFinePlanner.FineColumn>> completion;
        private final long segment;
        private SupplementalJob(List<WallFinePlanner.Target> targets,
                Priority priority,
                CompletableFuture<List<WallFinePlanner.FineColumn>> result,long segment) {
            super(PlannerScheduler.this.sequence++,priority,"SUPPLEMENTAL_COLUMNS",result);
            cursor=new SupplementalColumnCursor(targets,referenceColumns);completion=result;this.segment=segment;
        }
        @Override boolean advance(NaturalTerrainOracle oracle,int limit){
            if(completion.isDone()){cursor.abandon(oracle);return true;}
            operations+=limit;return cursor.advance(oracle,limit);
        }
        @Override void abandon(NaturalTerrainOracle oracle) { cursor.abandon(oracle); }
        @Override List<WallFinePlanner.FineColumn> value(){
            if (completion.isDone()) {
                cursor.releaseMeasurements();
                return List.of();
            }
            fineSamples.acceptSupplemental(cursor.probed());
            return cursor.result();
        }
    }

    // 阶段只拿完成信号和切片统计，游标调度与提权仍由同一队列负责。
    FineSampleJob enqueueFineSample(RoutePath path, int fromPoint, int toPoint, Priority priority,
            CompletableFuture<List<WallFinePlanner.FineColumn>> result,
            local.plaincraft.greatwall.terrain.FineSampleCache cache, java.util.function.IntPredicate wideAt,
            Map<Long, ColumnSample> walks, java.util.Set<Long> claims, long globalBaseQ8) {
        var job = new FineSampleJob(sequence++, path, fromPoint, toPoint, priority, result, cache, wideAt, walks, claims, globalBaseQ8);
        enqueue(job);
        return job;
    }

    private final class HydroJob extends PlannerJob<SegmentGeometry> {
        private final RouteNeighborhood routes;
        private HydrologyClassifier.Cursor cursor;
        /** 保留游标所属通道供结案识别海域。 */
        private NaturalTerrainOracle oracle;
        private HydroJob(RouteNeighborhood routes, Priority priority, CompletableFuture<SegmentGeometry> result) {
            super(PlannerScheduler.this.sequence++, priority, "HYDROLOGY", result); this.routes = routes;
            result.thenAcceptAsync(cacheIo::persist, pump);
        }
        /** 启动时让空闲通道分摊河床取证。只有收齐天然列后，才按里程判水、划分宽海与短跨。 */
        void start() {
            if (result.isDone()) return;
            if (!usesLocalWaterBreaks || laneState.size() == 1 || state.containsKey("startup-handoff")) {
                enqueue(this);
                return;
            }
            long started = System.nanoTime();
            try {
                cursor = hydrology.prepareRouteSpan(routes, 96000);
                var targets = new ArrayList<WallFinePlanner.Target>();
                cursor.visitTrace((x, z) -> targets.add(new WallFinePlanner.Target(x, z, 0)));
                long segment = routes.center().key().index();
                var batch = requireSupplementalColumns(targets, priority, null, segment);
                result.whenComplete((v, error) -> { if (error != null) batch.cancel(false); });
                batch.thenAcceptAsync(columns -> {
                    if (result.isDone()) return;
                    for (var column : columns) cursor.provide(column.x(), column.z(), column.sample());
                    GreatWallMod.LOGGER.info("[GreatWall:水文] WALL_HYDRO_TRACE segment={} columns={} elapsedMs={}",
                            segment, columns.size(), (System.nanoTime() - started) / 1_000_000L);
                    enqueue(this);
                }, pump).whenComplete((v, error) -> { if (error != null) result.completeExceptionally(error); });
            } catch (RuntimeException ex) {
                result.completeExceptionally(ex);
            }
        }

        @Override boolean advance(NaturalTerrainOracle oracle, int limit) {
            if (cursor == null) cursor = hydrology.begin(routes, oracle, 96000, usesLocalWaterBreaks);
            else if (this.oracle == null) cursor.bind(oracle);
            this.oracle = oracle;
            operations += limit;
            try {
                // 超出上限仅结束未认证水面，保持已认证的窄水、宽水和地基缺口。
                if (operations > HYDROLOGY_OPERATION_CEILING && !cursor.done()) {
                    hydrology.forceComplete(cursor);
                    return true;
                }
                return hydrology.advance(cursor, limit) == WorkState.DONE;
            } catch (WallFailure unresolved) {
                // 单列不能认证河床时沿用宽水域结案，其他异常继续上报；强制结案会清理游标。
                if (unresolved.code() != FailureCode.HYDROLOGY_UNRESOLVED || cursor.done()) throw unresolved;
                GreatWallMod.LOGGER.warn("[GreatWall:hydro] HYDROLOGY_FORCED_COMPLETE segment={} reason={}",
                        routes.center().key().index(), unresolved.getMessage());
                hydrology.forceComplete(cursor);
                return true;
            }
        }
        @Override SegmentGeometry value() {
            return geometry(routes.center(), hydrology.finish(cursor), cursor.logicalColumns(),
                    routes.next().isEmpty(), usesLocalWaterBreaks ? List.of() : oceanRuns(routes.center(), oracle));
        }

        @Override void abandon(NaturalTerrainOracle oracle) { hydrology.abandon(cursor); }

    }

    private record SelectedSites(List<SiteRecord> sites, Map<Point2q, ColumnSample> columns) {}

    /** 裁决与取证交替入队，任何通道都不持有游标等待其他通道。 */
    private final class SiteSelection {
        private final Pair inputs;
        private final AdaptiveSiteSearch search;
        private final Priority priority;
        private final PlanningRequest<SelectedSites> result = new PlanningRequest<>();
        private final AtomicInteger active = new AtomicInteger();
        private final AtomicInteger peak = new AtomicInteger();
        private long sampled, reused;

        SiteSelection(Pair inputs, AdaptiveSiteSearch search, Priority priority) {
            this.inputs = inputs;
            this.search = search;
            this.priority = priority;
        }

        void next() {
            if (result.isDone()) return;
            var decision = new Decision();
            submit(decision).thenAcceptAsync(choice -> {
                if (result.isDone()) return;
                if (decision.batch != null) {
                    sample(decision.batch);
                    return;
                }
                if (!state.containsKey("startup-handoff")) {
                    GreatWallMod.LOGGER.info("[GreatWall:楼址] WALL_SITE_SURVEY segment={} sampled={} reused={} peakLanes={}",
                            decision.segment(), sampled, reused, peak.get());
                }
                result.complete(choice);
            }, pump).whenComplete(this::failOnError);
        }

        private void sample(SiteProbeBatch batch) {
            var workers = new ArrayList<CompletableFuture<Void>>();
            for (var slice : batch.slices()) {
                workers.add(siteSurveys.submit(slice, result, ready -> submit(new Survey(ready))));
            }
            CompletableFuture.allOf(workers.toArray(CompletableFuture[]::new)).thenRunAsync(() -> {
                if (result.isDone()) return;
                for (var slice : batch.slices()) {
                    sampled += slice.sampled();
                    reused += slice.reused();
                }
                search.provide(batch);
                next();
            }, pump).whenComplete(this::failOnError);
        }

        private <T> CompletableFuture<T> submit(Step<T> step) {
            // 首错立即取消同批任务，已开始的游标由调度器在原通道归还。
            result.track(step.result).whenComplete(this::failOnError);
            enqueue(step);
            return step.result;
        }

        private void failOnError(Object ignored, Throwable failure) {
            if (failure != null) result.completeExceptionally(failure);
        }

        private abstract class Step<T> extends PlannerJob<T> {
            Step(String phase) {
                super(PlannerScheduler.this.sequence++, SiteSelection.this.priority, phase, new CompletableFuture<>());
            }
            long segment() { return inputs.geometry.key().index(); }
        }

        private final class Decision extends Step<SelectedSites> {
            private final int available;
            private SiteProbeBatch batch;

            Decision() {
                super("SITE_SELECTION");
                // 只在推进线程观察调度槽。当前段至少能用归还裁决游标的那个槽位。
                available = Math.max(1, (int) laneState.stream().filter(lane -> lane.job == null).count());
            }

            @Override boolean advance(NaturalTerrainOracle oracle, int limit) {
                for (int i = 0; i < limit && !search.done(); i++) {
                    operations++;
                    if (state.containsKey("startup-handoff")) search.advance(oracle);
                    else {
                        search.advance();
                        if (search.needsColumns()) {
                            if (search.reuseRequested(referenceColumns)) {
                                reused++;
                                continue;
                            }
                            batch = search.batch(oracle.cellWidth(), available);
                            return true;
                        }
                    }
                }
                return search.done();
            }

            @Override SelectedSites value() {
                if (batch != null) return null;
                long from = inputs.prefix.lengthBeforeQ8();
                var selected = sites.select(search.result(), from, from + inputs.geometry.localSQ8().getLast());
                var columns = new HashMap<Point2q, ColumnSample>();
                search.reuseVerified(selected, columns);
                if (segment() < startupRange.segments()) fineSamples.rememberSiteColumns(columns);
                return new SelectedSites(selected, Map.copyOf(columns));
            }
            @Override void abandon(NaturalTerrainOracle oracle) { search.abandon(oracle); }
        }

        private final class Survey extends Step<Void> {
            private final SiteProbeBatch.Cursor slice;

            Survey(SiteProbeBatch.Cursor slice) {
                super("SITE_SURVEY");
                this.slice = slice;
            }

            @Override int reservation(int limit) {
                return slice.reservation(limit);
            }

            @Override boolean advance(NaturalTerrainOracle oracle, int limit) {
                operations += limit;
                peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                try {
                    return slice.advance(oracle, limit, referenceColumns, fineSamples.cache());
                } finally {
                    active.decrementAndGet();
                }
            }
            @Override Void value() { return null; }
            @Override void abandon(NaturalTerrainOracle oracle) { slice.abandon(oracle); }
        }
    }

}
