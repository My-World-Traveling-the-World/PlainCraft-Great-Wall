package local.plaincraft.greatwall.lifecycle;

import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.compat.biome.GreatWallBiomeRuntime;
import local.plaincraft.greatwall.component.S2TemplateSet;
import local.plaincraft.greatwall.config.GreatWallConfig;
import local.plaincraft.greatwall.decay.BiomePaletteIndex;
import local.plaincraft.greatwall.decay.PaletteResolver;
import local.plaincraft.greatwall.diagnostics.CompileWindowMemory;
import local.plaincraft.greatwall.diagnostics.StageTrace;
import local.plaincraft.greatwall.gameplay.GarrisonController;
import local.plaincraft.greatwall.gameplay.SiteRuntimeIndex;
import local.plaincraft.greatwall.generation.*;
import local.plaincraft.greatwall.planning.StructureObstacleIndex.OwnedBox;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.ChunkEvidenceStore;
import local.plaincraft.greatwall.persistence.StartupProofCache;
import local.plaincraft.greatwall.persistence.HistoryJournal;
import local.plaincraft.greatwall.persistence.HistoryTypes.Recovery;
import local.plaincraft.greatwall.persistence.PreparedPlan;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.persistence.WorldManifest;
import local.plaincraft.greatwall.planning.FineHeightIndex;
import local.plaincraft.greatwall.planning.PlannerScheduler;
import local.plaincraft.greatwall.planning.PlanningChunkCompiler;
import local.plaincraft.greatwall.planning.PlanningRequest;
import local.plaincraft.greatwall.planning.RemoteSegmentPrefetch;
import local.plaincraft.greatwall.planning.RemoteConstructionWindow;
import local.plaincraft.greatwall.planning.StartupCapEvidence;
import local.plaincraft.greatwall.planning.StructureObstacleIndex;
import local.plaincraft.greatwall.planning.WindowHeightEnvelope;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import local.plaincraft.greatwall.terrain.RealizationPlanner;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.LevelResource;

/** 一次开档拥有一套生成、历史和玩法资源，拒绝重载时一并关闭。 */
final class ProductionSession implements AutoCloseable {
    private record Installed(WorldRecipe recipe, PlannerScheduler planner, ServerLevel level,
            RealizationPlanner realization, ChunkPlanCompiler compiler) {}

    private final UUID runtime = UUID.randomUUID();
    private final long progressEpoch = PrewarmProgress.epoch();
    private final MinecraftServer server;
    private final WorldServices services;
    private final Path root;
    private final StageTrace trace = new StageTrace(runtime);
    // 仅保存本世界已编译占地，禁止跨存档复用结构屏蔽范围。
    private final StructurePlacementGuard structures = new StructurePlacementGuard();
    private final VegetationGuard vegetation = new VegetationGuard(structures);
    private volatile GreatWallBiomeRuntime biomeRuntime;
    // 一次会话只绑定一套群系注册表。
    private static final long BIOME_REGISTRY_EPOCH = 1L;
    private final ConcurrentHashMap<String, Boolean> state = new ConcurrentHashMap<>();
    /** 回调与编译交接一次精采样，避免开局后还由会话持有整条路线的地形列。 */
    private final StartupSampleHandoff startupSamples = new StartupSampleHandoff();
    // 精采尚未完成时允许采样回调或启动线程重新触发编译。
    private final AtomicBoolean compileDeferred = new AtomicBoolean();
    private final ConcurrentHashMap<String, String> failures = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ServerLevel> levels = new ConcurrentHashMap<>();
    private volatile ProductionInputs frozenInputs;
    private volatile Installed installedSnapshot;
    private final CompletableFuture<WorldRecipe> installed = new CompletableFuture<>();
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private final ThreadPoolExecutor io;
    private final StartupBackgroundWork startupWork;
    private final WorldBootstrap bootstrap;
    // 日志先于玩法开始恢复。即使恢复还没回调，关闭也必须等它释放写锁。
    private HistoryJournal history;
    private volatile GameplayServices gameplay;
    // 施工发布与存档日志恢复独立完成。先发布的守卫也要保留站位朝向，等玩法就绪后再入世。
    private final Map<SpawnSlot, Float> guardDirections = new ConcurrentHashMap<>();
    // 批量规划和发布共用同一个扫描门，避免晚到的预热通知绕过避让。
    private final StartupStructureGate structureGate = new StartupStructureGate();
    private final CompletableFuture<Void> startupStructuresReady = new CompletableFuture<>();
    private RemoteStructurePreparation remoteStructures;
    private final CompileWindowMemory compileMemory = new CompileWindowMemory();
    // 部分区块发布失败后，下一次仍须重编上次抬高的前段，不能因高度已冻结而缩回本段。
    private final Map<Long, Long> remoteRetryStarts = new ConcurrentHashMap<>();
    /** 计划、保护、植被和施工入队必须作为一个发布单元完成，关闭不能插入中间。 */
    private final Object publicationLock = new Object();

    ProductionSession(MinecraftServer server, WorldServices services) {
        this.server = server;
        this.services = services;
        // 已确认共存的树木和圣域模组按实际占地避让，勿按模组名称拒绝整个世界。
        root = server.getWorldPath(LevelResource.ROOT).resolve("greatwall");
        io = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(128), task -> {
            var thread = new Thread(task, "pgw-production-io-" + runtime);
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
        startupWork = new StartupBackgroundWork(io, this::active);
        bootstrap = new WorldBootstrap(server, new WorldManifest(root.resolve("manifest")), io);
        bootstrap.ready().whenCompleteAsync(this::installRecipe, server);
    }

    private void installRecipe(WorldRecipe recipe, Throwable error) {
        if (rejected()) return;
        if (error != null) {
            fail(error);
            return;
        }
        try {
            var level = levels.get(recipe.dimension());
            if (level == null || frozenInputs == null) throw new IllegalStateException("recipe published before prepareLevels freeze");
            var planner = bootstrap.transferToPlanner(new SegmentCacheStore(root.resolve("cache"), recipe), io);
            remoteStructures = new RemoteStructurePreparation(planner.startupRange().segments(),
                    startupStructuresReady, segment -> scanRemoteStructures(level, recipe, planner, segment));
            planner.prepareStructuresWith(remoteStructures::prepare);
            installedSnapshot = new Installed(recipe, planner, level, buildRealization(level, recipe), new ChunkPlanCompiler());
            installBiomeRuntime(level, recipe);
            // 提前初始化采样通道，整批路线仍等待结构索引。
            planner.startupPump();
            startStructureScanAndPrewarm(level, recipe, planner);
            trace.record("PRODUCTION_RECIPE_INSTALLED", recipe.dimension(), 0, 0, "recipe-durable-before-generation", "none");
            openGameplay(level, recipe);
            installed.complete(recipe);
            GreatWallMod.LOGGER.info("[GreatWall] RECIPE_READY runtime={} wall={} spawn={} axis={}",
                    runtime, recipe.wallId(), recipe.frozenSpawn(), recipe.axis());
        } catch (Throwable failure) {
            fail(failure);
        }
    }

    private synchronized void openGameplay(ServerLevel level, WorldRecipe recipe) {
        active();
        var historyIo = Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, "pgw-history-io-" + runtime);
            thread.setDaemon(true);
            return thread;
        });
        history = new HistoryJournal(root, recipe.instance(), historyIo);
        history.open().thenAcceptAsync(recovery -> activateGameplay(level, recovery), server)
                .exceptionally(failure -> {
                    if (!rejected()) fail(failure);
                    return null;
                });
    }

    private synchronized void activateGameplay(ServerLevel level, Recovery recovery) {
        if (rejected()) return;
        var store = ChunkEvidenceStore.production(root.resolve("evidence"));
        var ready = GameplayServices.assemble(services, level, history, recovery.replayedBeaconCount(), store, io,
                guardDirections);
        try {
            level.getDataStorage().set("plaincraft_great_wall", ready.worldState());
            services.activateSites(level, ready.sites(), ready.ignition(), ready.garrison());
            active();
            gameplay = ready;
        } catch (RuntimeException | Error failure) {
            ready.close();
            throw failure;
        }
        trace.record("PRODUCTION_GAMEPLAY_READY", level.dimension().location().toString(), 0, 0, "history-recovered", "none");
        GreatWallMod.LOGGER.info("[GreatWall] GAMEPLAY_READY beacons={} replayedBeyondHead={} session={}",
                recovery.replayedBeaconCount(), recovery.replayedBeyondHead(), runtime);
    }

    private synchronized CompletableFuture<Void> closeGameplay() {
        var current = gameplay;
        gameplay = null;
        if (current != null) current.close();
        return history == null ? CompletableFuture.completedFuture(null) : history.closeAsync().toCompletableFuture();
    }

    UUID runtime() { return runtime; }
    WorldBootstrap bootstrap() { return bootstrap; }
    VegetationGuard vegetation() { return vegetation; }
    StructurePlacementGuard structures() { return structures; }
    GreatWallBiomeRuntime biomeRuntime() {
        return rejected() ? null : biomeRuntime;
    }

    /** 仅在数据包提供对应群系时启用长城群系涂写。 */
    private void installBiomeRuntime(ServerLevel level, WorldRecipe recipe) {
        var runtimeId = GreatWallBiomeRuntime.BIOME_ID;
        var biomeKey = net.minecraft.resources.ResourceKey.create(
                net.minecraft.core.registries.Registries.BIOME, runtimeId);
        var lookup = level.registryAccess().registryOrThrow(net.minecraft.core.registries.Registries.BIOME);
        var resolved = lookup.getHolder(biomeKey);
        if (resolved.isEmpty()) {
            state.put("biome-identity-absent", true);
            GreatWallMod.LOGGER.info("[GreatWall:biome] identity {} is not present; dedicated biome mode OFF",
                    runtimeId);
            return;
        }
        var candidate = new GreatWallBiomeRuntime(
                runtime, level.dimension().location().toString(), recipe.recipeHash(), BIOME_REGISTRY_EPOCH, server,
                frozenInputs.bootstrap().sanctuaryAvoidance());
        candidate.markPackEnabled(true);
        candidate.bindIdentity(resolved.get());
        if (WallRecipeRules.hasLandmarks(recipe.config().templateVersion()))
            candidate.bindBuildings(lookup, level.getChunkSource().getGenerator().getBiomeSource());
        biomeRuntime = candidate;
        GreatWallMod.LOGGER.info("[GreatWall:biome] identity {} bound; dedicated biome mode ON session={}",
                runtimeId, runtime);
    }
    CompletableFuture<WorldRecipe> recipeReady() { return installed.copy(); }
    PlannerScheduler planning() { return requireInstalled().planner(); }
    WorldRecipe recipe() { return requireInstalled().recipe(); }
    TreeBoundsCatalog trees() {
        if (frozenInputs == null) throw new IllegalStateException("tree catalog not frozen");
        return frozenInputs.trees();
    }
    UUID session() { return runtime; }
    GameplayServices gameplayIfReady() {
        return rejected() ? null : gameplay;
    }

    GameplayServices requireGameplay() {
        var current = gameplayIfReady();
        if (current == null) throw new WallFailure(FailureCode.CLOSED, "长城玩法服务尚未就绪或已关闭");
        return current;
    }

    SiteRuntimeIndex sitesIfReady() {
        var current = gameplayIfReady();
        return current == null ? null : current.sites();
    }

    GarrisonController garrisonIfReady() {
        var current = gameplayIfReady();
        return current == null ? null : current.garrison();
    }

    private RealizationPlanner buildRealization(ServerLevel level, WorldRecipe recipe) throws IOException {
        var catalog = PaletteResolver.load(server.getResourceManager());
        var palette = new PaletteResolver(recipe.seed(), catalog);
        var biome = new BiomePaletteIndex(BiomePaletteIndex.freeze(level.registryAccess(), catalog));
        return new RealizationPlanner(recipe, new SurfaceProbe(), biome,
                S2TemplateSet.create(recipe.seed(), palette, recipe.config().templateVersion()));
    }

    /** 普通建筑允许覆盖；在同一准备门内安装覆盖规则，再启动分段和精采。 */
    private void startStructureScanAndPrewarm(ServerLevel level, WorldRecipe recipe, PlannerScheduler planner) {
        var range = planner.startupRange();
        if (range.segments() == 0) {
            GreatWallMod.LOGGER.warn("[GreatWall:预热] 冻结边界内没有可完整规划的长城段");
            finishProgress(false);
            startupStructuresReady.completeExceptionally(new IllegalStateException("冻结边界内没有可规划段"));
            return;
        }
        long lengthBlocks = range.structureScanBlocks();
        if (range.segments() < range.configuredSegments() || range.segments() < range.requestedSegments()) {
            GreatWallMod.LOGGER.info("[GreatWall:预热] 本次开局规划 {} 段（请求 {}，总段数 {}），结构扫描 {} 格",
                    range.segments(), range.requestedSegments(), range.configuredSegments(), lengthBlocks);
        }
        PrewarmProgress.startStructureScan(recipe.axis().origin(), range.segments());
        GreatWallMod.LOGGER.info("[GreatWall:预热] WALL_ORDINARY_STRUCTURES_REPLACED 根选址及走廊允许覆盖普通建筑，无需加载结构候选");
        planner.resetRemoteStructurePrefixes().whenCompleteAsync(
                (ignored, error) -> completeStructureScan(planner, List.of(), error), server);
    }

    /** 远段沿用同一覆盖规则，缓存身份仍须在规划前核验。 */
    private CompletableFuture<Void> scanRemoteStructures(ServerLevel level, WorldRecipe recipe,
            PlannerScheduler planner, long segment) {
        active();
        return planner.verifyStructureEvidence(segment, RemoteStructurePreparation.evidence(List.of()));
    }

    private void completeStructureScan(PlannerScheduler planner, List<OwnedBox> structures, Throwable error) {
        if (rejected()) return;
        boolean installed = structureGate.complete(structures, error,
                boxes -> installStructureIndex(planner, boxes), failure -> {
                    GreatWallMod.LOGGER.error("[GreatWall:corridor] 结构扫描或索引安装失败；本次会话不发布新长城计划", failure);
                    startupStructuresReady.completeExceptionally(failure);
                    finishProgress(false);
                });
        if (installed) {
            startupStructuresReady.complete(null);
            // 缓存装入后再登记分段规划，各段有了实际占地即可启动自己的精采切片。
            PrewarmProgress.beginParallelPlanning();
            startFineSample(planner);
        }
    }

    /** 先安装索引及编译回调，再开放规划门，避免先消费到未避让的路线。 */
    private void installStructureIndex(PlannerScheduler planner, List<OwnedBox> boxes) {
        updateStructureIndex(planner, boxes);
        // 启动等待会推进服务端队列，此时尚未进入首个游戏刻。
        planner.onBulkReady(() -> server.execute(this::compileAtStartup));
    }

    private void updateStructureIndex(PlannerScheduler planner, List<OwnedBox> boxes) {
        planner.setObstacles(StructureObstacleIndex.empty(StructureObstacleIndex.ENDPOINT_MARGIN));
        // 墙体、城楼和烽火台统一覆盖普通建筑，禁止再由选线或楼址抑制提前否决。
    }

    /** 注册本会话唯一的精采任务；扫描命中缓存也要注册，具体切片等各自路径和占地就绪。 */
    private void startFineSample(PlannerScheduler planner) {
        if (!startupSamples.begin()) return;
        try {
            // 读缓存也走结案路径；身份由配方、地形和维度共同约束，避免复用另一世界的证据。
            var frozen = recipe();
            startupWork.submit(() -> FineSampleCache.load(
                    root.resolve("samples").resolve("fine-columns.bin"),
                    frozen.recipeHash() + '|' + frozen.terrainHash() + '|' + frozen.dimension()))
                    .thenCompose(cache -> {
                        synchronized (publicationLock) {
                            active();
                            planner.setFineSampleCache(cache);
                            state.put("startup-cache-ready", true);
                            startBulkPrewarm(planner, "sample-cache-installed");
                            return planner.requireFineSamples(Priority.PLAYER_PREFETCH);
                        }
                    })
                    .whenComplete((fineIndex, sampleError) -> onFineSampleSettled(fineIndex, sampleError));
        } catch (Throwable couldNotStart) {
            onFineSampleSettled(null, couldNotStart);
        }
    }

    /** 采样结案后重试延迟的编译。 */
    private void onFineSampleSettled(FineHeightIndex fineIndex, Throwable sampleError) {
        // 关闭后不收回结果，也不为已退出的会话重新排入编译任务。
        if (!startupSamples.complete(sampleError == null ? fineIndex : null)) return;
        try {
            if (sampleError != null) {
                GreatWallMod.LOGGER.warn("[GreatWall:corridor] 精采样失败，无法编译长城施工计划",
                        sampleError);
            } else if (fineIndex != null) {
                // 采样与分段规划并行，各自更新自己的计数。
                PrewarmProgress.setSubProgress(PrewarmProgress.Stage.FINE_SAMPLE, fineIndex.size(), fineIndex.size());
                logFineCoverage(fineIndex);
            }
        } catch (Throwable publishFailure) {
            GreatWallMod.LOGGER.error("[GreatWall:corridor] publishing the fine sample failed; "
                    + "the wall will not compile", publishFailure);
        } finally {
            triggerDeferredCompile();
        }
    }

    /** 借现有采样列统计覆盖范围，排查构件缺列。 */
    private static void logFineCoverage(FineHeightIndex index) {
        if (index.size() == 0) return;
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        for (var column : index.columns()) {
            minX = Math.min(minX, column.x());
            maxX = Math.max(maxX, column.x());
            minZ = Math.min(minZ, column.z());
            maxZ = Math.max(maxZ, column.z());
        }
        GreatWallMod.LOGGER.info("[GreatWall:diag] FINE_COVERAGE distinct={} raw={} x=[{},{}] z=[{},{}]",
                index.size(), index.orderedColumns().size(), minX, maxX, minZ, maxZ);
    }

    /** 只在真正领到精采结果时清除等待标记，避免主线程漏掉重试。 */
    private void triggerDeferredCompile() {
        if (!compileDeferred.get() || rejected()) return;
        try {
            server.execute(this::compileAtStartup);
        } catch (Throwable cannotQueue) {
            GreatWallMod.LOGGER.error("[GreatWall:S1C] PLANNING_COMPILE_NOT_QUEUED after the fine sample; "
                    + "releasing the startup stage", cannotQueue);
            finishProgress(false);
        }
    }

    /** 启动轮询只在状态变化时记录一次，并限制连续变化的日志频率。 */
    public void logCompileRetryProbe() {
        boolean predicate = compileRetryPending();
        boolean deferred = compileDeferred.get();
        boolean settled = startupSamples.settled();
        boolean started = state.containsKey("compile-started");
        int signature = (predicate ? 1 : 0) | (deferred ? 2 : 0) | (settled ? 4 : 0) | (started ? 8 : 0);
        if (signature == lastCompileRetryProbeSignature) return;
        long now = System.nanoTime();
        if (lastCompileRetryProbeSignature != -1
                && now - lastCompileRetryProbeNanos < COMPILE_RETRY_PROBE_FLOOR_NANOS) {
            return;
        }
        lastCompileRetryProbeSignature = signature;
        lastCompileRetryProbeNanos = now;
        GreatWallMod.LOGGER.info("[PGW-COMPILE-RETRY] enter predicate={} compileDeferred={} "
                        + "fineSampleSettled={} started={} thread={}",
                predicate, deferred, settled, started, Thread.currentThread().getName());
    }
    private static final long COMPILE_RETRY_PROBE_FLOOR_NANOS = 2_000_000_000L;
    private volatile int lastCompileRetryProbeSignature = -1;
    private volatile long lastCompileRetryProbeNanos;

    /** 等待中的主线程可直接领取已完成的采样，免去再等一轮队列。 */
    public boolean compileRetryPending() {
        return compileDeferred.get() && startupSamples.settled()
                && !state.containsKey("compile-started") && !rejected();
    }

    /** 只允许走廊障碍已安装的会话开始预热。 */
    private void startBulkPrewarm(PlannerScheduler planner, String reason) {
        if (!structureGate.ready() || !state.containsKey("startup-cache-ready") || rejected()) return;
        try {
            planner.afterRoadBulk();
        } catch (Throwable failure) {
            GreatWallMod.LOGGER.error("[GreatWall:S1C] PREWARM_START_FAILED reason={} cause={}; "
                    + "the startup stage continues without waiting for it", reason, failure.toString(), failure);
            finishProgress(false);
        }
    }

    void openDimension(ServerLevel level) { levels.put(level.dimension().location().toString(), level); }
    void warming() {
        if (!server.isSameThread()) throw new IllegalStateException("prepareLevels must run on server owner");
        if (rejected()) return;
        var level = levels.get("minecraft:overworld");
        if (level == null) throw new IllegalStateException("overworld LOAD has not been recorded");
        try {
            var frozen = bootstrap.freezeInputs(level);
            frozenInputs = frozen;
            WholeStructureRemoval.configure(level, frozen.bootstrap().sanctuaryAvoidance());
            if (server.getWorldData().overworldData().isInitialized() && !bootstrap.diagnostics().containsKey("spawn-chosen")) {
                // 中断重开时原版不再回调初始出生点。已保存的配方使用自己的出生点。
                var pos = level.getSharedSpawnPos();
                bootstrap.spawnChosen(level, new Point3i(pos.getX(), pos.getY(), pos.getZ()));
            }
            bootstrap.prepareLevelsEntered(level, frozen.bootstrap());
            trace.record("PRODUCTION_PREPARE_LEVELS", "minecraft:overworld", 0, 0, "all-LOAD-complete", "none");
        } catch (Throwable error) {
            // 授权任务可能在等待结果时才报告建档凭证不符，两条回调采用同一失败分类。
            fail(error);
            if (survivableReason(error) == null) throw new IllegalStateException("Production input freeze failed", error);
        }
    }
    void started() { state.put("server-started", true); }

    /** 记录原版准备世界结束。结构扫描完成前到达的通知不能提前开始规划。 */
    void afterRoadReached() {
        if (state.putIfAbsent("after-road-reached", true) != null) return;
        trace.record("PRODUCTION_AFTER_ROAD_REACHED", "minecraft:overworld", 0, 0, "prepareLevels-returned", "none");
        var snapshot = installedSnapshot;
        if (snapshot == null) return;
        startBulkPrewarm(snapshot.planner(), "startup-peer-notification");
        trace.record("PRODUCTION_AFTER_ROAD_BULK", snapshot.recipe().dimension(), 0, 0, "post-road-startup", "none");
    }

    /** 河流先就绪时由结构扫描结案接续预热。 */
    void riversPrewarmed() {
        if (rejected() || state.putIfAbsent("rivers-prewarmed", true) != null) return;
        trace.record("PRODUCTION_RIVERS_PREWARMED", "minecraft:overworld", 0, 0, "roadweaver-river-prewarm-returned", "none");
        var snapshot = installedSnapshot;
        if (snapshot == null) {
            trace.record("PRODUCTION_RIVERS_PREWARM_DEFERRED", "minecraft:overworld", 0, 0, "recipe-not-installed", "none");
            return;
        }
        startBulkPrewarm(snapshot.planner(), "startup-peer-notification");
        trace.record("PRODUCTION_RIVERS_BULK", snapshot.recipe().dimension(), 0, 0, "post-river-startup", "none");
    }
    void tick() {
        if (rejected()) return;
        var snapshot = installedSnapshot;
        if (snapshot == null) return;
        if (snapshot.planner().startupFailed()) {
            var failure = snapshot.planner().startupFailure();
            fail(failure == null ? new IllegalStateException("production prewarm failed without its cause") : failure);
            return;
        }
        if (state.containsKey("server-started") && snapshot.planner().bulkReady()) {
            activate(snapshot);
        }
        snapshot.planner().tick(new SliceBudget(4096, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(25)));
        if (server.getTickCount() % 20 == 0 && snapshot.planner().startupRange().configuredSegments() == 0
                && PrewarmProgress.isPublished()) {
            long target = -1;
            for (var player : snapshot.level().players()) {
                target = Math.max(target, RemoteSegmentPrefetch.target(snapshot.recipe().axis(),
                        player.getBlockX(), player.getBlockZ()));
            }
            snapshot.planner().prefetchThrough(target, plan -> prepareRemoteConstruction(snapshot, plan));
        }
        var current = gameplayIfReady();
        if (current == null) return;
        current.refreshState();
        current.garrison().tick();
        if (server.getTickCount() % 20 == 0) current.beacons().retryPending();
    }

    /** 启动等待与运行期游戏刻共用一次编译资格。 */
    private void activate(Installed snapshot) {
        if (!structureGate.ready()) return;
        if (state.putIfAbsent("active", true) == null) {
            trace.record("PRODUCTION_ACTIVE", snapshot.recipe().dimension(), 0, 0, "server-started-and-prewarm-ready", "none");
            GreatWallMod.LOGGER.info("[GreatWall:S1C] PRODUCTION_SUMMARY wall={} axis={} rootDegraded={} "
                            + "wallLengthBlocks={} prewarmSegments={} counts={}",
                    snapshot.recipe().wallId(), snapshot.recipe().axis(),
                    RealizationPlanner.rootDegraded(),
                    bootstrap.parameters().wallLengthBlocks(),
                    snapshot.planner().startupRange().segments(),
                    summarizeForLog(snapshot.planner().diagnostics()));
        }
        if (state.putIfAbsent("compile-started", true) != null) return;
        try {
            compilePlanningPlans(snapshot);
        } catch (Throwable error) {
            failCompile(snapshot, "prepare", error);
        }
        if (compileDeferred.get()) {
            // 尚待精采时只归还编译资格，保留已登记的重试。
            state.remove("compile-started");
        }
    }

    /** 启动等待时可先行编译已就绪的窗口。 */
    public boolean compileAtStartup() {
        if (!structureGate.ready() || rejected()) return false;
        var snapshot = installedSnapshot;
        if (snapshot == null) return false;
        if (!snapshot.planner().bulkReady()) return false;
        activate(snapshot);
        return true;
    }

    /** 归还租约并结束本次等待，关闭后的回调不再影响后续世界。 */
    private void failCompile(Installed snapshot, String phase, Throwable error) {
        if (rejected()) return;
        abortStartup();
        GreatWallMod.LOGGER.error("[GreatWall:S1C] PLANNING_COMPILE_FAILED phase={} reason={}; "
                + "the wall will not paint in this session", phase, error.toString(), error);
        try {
            snapshot.planner().releasePrewarmLeases();
        } catch (Throwable releaseFailure) {
            GreatWallMod.LOGGER.warn("[GreatWall:S1C] PLANNING_COMPILE_RELEASE_FAILED reason={}",
                    releaseFailure.toString());
        }
        finishProgress(false);
    }

    private void compilePlanningPlans(Installed snapshot) {
        // 先登记等待再读取交接状态，避免采样结案恰好落在两步之间、看不到重试请求。
        compileDeferred.set(true);
        var sample = startupSamples.claim();
        if (sample.waiting()) {
            GreatWallMod.LOGGER.info("[GreatWall:S1C] PLANNING_COMPILE_WAIT_FOR_SAMPLE");
            return;
        }
        compileDeferred.set(false);
        if (sample.state() == StartupSampleHandoff.State.CLOSED || rejected()) return;
        var index = sample.index();
        if (index == null) throw new IllegalStateException("长城精采失败，缺少编译所需地形");
        // 区块尚未开始编译，先展示全窗拼合和后续预检各自的状态。
        PrewarmProgress.setCompileStep(PrewarmProgress.CompileStep.ASSEMBLE_WINDOW);
        PrewarmProgress.setStage(PrewarmProgress.Stage.COMPILE);
        PrewarmProgress.setSubProgress(0, 0);
        var planner = snapshot.planner();
        // 批量预热在所有租约成功后才发布就绪信号，编译可直接领取原批次。
        var pinned = planner.prewarmLeases();
        GreatWallMod.LOGGER.info("[GreatWall:S1C] PLANNING_COMPILE_BEGIN pinnedPlans={} target={}",
                pinned.size(), planner.startupRange().segments());
        var plans = pinned.stream().map(lease -> lease.future().resultNow()).toList();
        publishOrFail(snapshot, snapshot.level(), plans, index);
    }

    /** 先确认整窗连续，再定高、补采和持久化。 */
    private void publishOrFail(Installed snapshot, ServerLevel level, List<SegmentPlan> plans, FineHeightIndex terrain) {
        var complete = StartupPlanWindow.complete(plans, snapshot.planner().startupRange().segments(), snapshot.recipe());
        PrewarmProgress.setCompileStep(PrewarmProgress.CompileStep.HEIGHT_ENVELOPE);
        // 主轴和地形路线已确定，楼体定高不再因相邻建筑被裁掉或拒绝。
        startupWork.submit(() -> WindowHeightEnvelope.solve(snapshot.recipe(), complete, terrain,
                StructureObstacleIndex.empty(0), this::active)).whenComplete((raised, heightError) -> {
            if (heightError != null) {
                failCompile(snapshot, "height-envelope", heightError);
                return;
            }
            try {
                active();
                PrewarmProgress.setCompileStep(PrewarmProgress.CompileStep.CAP_EVIDENCE);
                StartupCapEvidence.prepare(raised, terrain, List.of(), snapshot.realization(), snapshot.planner(),
                        this::active, value -> PrewarmProgress.ifCurrent(progressEpoch, () -> PrewarmProgress.recordCap(value)),
                        startupWork, null)
                        .whenComplete((prepared, prepareError) -> {
                            if (prepareError != null) {
                                failCompile(snapshot, "cap-evidence", prepareError);
                                return;
                            }
                            try {
                                active();
                                PrewarmProgress.setCompileStep(PrewarmProgress.CompileStep.FREEZE_PLANS);
                                // 整窗编译另起任务，避免占住精采调度线程。
                                snapshot.planner().freezeStartupPlans(raised).whenCompleteAsync((ignored, error) -> {
                                    try (prepared) {
                                        if (error != null) {
                                            failCompile(snapshot, "final-plan-write", error);
                                            return;
                                        }
                                        active();
                                        PrewarmProgress.setCompileStep(PrewarmProgress.CompileStep.PUBLISH_CHUNKS);
                                        publishPlanningWindow(snapshot, level,
                                                prepared.compiler(snapshot.compiler(), List.of(), compileMemory), raised,
                                                prepared.terrain());
                                    } catch (Throwable failure) {
                                        failCompile(snapshot, "publish", failure);
                                    }
                                }, startupWork).whenComplete((ignored, error) -> {
                                    if (error != null) prepared.close();
                                });
                            } catch (Throwable failure) {
                                prepared.close();
                                failCompile(snapshot, "final-plan-write", failure);
                            }
                        });
            } catch (Throwable failure) {
                failCompile(snapshot, "cap-evidence", failure);
            }
        });
    }

    private void publishPlanningWindow(Installed snapshot, ServerLevel level,
            PlanningChunkCompiler compiler, List<SegmentPlan> plans, FineHeightIndex terrain) {
        var cache = new StartupProofCache(root, snapshot.recipe(), plans, terrain, this::active);
        new StartupWindowPublisher(snapshot.recipe(), snapshot.planner()::releasePrewarmLeases,
                (window, progress, sink) -> compiler.compileStartup(window, snapshot.recipe().recipeHash(),
                        snapshot.recipe().dimension(), progress, sink, ProductionSession.this::active, cache),
                publicationAccess(level, cache)).publish(plans, hashes -> {
                    active();
                    cache.published(hashes);
                });
    }

    /** 启动窗与后台远段共用同一持久化、保护发布和实际补建入口。 */
    private StartupWindowPublisher.Access publicationAccess(ServerLevel level, StartupProofCache startup) {
        return new StartupWindowPublisher.Access() {
            @Override public void active() { ProductionSession.this.active(); }

            @Override public void install(PreparedPlan proof) {
                synchronized (publicationLock) {
                    active();
                    var plan = proof.plan();
                    if (!level.dimension().location().toString().equals(plan.owner().dimension())
                            || !installedSnapshot.recipe().recipeHash().equals(plan.recipeHash()))
                        throw new IllegalStateException("禁止跨世界发布长城计划");
                    java.util.function.Consumer<ChunkWritePlan> cache = persisted -> {
                        active();
                        WallWorldgenPlanCache.put(level, persisted);
                    };
                    if (startup == null) {
                        DurablePlanInstall.revise(plan, cache);
                    } else {
                        boolean revised = startup.reviseFoundation(plan);
                        if (startup.additionsOnly(plan.owner())) WallBodyBackfill.onlyAddMissing(level, plan.owner());
                        if (revised) cache.accept(plan);
                        else DurablePlanInstall.accept(proof, cache);
                    }
                }
            }

            @Override public void footprint(ChunkWritePlan plan, CorridorIndex corridor) {
                synchronized (publicationLock) {
                    active();
                    local.plaincraft.greatwall.compat.road.WallRoadGuard.publishBiomeCorridor(corridor);
                    active();
                    WallBodyBackfill.publishStartupFootprint(level, plan, structures);
                    WholeStructureRemoval.protectionPublished(level);
                    active();
                    vegetation.publishPrepared(plan.owner(), corridor);
                    active();
                    var biomes = biomeRuntime;
                    if (biomes != null && !biomes.closed()) biomes.refreshPrepared(plan, corridor, 1);
                    for (var slot : plan.metadata().spawnSlots()) {
                        var site = corridor.building(slot.site());
                        if (site == null) continue;
                        for (var post : site.posts()) if (post.slot().equals(slot))
                            guardDirections.put(slot, post.facing().toYRot());
                    }
                }
            }

            @Override public void enqueue(Map<ChunkKey, String> hashes) {
                synchronized (publicationLock) {
                    active();
                    WallBodyBackfill.enqueueCompiled(level, hashes);
                }
            }

            @Override public long leases() { return vegetation.leases(); }
            @Override public long misses() { return vegetation.misses(); }
            @Override public long suppressed() { return vegetation.suppressed(); }
        };

    }

    /** 后台精采交给正式定高、冻结和区块编译，租约直到完整发布结案才归还。 */
    private CompletableFuture<Void> prepareRemoteConstruction(Installed snapshot, SegmentPlan plan) {
        var request = new PlanningRequest<Void>();
        long segment = plan.geometry().key().index();
        String identity = snapshot.recipe().recipeHash() + '|' + snapshot.recipe().terrainHash()
                + '|' + snapshot.recipe().dimension();
        var loaded = request.track(startupWork.submit(() -> {
            request.active();
            return FineSampleCache.load(root.resolve("samples/remote/caps-" + segment + ".bin"), identity);
        }));
        var completed = loaded.thenCompose(cache ->
                request.track(RemoteConstructionWindow.prepare(snapshot.recipe(), plan,
                index -> snapshot.planner().requirePlan(index, Priority.BACKGROUND),
                candidate -> snapshot.planner().prepareRemoteSamples(candidate,
                        root.resolve("samples/remote/segment-" + candidate.geometry().key().index() + ".bin")),
                () -> { request.active(); active(); }, remoteRetryStarts.getOrDefault(segment, segment), startupWork))
                .thenCompose(window -> {
                    request.active();
                    remoteRetryStarts.merge(segment, window.firstUpdated(), Math::min);
                    return request.track(StartupCapEvidence.prepare(window.plans(), window.terrain(),
                        List.of(), snapshot.realization(), snapshot.planner(),
                        () -> { request.active(); active(); }, (done,total)->{}, startupWork, cache)
                    ).thenCompose(prepared -> request.track(snapshot.planner().freezeStartupPlans(window.plans()))
                        .thenRunAsync(() -> {
                            request.active();
                            active();
                            var compiler = prepared.compiler(snapshot.compiler(), List.of(), compileMemory);
                            RemoteWindowPublisher.publish(snapshot.recipe(), window.plans(),
                                    (plans, progress, sink) -> compiler.compileRemote(plans,
                                            snapshot.recipe().recipeHash(), snapshot.recipe().dimension(),
                                            window.firstUpdated(), planOutput -> sink.accept(PreparedPlan.streaming(planOutput)),
                                            () -> { request.active(); active(); }),
                                    publicationAccess(snapshot.level(), null));
                        }, startupWork).whenComplete((ignored, error) -> prepared.close()));
                })).thenRun(() -> remoteRetryStarts.remove(segment));
        request.finishWith(completed);
        return request;
    }

    void validateReload() {
        if (rejected()) return;
        var snapshot = installedSnapshot;
        if (snapshot == null) {
            rejectReload("重载发生在长城配方就绪之前");
            return;
        }
        try (var comparison = ProductionInputs.freeze(snapshot.level(), snapshot.recipe().config().templateVersion(),
                snapshot.recipe().terrainHash())) {
            var differences = comparison.bootstrap().differences(snapshot.recipe());
            // 只有检测变化时读取界面当前参数。施工和规划始终使用本世界的快照。
            String saved = snapshot.recipe().config().parametersHash();
            String current = GreatWallConfig.get().semantic().landFirstDigest();
            if (!saved.equals(current)) differences.add("parametersHash[saved=" + saved + ", current=" + current + "]");
            if (!differences.isEmpty()) {
                rejectReload(String.join(", ", differences));
                return;
            }
            trace.record("PRODUCTION_RECIPE_ACCEPTED", "*", 0, 0, "reload", "none");
        } catch (IOException | RuntimeException failure) {
            rejectReload("无法重新核对生成输入，原因 " + failure);
        }
    }

    private void rejectReload(String reason) {
        GreatWallMod.LOGGER.warn("[GreatWall] RECIPE_REJECTED {}，本次停止长城生成", reason);
        trace.record("PRODUCTION_RECIPE_REJECTED", "*", 0, 0, "reload", "none");
        close();
    }
    void active() {
        if (rejected()) throw new WallFailure(FailureCode.CLOSED, "production session is closed/failed");
    }
    void abortStartup() {
        // 异步预检及每个区块发布都会检查此标志，失败后不得再发布新计划。
        state.put("failed", true);
        startupSamples.close();
        var failure = new WallFailure(FailureCode.CLOSED, "长城开局已中止");
        installed.completeExceptionally(failure);
        startupStructuresReady.completeExceptionally(failure);
        if (remoteStructures != null) remoteStructures.close();
        // 中止后 tick 会直接返回，须在这里撤下启动驱动并归还选址或规划阶段的采样通道。
        bootstrap.close();
    }
    void fail(Throwable error) {
        if (state.containsKey("closed") || failures.putIfAbsent("required", error.toString()) != null) {
            GreatWallMod.LOGGER.warn("[GreatWall:DIAG] ProductionSession.fail ALREADY_FAILED thread={} newError={}",
                Thread.currentThread().getName(), error.toString());
            return;
        }
        GreatWallMod.LOGGER.error("[GreatWall:DIAG] ProductionSession.fail FIRST_FAILURE thread={} state={}",
            Thread.currentThread().getName(), Map.copyOf(state), error);
        state.put("failed", true);
        trace.record("PRODUCTION_FAILED", "*", 0, 0, "required-plan", "none");
        installed.completeExceptionally(error);
        // 选址、水文或参数不匹配时只关闭长城，其余错误交给服务器。
        var survivable = survivableReason(error);
        if (survivable != null) {
            GreatWallMod.LOGGER.error("[GreatWall:S1C] {} the wall is skipped for this session and the "
                    + "world loads without it", survivable);
        } else {
            MinecraftServer.setFatalException(new IllegalStateException("GreatWall production fixture required dependency failed", error));
        }
        close();
    }

    /** 启动入口与异步授权共用失败分类，保留底层原因。 */
    static String survivableReason(Throwable error) {
        // 业务包装不能遮住虚拟机或程序断言错误，必须继续交给原有致命异常通道。
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof Error) return null;
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            // 选轴不能使用半份河网；只关闭当前长城，不因跨模组水文异常崩掉整局。
            if (cause instanceof MacroRiverWater.Unavailable) return "RIVER_SURVEY_UNAVAILABLE " + cause.getMessage();
            if (cause instanceof WallFailure failure) {
                if (failure.code() == FailureCode.ROOT_NOT_FOUND) {
                    return "ROOT_UNAVAILABLE no ring candidate satisfies the siting contract;";
                }
                if (failure.code() == FailureCode.RECIPE_MISMATCH) {
                    return "RECIPE_REJECTED this world was generated with different semantics ("
                            + failure.getMessage() + ");";
                }
                if (failure.code() == FailureCode.BUDGET_EXHAUSTED) {
                    return "BUDGET_EXHAUSTED " + failure.getMessage();
                }
            }
        }
        return null;
    }
    void trace(String event, String dimension, int x, int z, String stage, String token) { trace.record(event, dimension, x, z, stage, token); }
    Map<String, Long> counts() { return trace.counts(); }
    boolean completedStage(String dimension, int x, int z) {
        return trace.snapshot().stream().anyMatch(event -> event.event().equals("STAGE_EXIT")
                && event.dimension().equals(dimension) && event.chunkX() == x && event.chunkZ() == z);
    }
    boolean rejected() { return state.containsKey("closed") || state.containsKey("failed"); }
    CompletableFuture<Void> drain() { return drained.copy(); }

    private void finishProgress(boolean success) {
        PrewarmProgress.ifCurrent(progressEpoch, () -> PrewarmProgress.finish(success));
    }

    /** 启动日志只列出执行、写入和异常计数。 */
    private static String summarizeForLog(Map<String, Long> counts) {
        var wanted = List.of("STAGE_ENTER", "STAGE_EXIT", "WRITE_LOCK_ACQUIRED",
                "VEGETATION_SUPPRESSED", "TRACE_TRUNCATED", "PRODUCTION_FAILED",
                "PRODUCTION_RIVERS_PREWARMED", "PRODUCTION_RIVERS_BULK");
        var parts = new java.util.ArrayList<String>(wanted.size());
        for (String name : wanted) {
            Long value = counts.get(name);
            if (value != null) parts.add(name + "=" + value);
        }
        return parts.isEmpty() ? "(none)" : String.join(" ", parts);
    }

    Map<String, Object> diagnostics() {
        var result = new TreeMap<String, Object>();
        result.put("runtime", runtime); result.put("state", Map.copyOf(state)); result.put("failures", Map.copyOf(failures));
        // 正式会话使用独立诊断标签，便于与无落块的服务端烟测夹具区分。
        result.put("productionWiring", "ON"); result.put("isolatedFixture", false);
        result.put("counts", counts()); result.put("root", bootstrap.progress()); result.put("bootstrap", bootstrap.diagnostics());
        result.put("rootAudit", bootstrap.rootAudit());
        result.put("vegetationLeases", vegetation.leases());
        result.put("compileWindowMemory", compileMemory.snapshot());
        var snapshot = installedSnapshot;
        if (snapshot != null) {
            result.put("recipe", snapshot.recipe()); result.put("planner", snapshot.planner().diagnostics());
            result.put("plannerFailures", snapshot.planner().failures());
            result.put("plannerProgress", snapshot.planner().progress());
        }
        return Map.copyOf(result);
    }
    void export(String lifecycle) {
        try {
            Files.createDirectories(root.resolve("diagnostics"));
            var json = new GsonBuilder().setPrettyPrinting().create();
            Files.writeString(root.resolve("diagnostics/session-" + lifecycle + ".json"), json.toJson(diagnostics()));
            Files.writeString(root.resolve("diagnostics/events-" + lifecycle + ".json"), json.toJson(trace.snapshot()));
        } catch (IOException failure) { throw new IllegalStateException("Cannot persist production fixture diagnostics", failure); }
    }
    @Override public void close() {
        synchronized (publicationLock) {
            if (state.putIfAbsent("closed", true) != null) return;
        }
        // 先释放未领走的样本，随后调度器关闭触发的回调就不能再交付结果。
        startupSamples.close();
        startupWork.close();
        startupStructuresReady.completeExceptionally(new WallFailure(FailureCode.CLOSED, "长城结构准备会话已关闭"));
        if (remoteStructures != null) remoteStructures.close();
        installed.completeExceptionally(new WallFailure(FailureCode.CLOSED, "production session closed"));
        finishProgress(false);
        var journalClosed = closeGameplay();
        var biome = biomeRuntime;
        var biomeClosed = biome == null ? CompletableFuture.completedFuture(null) : biome.closeAsync();
        // 撤回待施工队列和在途回读，磁盘计划保留给下次开档。
        levels.values().forEach(WallBodyBackfill::retire);
        bootstrap.close();
        if (frozenInputs != null) frozenInputs.close();
        CompletableFuture.allOf(bootstrap.drain(), journalClosed, biomeClosed, startupWork.drain()).whenComplete((ignored, error) -> {
            io.shutdown();
            if (error != null) drained.completeExceptionally(error);
            else drained.complete(null);
        });
    }
    private Installed requireInstalled() {
        active();
        var snapshot = installedSnapshot;
        if (snapshot == null) throw new IllegalStateException("production recipe is not installed");
        return snapshot;
    }
}
