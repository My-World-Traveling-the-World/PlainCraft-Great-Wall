package local.plaincraft.greatwall.lifecycle;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Supplier;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.config.GreatWallConfig;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.persistence.WorldManifest;
import local.plaincraft.greatwall.planning.PlannerScheduler;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;
import local.plaincraft.greatwall.terrain.OracleLane;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

/** 管理建档授权、主轴选址与配方落盘。各阶段由异步任务驱动，开服前也能完成。 */
public final class WorldBootstrap implements AutoCloseable {
    public record Frozen(DimensionBounds bounds, String terrainHash, String paletteHash, String templatesHash,
            Supplier<NaturalTerrainOracle> factory,
            BiPredicate<NaturalTerrainOracle, NaturalTerrainOracle.ColumnCursor> foundation,RootStructureScreen structures,
            local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance sanctuaryAvoidance, MacroRiverWater riverWater) {
        public Frozen(DimensionBounds bounds, String terrainHash, String paletteHash, String templatesHash,
                Supplier<NaturalTerrainOracle> factory,
                BiPredicate<NaturalTerrainOracle, NaturalTerrainOracle.ColumnCursor> foundation, RootStructureScreen structures,
                local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance sanctuaryAvoidance) {
            this(bounds, terrainHash, paletteHash, templatesHash, factory, foundation, structures, sanctuaryAvoidance,
                    MacroRiverWater.NONE);
        }
        public Frozen(DimensionBounds bounds,String terrainHash,String paletteHash,String templatesHash,
                Supplier<NaturalTerrainOracle> factory,BiPredicate<NaturalTerrainOracle,NaturalTerrainOracle.ColumnCursor> foundation){
            this(bounds,terrainHash,paletteHash,templatesHash,factory,foundation,null,
                    local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance.none());
        }
        public Frozen(DimensionBounds bounds,String terrainHash,String paletteHash,String templatesHash,
                Supplier<NaturalTerrainOracle> factory,BiPredicate<NaturalTerrainOracle,NaturalTerrainOracle.ColumnCursor> foundation,
                RootStructureScreen structures){
            this(bounds,terrainHash,paletteHash,templatesHash,factory,foundation,structures,
                    local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance.none());
        }
        public Frozen {
            Objects.requireNonNull(bounds); Objects.requireNonNull(factory); Objects.requireNonNull(foundation); Objects.requireNonNull(riverWater);
            local.plaincraft.greatwall.model.WallTypes.requireHash(terrainHash);
            local.plaincraft.greatwall.model.WallTypes.requireHash(paletteHash);
            local.plaincraft.greatwall.model.WallTypes.requireHash(templatesHash);
        }
    }
    private record RootBatch(Optional<RootSearch.Selection> selected, RootSearch.Progress progress,
            List<RootStructureScreen.Candidate> screen) {}
    private final MinecraftServer server;
    private final WorldManifest manifest;
    private final Executor io;
    private final long seed;
    private final GreatWallConfig.WorldSettings settings;
    private final RootAxisWindow rootWindow;
    private final boolean originallyInitialized;
    private final Thread eventOwner = Thread.currentThread();
    private final SpawnDomain earlyDomain = new SpawnDomain();
    private final ConcurrentHashMap<String, Boolean> state = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Point3i> spawn = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Frozen> frozen = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<OracleLane>> laneSnapshot = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, RootSearch.Progress> progress = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<RootSearch.Audit>> rootAudit = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, WorldRecipe> recipes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PlannerScheduler> transferred = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<CompletableFuture<?>>> ioFlights = new ConcurrentHashMap<>();
    private final CompletableFuture<WorldRecipeSelection> authorized;
    private final CompletableFuture<WorldRecipe> ready = new CompletableFuture<>();
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private final ScheduledThreadPoolExecutor rootPump;

    public WorldBootstrap(MinecraftServer server, WorldManifest manifest, Executor io) {
        this(server, manifest, io, server.getWorldData().worldGenOptions().seed(),
                server.getWorldData().overworldData().isInitialized(), ProductionRecipeVersions::newWorld);
    }

    WorldBootstrap(WorldManifest manifest, Executor io, long seed, boolean originallyInitialized) {
        this(null, manifest, io, seed, originallyInitialized, parameters ->
                ProductionRecipeVersions.config(1, 1, parameters.digest()));
    }

    WorldBootstrap(MinecraftServer server, WorldManifest manifest, Executor io, long seed, boolean originallyInitialized,
            Function<GreatWallConfig.Semantic, GenerationConfig> newWorld) {
        this.server = server; this.manifest = Objects.requireNonNull(manifest);
        this.io = Objects.requireNonNull(io); this.seed = seed; this.originallyInitialized = originallyInitialized;
        // 会话启动时在属主线程取一次参数，授权排队期间切换世界也不会串用新配置。
        settings = GreatWallConfig.freezeParameters();
        rootWindow = RootAxisWindow.of(settings.parameters().wallLengthBlocks(), settings.unlimitedPrewarmBlocks());
        var config = newWorld.apply(settings.parameters());
        rootPump = new ScheduledThreadPoolExecutor(1, task -> {
            var thread = new Thread(task, "pgw-root-pump-" + UUID.randomUUID());
            thread.setDaemon(true); return thread;
        });
        rootPump.setRemoveOnCancelPolicy(true);
        // 同一世界的区块等待共用一个计时线程。
        recipeTimeoutTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "pgw-recipe-timeout-" + UUID.randomUUID());
            thread.setDaemon(true); return thread;
        });
        // 授权后沿用所选配置，避免发布配方和读写根缓存各自重新取默认值。
        authorized = io(() -> WorldRecipeSelection.open(manifest, originallyInitialized, seed, config));
        authorized.whenComplete((value, error) -> {
            if (error != null) fail(error); else requestStart();
        });
    }

    /** 离线基础夹具使用第一版配方，正式世界由 ProductionRecipeVersions 选择版本。 */
    public static GenerationConfig defaultConfig() {
        return ProductionRecipeVersions.config(1, 1, GreatWallConfig.parameters().digest());
    }

    GreatWallConfig.Semantic parameters() { return settings.parameters(); }

    public void authorizeSpawnProbe(ChunkKey candidate, int nativeDependencyRadius) {
        owner(); active();
        if (originallyInitialized || state.containsKey("root-started") || recipes.containsKey("ready")) return;
        try { earlyDomain.authorize(candidate, nativeDependencyRadius); }
        catch (RuntimeException error) { fail(error); throw error; }
    }

    public boolean mayPassBeforeRecipe(ChunkKey requested) {
        // 长城停用后放行普通区块，避免树木生成继续等待。
        if (state.containsKey("closed") || state.containsKey("failed")) return true;
        active();
        return !originallyInitialized && requested.dimension().equals("minecraft:overworld")
                && earlyDomain.contains(requested);
    }

    /** 出生点探测范围外的区块最多等待指定时长，超时只放行当前区块。 */
    private static final long PRE_RECIPE_TIMEOUT_SECONDS =
            Math.max(5L, Long.getLong("greatwall.beforeRecipe.timeoutSeconds", 90L));
    private final java.util.concurrent.ScheduledExecutorService recipeTimeoutTimer;
    private final java.util.concurrent.atomic.AtomicLong preRecipeTimeouts = new java.util.concurrent.atomic.AtomicLong();

    /** 先完成建档授权，再决定是否等待配方，避免原版出生点探测与选址互相等待。 */
    public CompletableFuture<Void> beforeRecipe(ChunkKey requested) {
        if (!requested.dimension().equals("minecraft:overworld")) return CompletableFuture.completedFuture(null);
        if (state.containsKey("closed") || state.containsKey("failed")) {
            return CompletableFuture.completedFuture(null);
        }
        return authorized.thenCompose(value -> {
            active();
            if (mayPassBeforeRecipe(requested)) return CompletableFuture.completedFuture(null);
            var gate = new CompletableFuture<Void>();
            // 每个区块单独结束等待，超时不取消共享配方。
            ready.whenComplete((recipe, error) -> {
                if (error != null) gate.completeExceptionally(error); else gate.complete(null);
            });
            try {
                recipeTimeoutTimer.schedule(() -> {
                    if (gate.complete(null)) {
                        long total = preRecipeTimeouts.incrementAndGet();
                        // 只在超时累计到 2 的整数次幂时记录日志。
                        if (total == 1L || (total & (total - 1L)) == 0L) {
                            GreatWallMod.LOGGER.warn("[GreatWall:S1C] PRE_RECIPE_TIMEOUT no={} budget={}s "
                                            + "chunk={},{} — releasing the chunk unprotected; the wall will be "
                                            + "absent there rather than stalling world generation",
                                    total, PRE_RECIPE_TIMEOUT_SECONDS, requested.x(), requested.z());
                        }
                    }
                }, PRE_RECIPE_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.RejectedExecutionException stopping) {
                // 关闭中的计时器不再接收任务，由配方的终态结束等待。
                return ready.thenApply(recipe -> (Void) null);
            }
            return gate;
        }).copy();
    }

    /** 因超时提前放行的区块数。 */
    public long preRecipeTimeoutCount() { return preRecipeTimeouts.get(); }

    public void spawnChosen(ServerLevel level, Point3i chosen) {
        owner(); active();
        if (!level.dimension().location().toString().equals("minecraft:overworld")) return;
        spawnChosen(chosen);
    }

    void spawnChosen(Point3i chosen) {
        owner(); active();
        if (spawn.putIfAbsent("chosen", Objects.requireNonNull(chosen)) != null) {
            throw new IllegalStateException("initial spawn may only be recorded once");
        }
        state.put("spawn-chosen", true);
        requestStart();
    }

    /** 在服务端准备世界时冻结原版注册表和跨模组输入。 */
    public void prepareLevelsEntered(ServerLevel level) {
        try { prepareLevelsEntered(level, ProductionInputs.freeze(level, configuration().join().templateVersion()).bootstrap()); }
        catch (IOException error) { throw new WallFailure(FailureCode.IO_FAILED, "production input freeze failed", error); }
    }

    public void prepareLevelsEntered(ServerLevel level, Frozen inputs) {
        owner();
        if (server != level.getServer() || !level.dimension().location().toString().equals("minecraft:overworld")) {
            throw new IllegalArgumentException("bootstrap belongs to another overworld");
        }
        prepareFrozen(inputs);
    }

    void prepareFrozen(Frozen inputs) {
        owner(); active();
        if (frozen.putIfAbsent("inputs", Objects.requireNonNull(inputs)) != null) {
            throw new IllegalStateException("prepareLevels inputs already frozen");
        }
        requestStart();
    }

    public CompletableFuture<WorldRecipe> ready() { return ready.copy(); }
    /** 先等凭证校验，再用本世界的模板版本冻结资源。 */
    public CompletableFuture<GenerationConfig> configuration() { return authorized.thenApply(WorldRecipeSelection::config); }
    public CompletableFuture<Void> drain() { return drained.copy(); }
    public Map<String, RootSearch.Progress> progress() { return Map.copyOf(progress); }
    public Map<String, List<RootSearch.Audit>> rootAudit() { return Map.copyOf(rootAudit); }
    public List<ChunkKey> earlyChunks() { return earlyDomain.snapshot(); }
    public Map<String, Boolean> diagnostics() { return Map.copyOf(state); }

    /** 规划器接手选址阶段创建的采样通道，关闭责任随之转移。 */
    public PlannerScheduler transferToPlanner(SegmentCacheStore cache, Executor plannerIo) {
        active();
        var recipe = recipes.get("ready");
        if (recipe == null) throw new IllegalStateException("durable recipe is not ready");
        transferred.compute("planner", (key, previous) -> {
            active();
            if (previous != null) throw new IllegalStateException("bootstrap lanes already transferred");
            return new PlannerScheduler(recipe, laneSnapshot.get("lanes"), cache, plannerIo, settings);
        });
        if (state.containsKey("closed")) transferred.get("planner").close();
        return transferred.get("planner");
    }

    private void requestStart() {
        if (state.containsKey("closed") || state.containsKey("failed")) return;
        try {
            rootPump.execute(() -> authorized.whenCompleteAsync((authorization, error) -> {
                if (state.containsKey("closed") || state.containsKey("failed")) return;
                if (error != null) { fail(error); return; }
                var inputs = frozen.get("inputs");
                if (inputs == null || authorization.saved().isEmpty() && !spawn.containsKey("chosen")) return;
                if (state.putIfAbsent("root-started", true) != null) return;
                // 规划段数尚未确定时先显示选址进度。
                local.plaincraft.greatwall.lifecycle.PrewarmProgress.beginRootSearch(
                        local.plaincraft.greatwall.terrain.LanePolicy.resolve().startupLaneCount());
                try {
                    var lanes = laneSnapshot.compute("lanes", (key, previous) -> {
                        active();
                        if (previous != null) throw new IllegalStateException("bootstrap lane group already created");
                        // 此处仅分配通道，实际地形采样器由各自的专用线程创建。
                        int count = local.plaincraft.greatwall.terrain.LanePolicy.resolve().startupLaneCount();
                        var built = new java.util.ArrayList<OracleLane>(count);
                        for (int index = 0; index < count; index++) {
                            built.add(new OracleLane(authorization.creation().instance(), index,
                                    inputs.terrainHash(), inputs.factory()));
                        }
                        return List.copyOf(built);
                    });
                    active();
                    if (authorization.saved().isPresent()) {
                        var recipe = authorization.saved().get();
                        validateSaved(recipe, inputs, authorization.config());
                        publish(recipe);
                    } else {
                        if(server!=null&&inputs.structures()==null)throw new IllegalStateException("native bootstrap requires a structure screen");
                        // 已有创建凭证但配方尚未落盘。原版重开会跳过探测，仅补选址保护，仍需等待配方。
                        if (originallyInitialized) earlyDomain.recover(spawn.get("chosen"));
                        // 若上次在选轴后、配方写入前中断，可直接复用已核对的主轴。
                        var cachedAxis = readCachedAxis(authorization.config(), inputs);
                        if (cachedAxis.isPresent()) {
                            rootCacheHits.incrementAndGet();
                            var cachedSelection = new RootSearch.Selection(
                                    RootSearchCache.axisOf(cachedAxis.get()),
                                    cachedAxis.get().radiusIndex(), cachedAxis.get().angleIndex(),
                                    cachedAxis.get().axisIndex(), 0L, 0, 0L, 0L);
                            GreatWallMod.LOGGER.info("[GreatWall:S1C] ROOT_CACHE_HIT axis={} radiusIndex={} "
                                            + "angleIndex={} axisIndex={}",
                                    cachedSelection.axis(), cachedSelection.radiusIndex(),
                                    cachedSelection.angleIndex(), cachedSelection.axisIndex());
                            publishRecipeFor(cachedSelection, authorization, inputs);
                        } else {
                            var search = new RootSearch(spawn.get("chosen"), inputs.bounds(), earlyDomain.snapshot(),
                                    inputs.foundation(), inputs.structures() != null, inputs.sanctuaryAvoidance(),
                                    local.plaincraft.greatwall.model.WallRecipeRules.landFirst(authorization.config()),
                                    rootWindow, inputs.riverWater(), parameters().obstacleMarginBlocks());
                            rootSearchStartedAt = System.nanoTime();
                            advance(search, lanes.getFirst(), authorization, inputs);
                        }
                    }
                } catch (Throwable failure) { fail(failure); }
            }, rootPump));
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            if (!state.containsKey("closed")) fail(stopped);
        }
    }

    /** 空闲通道只预取地形列。候选顺序和主轴选择始终由首个通道决定，缺列时由它补采。 */
    private void schedulePrefetch(RootSearch search, OracleLane primary) {
        List<OracleLane> lanes;
        try {
            lanes = laneSnapshot.get("lanes");
        } catch (RuntimeException unavailable) {
            return;
        }
        if (lanes == null || lanes.size() < 2) return;
        List<RootSearch.ColumnKey> pending;
        try {
            // 粗采与地基复核都能提前枚举待采坐标。
            pending = search.pendingCoarseReads();
            if (pending.isEmpty()) pending = search.pendingFootprintReads();
        } catch (RuntimeException notOwnerOrWrongPhase) {
            return;
        }
        if (pending.isEmpty()) return;
        // 每个空闲通道一次只分一片，候选被淘汰后少做无用采样。
        int idleLanes = Math.max(1, lanes.size() - 1);
        int perLane = Math.max(4, (pending.size() + idleLanes - 1) / idleLanes);
        int cursor = 0;
        for (var lane : lanes) {
            if (lane == primary) continue;
            if (cursor >= pending.size()) break;
            int end = Math.min(pending.size(), cursor + perLane);
            var slice = List.copyOf(pending.subList(cursor, end));
            cursor = end;
            // 下一轮会重新枚举待采坐标，先登记占用以免多条通道重复采样。
            var mine = new java.util.ArrayList<RootSearch.ColumnKey>(slice.size());
            for (var key : slice) {
                if (search.claimPrefetch(key)) mine.add(key);
            }
            if (mine.isEmpty()) continue;
            try {
                var accepted = lane.submit(oracle -> {
                    try {
                        for (var key : mine) {
                            if (state.containsKey("closed") || state.containsKey("failed")) break;
                            search.prefetch(key, oracle);
                        }
                    } finally {
                        // 提前结束时归还尚未处理的坐标。
                        search.releasePrefetch(mine);
                    }
                    return null;
                });
                if (accepted != null) {
                    accepted.whenComplete((ignored, failure) -> {
                        if (failure == null) return;
                        // 通道饱和时也可能通过异步结果报告拒绝。
                        prefetchLaneRefusals.incrementAndGet();
                        search.releasePrefetch(mine);
                    });
                }
            } catch (RuntimeException laneRefused) {
                prefetchLaneRefusals.incrementAndGet();
                search.releasePrefetch(mine);
            }
        }
        prefetchBatches.incrementAndGet();
        prefetchLastSize = pending.size();
    }

    /** 仅计入确有预取候选的批次。 */
    private final java.util.concurrent.atomic.AtomicLong prefetchBatches = new java.util.concurrent.atomic.AtomicLong();
    /** 所有选址推进轮次，包含无需预取的轮次。 */
    private final java.util.concurrent.atomic.AtomicLong roundTrips = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong sumSchedulePrefetchNanos = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong sumSubmitToStartNanos = new java.util.concurrent.atomic.AtomicLong();
    /** 同一次提交可以连续处理多批，减少采样线程和选址调度线程之间的切换。 */
    private static final int BATCHES_PER_SUBMIT = Math.max(1, Math.min(64,
            Integer.getInteger("greatwall.batchesPerSubmit", 8)));
    /** 每次追加批次前检查时间预算，单个批次由采样通道自行完成。 */
    private static final long LANE_BUDGET_NANOS = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
            Math.max(100L, Long.getLong("greatwall.laneBudgetMillis", 2_000L)));
    /** 从采样任务结束到选址线程开始处理结果的排队时间。 */
    private final java.util.concurrent.atomic.AtomicLong sumPumpHopNanos = new java.util.concurrent.atomic.AtomicLong();
    /** 处理结果本身的耗时。 */
    private final java.util.concurrent.atomic.AtomicLong sumCallbackNanos = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong prefetchLaneRefusals = new java.util.concurrent.atomic.AtomicLong();
    private volatile int prefetchLastSize;
    private final java.util.concurrent.atomic.AtomicLong rootCacheHits = new java.util.concurrent.atomic.AtomicLong();
    // 阶段变化时立即打印，其余按候选进度限频。
    private final java.util.concurrent.atomic.AtomicLong lastLoggedCandidate = new java.util.concurrent.atomic.AtomicLong(-1L);
    private volatile int lastLoggedPhase = -1;

    /** 离线夹具或无法读取世界目录时，直接执行选址。 */
    private java.nio.file.Path worldDirectory() {
        if (server == null) return null;
        try {
            return server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    public Map<String, Long> rootCacheDiagnostics() {
        return Map.of("root-cache-hits", rootCacheHits.get());
    }

    public Map<String, Long> prefetchDiagnostics() {
        return Map.of("prefetch-batches", prefetchBatches.get(),
                "prefetch-lane-refusals", prefetchLaneRefusals.get(),
                "prefetch-last-size", (long) prefetchLastSize);
    }

    /** 依次核对候选与原版结构的冲突，当前批次全部受阻时再核对下一批。 */
    private CompletableFuture<Void> screenThenVote(RootSearch search, OracleLane lane,
            Frozen inputs, List<RootStructureScreen.Candidate> candidates) {
        CompletableFuture<List<RootStructureScreen.Vote>> inspected = candidates.isEmpty()
                ? CompletableFuture.completedFuture(List.of()) : inputs.structures().inspect(candidates);
        return inspected.thenCompose(votes -> submitVotesWithRetry(search, lane, votes))
                .thenCompose(result -> {
                    if (result.failure() != null) return CompletableFuture.failedFuture(result.failure());
                    if (result.next().isEmpty()) return CompletableFuture.completedFuture(null);
                    GreatWallMod.LOGGER.info("[GreatWall:S1C] ROOT_SCREEN_NEXT_BATCH 首批受保护，继续检查 {} 个候选", result.next().size());
                    return screenThenVote(search, lane, inputs, result.next());
                });
    }

    private record VoteResult(List<RootStructureScreen.Candidate> next, WallFailure failure) {}

    private CompletableFuture<VoteResult> submitVotesWithRetry(RootSearch search, OracleLane lane,
            List<RootStructureScreen.Vote> votes) {
        try {
            return lane.submit(oracle -> {
                active();
                try {
                    search.acceptStructureVotes(votes);
                } catch (WallFailure blocked) {
                    // 正常拒绝不能让采样线程永久报故障；候选列表和游标也只允许由所属线程读取。
                    if (blocked.code() != local.plaincraft.greatwall.model.WallTypes.FailureCode.ROOT_NOT_FOUND) throw blocked;
                    return search.screenNextStructureBatch()
                            ? new VoteResult(search.pendingStructureCandidates(), null)
                            : new VoteResult(List.of(), blocked);
                }
                progress.put("root", search.progress());
                rootAudit.put("root", search.audit());
                return new VoteResult(List.of(), null);
            });
        } catch (RuntimeException rejected) {
            if (state.containsKey("closed") || state.containsKey("failed")) {
                return CompletableFuture.failedFuture(new java.util.concurrent.CancellationException("bootstrap closed"));
            }
            var retry = new CompletableFuture<VoteResult>();
            rootPump.schedule(() -> submitVotesWithRetry(search, lane, votes)
                    .whenComplete((result, error) -> {
                        if (error != null) retry.completeExceptionally(error);
                        else retry.complete(result);
                    }), 50, java.util.concurrent.TimeUnit.MILLISECONDS);
            return retry;
        }
    }

    private void advance(RootSearch search, OracleLane lane, WorldRecipeSelection selection, Frozen inputs) {
        active();
        roundTrips.incrementAndGet();
        // 先分派预取，再交给首个通道继续选址。
        long scheduleStarted = System.nanoTime();
        try {
            schedulePrefetch(search, lane);
        } finally {
            sumSchedulePrefetchNanos.addAndGet(System.nanoTime() - scheduleStarted);
        }
        final CompletableFuture<RootBatch> submitted;
        final long submittedAt = System.nanoTime();
        // 由采样任务在退出前填写，回调据此计算排队时长。
        final long[] laneDoneAt = {0L};
        try {
            submitted = lane.submit(oracle -> {
                sumSubmitToStartNanos.addAndGet(System.nanoTime() - submittedAt);
                try {
                    var status = search.advance(oracle, 256);
                    // 一旦需要结构核对就交回调度线程，待投票完成后再继续采样。
                    if (BATCHES_PER_SUBMIT > 1) {
                        int batches = 1;
                        long laneDeadline = System.nanoTime() + LANE_BUDGET_NANOS;
                        while (status == WorkState.MORE && !search.needsStructureScreen()
                                && batches < BATCHES_PER_SUBMIT
                                && System.nanoTime() < laneDeadline) {
                            status = search.advance(oracle, 256);
                            batches++;
                        }
                    }
                    return new RootBatch(status == WorkState.DONE ? Optional.of(search.finish()) : Optional.empty(), search.progress(),
                            search.needsStructureScreen()?search.pendingStructureCandidates():List.of());
                } finally {
                    progress.put("root", search.progress());
                    rootAudit.put("root", search.audit());
                    laneDoneAt[0] = System.nanoTime();
                }
            });
        } catch (RuntimeException rejected) {
            // 本次提交被拒时还没有后续回调，需由调度线程重新排队。
            if (state.containsKey("closed") || state.containsKey("failed")) return;
            rootPump.execute(() -> advance(search, lane, selection, inputs));
            return;
        }
        submitted.whenCompleteAsync((batch, error) -> {
            final long callbackEntered = System.nanoTime();
            if (laneDoneAt[0] != 0L) sumPumpHopNanos.addAndGet(callbackEntered - laneDoneAt[0]);
            if (state.containsKey("closed") || state.containsKey("failed")) {
                GreatWallMod.LOGGER.warn("[GreatWall:DIAG] advance.whenComplete ALREADY_CLOSED thread={} state={}",
                    Thread.currentThread().getName(), Map.copyOf(state));
                return;
            }
            if (error != null) {
                GreatWallMod.LOGGER.error("[GreatWall:DIAG] advance.whenComplete ERROR thread={}",
                    Thread.currentThread().getName(), error);
                fail(error);
                return;
            }
            // 异步回调抛出的异常必须传给配方等待者。
            try {
            progress.put("root", batch.progress());
            var now = batch.progress();
            // 主进度和详情使用同一批次的单位；粗采按已判网格，复核按占地和轴向。
            PrewarmProgress.setRootDisplay(now.phase(), now.workDone(), now.workTotal());
            long lastCandidate = lastLoggedCandidate.get();
            boolean newPhase = now.phase() != lastLoggedPhase;
            if (newPhase || now.candidate() - lastCandidate >= 25) {
                lastLoggedCandidate.set(now.candidate());
                lastLoggedPhase = now.phase();
                GreatWallMod.LOGGER.info("[GreatWall:S1C] ROOT_SEARCH phase={} candidate={} shortlisted={} "
                                + "footprintColumn={} axis={} columns={}",
                        now.phase(), now.candidate(), now.shortlisted(),
                        now.footprintColumn(), now.axisIndex(), now.columns());
            }
            if(!batch.screen().isEmpty()){
                state.put("structure-screen-entered",true);
                GreatWallMod.LOGGER.info("[GreatWall:DIAG] advance STRUCTURE_SCREEN thread={} screenSize={}",
                    Thread.currentThread().getName(), batch.screen().size());
                try {
                    screenThenVote(search, lane, inputs, batch.screen())
                            .whenCompleteAsync((ignored,failure)->{
                        if(state.containsKey("closed")||state.containsKey("failed"))return;
                        if(failure!=null){fail(failure);return;}
                        state.put("structure-screen-complete",true);advance(search,lane,selection,inputs);
                    },rootPump);
                }catch(Throwable failure){fail(failure);}
                return;
            }
            if (batch.selected().isEmpty()) {
                // 当前批次没有选定主轴，继续驱动下一轮。
                try {
                    advance(search, lane, selection, inputs);
                } catch (RuntimeException failure) {
                    if (state.containsKey("closed") || state.containsKey("failed")) return;
                    rootPump.execute(() -> advance(search, lane, selection, inputs));
                }
                return;
            }
            var root = batch.selected().get();
            GreatWallMod.LOGGER.info("[GreatWall:DIAG] advance SELECTED thread={} axis={}",
                Thread.currentThread().getName(), root.axis());
            logRootSearchDone(search, batch.progress());
            writeCachedAxis(selection.config(), inputs, root);
            publishRecipeFor(root, selection, inputs);
            } catch (Throwable continuationFailure) {
                GreatWallMod.LOGGER.error("[PGW-ROOT-CONTINUATION] root continuation failed, "
                        + "recipe will not publish thread={} state={}",
                        Thread.currentThread().getName(), Map.copyOf(state), continuationFailure);
                try {
                    fail(continuationFailure);
                } catch (Throwable reportingFailed) {
                    GreatWallMod.LOGGER.error("[PGW-ROOT-CONTINUATION] reporting the continuation "
                            + "failure failed too", reportingFailed);
                }
            } finally {
                sumCallbackNanos.addAndGet(System.nanoTime() - callbackEntered);
            }
        }, rootPump);
    }

    private volatile long rootSearchStartedAt;

    /** 汇总实际取样来源，以及提交、执行和回调耗时。 */
    private void logRootSearchDone(RootSearch search, RootSearch.Progress progress) {
        long elapsedNanos = rootSearchStartedAt == 0L ? 0L : System.nanoTime() - rootSearchStartedAt;
        double elapsedMs = Math.max(1.0D, elapsedNanos / 1_000_000.0D);
        // 只统计实际用到的预取列，排除淘汰候选时丢弃的结果。
        long hitsNow = search.prefetchHitCount();
        long inlineNow = search.inlineSampleCount();
        double offThreadPct = hitsNow + inlineNow == 0 ? 0.0
                : 100.0 * hitsNow / (hitsNow + inlineNow);
        GreatWallMod.LOGGER.info("[GreatWall:S1C] ROOT_SEARCH_DONE columns={} phase={} over40msBatches={} "
                        + "maxBatchMs={} elapsedMs={} prefetchOffThreadPct={} prefetchHits={} inlineSamples={} "
                        + "prefetchWaits={} discardedPrefetched={} distinctColumns={} columnReads={} "
                        + "roundTrips={} scheduleMs={} submitToStartMs={} batchMs={} "
                        + "pumpHopMs={} callbackMs={} {}",
                progress.columns(), progress.phase(), progress.over40msBatches(),
                Math.round(progress.maxBatchNanos() / 1_000_000.0D), Math.round(elapsedMs),
                String.format(java.util.Locale.ROOT, "%.1f", offThreadPct),
                hitsNow, inlineNow, search.prefetchWaitCount(), search.discardedPrefetchedCount(),
                search.distinctColumns(), search.columnReads(),
                roundTrips.get(),
                Math.round(sumSchedulePrefetchNanos.get() / 1_000_000.0D),
                Math.round(sumSubmitToStartNanos.get() / 1_000_000.0D),
                Math.round(search.batchNanosTotal() / 1_000_000.0D),
                Math.round(sumPumpHopNanos.get() / 1_000_000.0D),
                Math.round(sumCallbackNanos.get() / 1_000_000.0D),
                new java.util.TreeMap<>(prefetchDiagnostics()));
    }

    /** 实时选址与缓存复用共用同一套配方摘要，写盘成功后才通知规划器。 */
    private void publishRecipeFor(RootSearch.Selection selection, WorldRecipeSelection authorization, Frozen inputs) {
        GreatWallMod.LOGGER.info("[GreatWall:DIAG] publishRecipeFor ENTER thread={} state={}", Thread.currentThread().getName(), Map.copyOf(state));
        var instance = authorization.creation().instance();
        // 选址仍围绕出生点做，存进配方的轴首向反方向退半长。
        var axis = local.plaincraft.greatwall.model.WallRecipeRules.centerFiniteAxis(selection.axis(),
                rootWindow.wallLength(),
                authorization.config().templateVersion());
        var provisional = new WorldRecipe(instance, "0".repeat(64), seed, "minecraft:overworld",
                spawn.get("chosen"), axis, inputs.bounds(), authorization.config(), inputs.terrainHash(),
                inputs.paletteHash(), inputs.templatesHash(), "0".repeat(64));
        String hash = DeterministicHash.sha256(CanonicalCodec.recipe(provisional));
        var recipe = new WorldRecipe(instance, hash, seed, provisional.dimension(), provisional.frozenSpawn(),
                provisional.axis(), provisional.bounds(), provisional.config(), inputs.terrainHash(),
                inputs.paletteHash(), inputs.templatesHash(), hash);
        GreatWallMod.LOGGER.info("[GreatWall:DIAG] publishRecipeFor BEFORE_IO thread={}", Thread.currentThread().getName());
        CompletableFuture<WorldRecipe> ioFuture;
        try {
            ioFuture = io(() -> { active(); manifest.freeze(recipe); return recipe; });
            GreatWallMod.LOGGER.info("[GreatWall:DIAG] publishRecipeFor AFTER_IO thread={}", Thread.currentThread().getName());
        } catch (Throwable ioError) {
            GreatWallMod.LOGGER.error("[GreatWall:DIAG] publishRecipeFor IO_THREW thread={}", Thread.currentThread().getName(), ioError);
            throw ioError;
        }
        ioFuture.whenComplete((saved, failure) -> {
            GreatWallMod.LOGGER.info("[GreatWall:DIAG] publishRecipeFor WHENCOMPLETE thread={} failure={}", Thread.currentThread().getName(), failure != null);
            if (failure != null) {
                GreatWallMod.LOGGER.error("[GreatWall:DIAG] publishRecipeFor FAILURE_BRANCH thread={}", Thread.currentThread().getName(), failure);
                fail(failure);
            } else if (!state.containsKey("closed") && !state.containsKey("failed")) {
                GreatWallMod.LOGGER.info("[GreatWall:DIAG] publishRecipeFor SUCCESS_BRANCH thread={}", Thread.currentThread().getName());
                publish(saved);
            } else {
                GreatWallMod.LOGGER.warn("[GreatWall:DIAG] publishRecipeFor ALREADY_CLOSED thread={} state={}", Thread.currentThread().getName(), Map.copyOf(state));
            }
        });
        GreatWallMod.LOGGER.info("[GreatWall:DIAG] publishRecipeFor EXIT thread={}", Thread.currentThread().getName());
    }

    /** 缓存缺失、损坏或输入改变时重新选址。 */
    private Optional<RootSearchCache.Entry> readCachedAxis(GenerationConfig config, Frozen inputs) {
        var directory = worldDirectory();
        if (directory == null) return Optional.empty();
        var chosen = spawn.get("chosen");
        if (chosen == null) return Optional.empty();
        try {
            var identity = RootSearchCache.identityOf(seed, "minecraft:overworld", chosen,
                    inputs.terrainHash(), inputs.paletteHash(), inputs.templatesHash(),
                    rootAxisKey(config, inputs));
            var entry = RootSearchCache.read(directory, identity);
            // 已保存草案的轴仍须避让这次真实载入的出生保护与圣域；检查只是几何投影，不重扫地形。
            if (local.plaincraft.greatwall.model.WallRecipeRules.landFirst(config))
                entry = entry.filter(e -> RootEndpointSite.allowed(RootSearchCache.axisOf(e), rootWindow.wallLength(),
                        chosen, earlyDomain.snapshot(), inputs.bounds(), inputs.sanctuaryAvoidance()));
            if (entry.isPresent()) return entry;
            GreatWallMod.LOGGER.info("[GreatWall:S1C] ROOT_CACHE_MISS searching; no usable entry at {}",
                    RootSearchCache.file(directory));
            return Optional.empty();
        } catch (RuntimeException unusable) {
            return Optional.empty();
        }
    }

    private String rootAxisKey(GenerationConfig config, Frozen inputs) {
        return inputs.riverWater().rootCacheKey(ProductionRecipeVersions.rootAxisParameters(config, rootWindow));
    }

    /** 先保存选址结果，供建档中断后重开时复查。 */
    private void writeCachedAxis(GenerationConfig config, Frozen inputs, RootSearch.Selection selection) {
        var directory = worldDirectory();
        if (directory == null) return;
        var chosen = spawn.get("chosen");
        if (chosen == null) return;
        try {
            var identity = RootSearchCache.identityOf(seed, "minecraft:overworld", chosen,
                    inputs.terrainHash(), inputs.paletteHash(), inputs.templatesHash(),
                    rootAxisKey(config, inputs));
            RootSearchCache.write(directory, RootSearchCache.of(identity, selection.axis(),
                    selection.radiusIndex(), selection.angleIndex(), selection.axisIndex()));
            GreatWallMod.LOGGER.info("[GreatWall:S1C] ROOT_CACHE_STORED axis={} radiusIndex={} angleIndex={} "
                            + "axisIndex={}",
                    selection.axis(), selection.radiusIndex(), selection.angleIndex(), selection.axisIndex());
        } catch (RuntimeException unwritable) {
            // 主轴缓存写入失败只影响重开耗时，正式配方仍由清单持久化。
        }
    }

    private void validateSaved(WorldRecipe recipe, Frozen inputs, GenerationConfig current) {
        // 单独记录参数差异，便于恢复配置后重开。
        if (!recipe.config().parametersHash().equals(current.parametersHash())) {
            GreatWallMod.LOGGER.error("[GreatWall:S1C] parameter identity drifted saved={} current={}",
                    recipe.config().parametersHash(), current.parametersHash());
            throw new WallFailure(FailureCode.RECIPE_MISMATCH,
                    "generation parameters changed; create a new world");
        }
        if (recipe.seed() != seed || !recipe.bounds().equals(inputs.bounds())
                || !recipe.config().equals(current) || !recipe.terrainHash().equals(inputs.terrainHash())
                || !recipe.paletteHash().equals(inputs.paletteHash()) || !recipe.templatesHash().equals(inputs.templatesHash())) {
            throw new WallFailure(FailureCode.RECIPE_MISMATCH, "saved production recipe/settings no longer match; new world required");
        }
    }

    private void publish(WorldRecipe recipe) {
        active(); recipes.put("ready", recipe); state.put("durable-ready", true);
        ready.complete(recipe);
    }

    private void fail(Throwable error) {
        if (state.putIfAbsent("failed", true) != null) {
            GreatWallMod.LOGGER.warn("[GreatWall:DIAG] fail() ALREADY_FAILED thread={} newError={}",
                Thread.currentThread().getName(), error.toString());
            return;
        }
        GreatWallMod.LOGGER.error("[GreatWall:DIAG] fail() FIRST_FAILURE thread={} state={}",
            Thread.currentThread().getName(), Map.copyOf(state), error);
        ready.completeExceptionally(error);
        close();
    }

    private <T> CompletableFuture<T> io(IoAction<T> action) {
        GreatWallMod.LOGGER.debug("[GreatWall:DIAG] io() ENTER thread={} state={}", Thread.currentThread().getName(), Map.copyOf(state));
        try {
            active();
            GreatWallMod.LOGGER.debug("[GreatWall:DIAG] io() AFTER_ACTIVE thread={}", Thread.currentThread().getName());
        } catch (Throwable activeError) {
            GreatWallMod.LOGGER.error("[GreatWall:DIAG] io() ACTIVE_THREW thread={} state={}", Thread.currentThread().getName(), Map.copyOf(state), activeError);
            throw activeError;
        }
        var result = new CompletableFuture<T>();
        try {
            ioFlights.compute("admitted", (key, old) -> {
                active();
                var pending = old == null ? new java.util.ArrayList<CompletableFuture<?>>()
                        : new java.util.ArrayList<>(old);
                if (pending.size() >= 128) throw new WallFailure(FailureCode.CAPACITY, "bootstrap IO admission capacity");
                pending.add(result); return List.copyOf(pending);
            });
            GreatWallMod.LOGGER.debug("[GreatWall:DIAG] io() AFTER_ADMIT thread={} admitted={}", Thread.currentThread().getName(), ioFlights.get("admitted").size());
        } catch (Throwable admitError) {
            GreatWallMod.LOGGER.error("[GreatWall:DIAG] io() ADMIT_THREW thread={}", Thread.currentThread().getName(), admitError);
            throw admitError;
        }
        result.whenComplete((value, error) -> ioFlights.computeIfPresent("admitted", (key, old) ->
                old.stream().filter(future -> future != result).toList()));
        try {
            GreatWallMod.LOGGER.debug("[GreatWall:DIAG] io() BEFORE_EXECUTE thread={}", Thread.currentThread().getName());
            io.execute(() -> {
                GreatWallMod.LOGGER.debug("[GreatWall:DIAG] io() TASK_START thread={}", Thread.currentThread().getName());
                try {
                    T value = action.run();
                    GreatWallMod.LOGGER.debug("[GreatWall:DIAG] io() ACTION_SUCCESS thread={}", Thread.currentThread().getName());
                    result.complete(value);
                } catch (Throwable error) {
                    GreatWallMod.LOGGER.error("[GreatWall:DIAG] io() ACTION_THREW thread={}", Thread.currentThread().getName(), error);
                    result.completeExceptionally(error);
                }
            });
            GreatWallMod.LOGGER.debug("[GreatWall:DIAG] io() AFTER_EXECUTE thread={}", Thread.currentThread().getName());
        } catch (RuntimeException error) {
            GreatWallMod.LOGGER.error("[GreatWall:DIAG] io() EXECUTE_REJECTED thread={}", Thread.currentThread().getName(), error);
            result.completeExceptionally(error);
        }
        return result;
    }
    @FunctionalInterface private interface IoAction<T> { T run() throws IOException; }
    private void owner() {
        if (Thread.currentThread() != eventOwner || server != null && !server.isSameThread()) {
            throw new IllegalStateException("bootstrap lifecycle input belongs to server owner");
        }
    }
    private void active() {
        if (state.containsKey("closed") || state.containsKey("failed")) {
            var trace = new RuntimeException("active() check failed - stack trace");
            GreatWallMod.LOGGER.error("[GreatWall:DIAG] active() FAILED thread={} closed={} failed={} failures={}",
                Thread.currentThread().getName(), state.containsKey("closed"), state.containsKey("failed"),
                Map.copyOf(state), trace);
            throw new WallFailure(FailureCode.CLOSED, "bootstrap is closed or failed");
        }
    }

    @Override public void close() {
        if (state.putIfAbsent("closed", true) != null) return;
        ready.completeExceptionally(new WallFailure(FailureCode.CLOSED, "bootstrap closed"));
        var planner = transferred.computeIfPresent("planner", (key, value) -> { value.close(); return value; });
        rootPump.shutdown();
        // 共享配方已结束等待，计时线程可以退出。
        recipeTimeoutTimer.shutdown();
        var inputs=frozen.get("inputs");
        if(inputs!=null&&inputs.structures()!=null)inputs.structures().close();
        var captured = new java.util.concurrent.atomic.AtomicReference<List<OracleLane>>(List.of());
        laneSnapshot.computeIfPresent("lanes", (key, lanes) -> {
            captured.set(lanes);
            if (planner == null) lanes.forEach(OracleLane::close);
            return lanes;
        });
        var lanes = captured.get();
        var done = planner == null ? CompletableFuture.allOf(lanes.stream().map(OracleLane::drain).toArray(CompletableFuture[]::new))
                : planner.drain();
        var ioSnapshot = new java.util.concurrent.atomic.AtomicReference<List<CompletableFuture<?>>>(List.of());
        ioFlights.computeIfPresent("admitted", (key, pending) -> { ioSnapshot.set(pending); return pending; });
        var pendingIo = CompletableFuture.allOf(ioSnapshot.get().stream()
                .map(value -> value.handle((result, error) -> null)).toArray(CompletableFuture[]::new));
        var structures=inputs==null||inputs.structures()==null?CompletableFuture.<Void>completedFuture(null):inputs.structures().drained();
        CompletableFuture.allOf(done, pendingIo,structures).whenComplete((value, error) -> {
            if (error == null) drained.complete(null); else drained.completeExceptionally(error);
        });
    }
}
