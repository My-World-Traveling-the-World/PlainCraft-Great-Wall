package local.plaincraft.greatwall.lifecycle;

import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.command.DiagnosticExporter;
import local.plaincraft.greatwall.command.GreatWallCommands;
import local.plaincraft.greatwall.compat.road.NegotiatedGateService;
import local.plaincraft.greatwall.diagnostics.DebugService;
import local.plaincraft.greatwall.gameplay.BeaconLedger;
import local.plaincraft.greatwall.gameplay.GarrisonController;
import local.plaincraft.greatwall.gameplay.IgnitionService;
import local.plaincraft.greatwall.gameplay.LoadedSiteChunks;
import local.plaincraft.greatwall.gameplay.SiteRuntimeIndex;
import local.plaincraft.greatwall.gameplay.WallSpawnerGuard;
import local.plaincraft.greatwall.generation.WallStageCoordinator;
import local.plaincraft.greatwall.generation.ImportedShowcase;
import local.plaincraft.greatwall.generation.WallBodyBackfill;
import local.plaincraft.greatwall.generation.ShowcaseGate;
import local.plaincraft.greatwall.persistence.GateLedger;
import local.plaincraft.greatwall.persistence.HistoryJournal;
import local.plaincraft.greatwall.persistence.WallWorldState;
import local.plaincraft.greatwall.planning.ProbePlanner;
import local.plaincraft.greatwall.planning.PlannerScheduler;
import local.plaincraft.greatwall.generation.VegetationGuard;
import local.plaincraft.greatwall.generation.TreeBoundsCatalog;
import local.plaincraft.greatwall.generation.TerrainEngine;
import local.plaincraft.greatwall.model.PlanLease;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerWorldEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.LevelResource;

/** 每台服务端持有独立的长城会话，默认运行生产流程，显式探针模式用于验证启动时序。 */
public final class WorldServices {

    private static final ConcurrentHashMap<MinecraftServer, WorldServices> SESSIONS = new ConcurrentHashMap<>();
    /** 河流可能先于会话登记完成，保留并在登记时补发就绪信号。 */
    private static final RetainedRiverSignal<MinecraftServer> RIVERS_READY = new RetainedRiverSignal<>();
    /** 展台等待两个检测区块加载的起始时刻。 */
    private static final java.util.concurrent.ConcurrentHashMap<ServerLevel, Long> SHOWCASE_PENDING_CHECK =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final WallRiverStartupGate riverStartup = new WallRiverStartupGate();
    private final LoadedSiteChunks siteChunks = new LoadedSiteChunks();
    private final local.plaincraft.greatwall.compat.biome.BiomeRefreshQueue<LevelChunk> biomeChunks =
            new local.plaincraft.greatwall.compat.biome.BiomeRefreshQueue<>();
    private long biomeRefreshChanges, biomeRefreshFailures;
    private final ProbePlanner planner;
    private final ProductionSession production;
    private final MinecraftServer server;
    private final Path evidenceDirectory;
    private final boolean authorizedNewWorld;
    private final ConcurrentHashMap<String, WorldRecipeGuard> recipes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> failure = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ServerLevel, WallStageCoordinator> barriers = new ConcurrentHashMap<>();

    private WorldServices(MinecraftServer server) {
        this.server = server;
        authorizedNewWorld = !server.getWorldData().overworldData().isInitialized();
        evidenceDirectory = server.getWorldPath(LevelResource.ROOT).resolve("greatwall-s0");
        if (!Boolean.getBoolean("greatwall.s0.probe")) {
            planner = null;
            production = new ProductionSession(server, this);
            // 保留信号的订阅在会话入表后原子完成，不能在构造器先检查再入表而漏掉通知。
            return;
        }
        production = null;
        planner = new ProbePlanner(server.getWorldData().worldGenOptions().seed(),
                Duration.ofMillis(Long.getLong("greatwall.s0.delayMs", 1)),
                ProbePlanner.Outcome.valueOf(System.getProperty("greatwall.s0.outcome", "SUCCESS")));
        // 探针在首刻前显式推进计划。
        for (int i = 0; i < 4; i++) planner.require(new ProbePlanner.Key("minecraft:overworld", i));
        planner.monitorStop(() -> {
            if (Files.exists(FabricLoader.getInstance().getGameDir().resolve("greatwall-cancel-startup"))) {
                trace("STARTUP_CANCEL", "*", 0, 0, "bootstrap", "none");
                failBootstrap(new CancellationException("Operator canceled unresolved startup planning"));
                server.halt(false);
                return true;
            }
            return !server.isRunning();
        });
        GreatWallMod.LOGGER.info("[GreatWall:S0-02] BOOTSTRAP session={} startupPump=explicit newWorld={}",
                planner.session(), authorizedNewWorld);
    }

    public static void register() {
        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            // 河流信号在停止时清理，启动时只清长城进度，否则会抹掉早于会话注册的真实通知。
            PrewarmProgress.clear();
            // 提前登记预热请求，避免道路在首段采样前误判为已就绪。
            PrewarmProgress.request();
            WorldServices services = new WorldServices(server);
            SESSIONS.put(server, services);
            // 回调只捕获这个世界的生产会话；早到信号与注册交接由同一把锁保证。
            if (services.production != null) {
                RIVERS_READY.attach(server, services.production::riversPrewarmed);
            }
        });
        ServerWorldEvents.LOAD.register((server, level) -> {
            // 每个世界只在载入时登记施工队列。授权提前失败后不再重新挂接上次的计划。
            var services = find(server);
            if (services != null && !services.recipeRejected()) {
                var greatWallRoot = server.getWorldPath(LevelResource.ROOT).resolve("greatwall");
                WallBodyBackfill.installIfAbsent(greatWallRoot);
                WallBodyBackfill.seedFromDisk(level, greatWallRoot);
                services.openDimension(level);
            }
            // 超平坦世界展示实物模板，供玩家进场查看和修改。
            if (level.dimension() == net.minecraft.world.level.Level.OVERWORLD
                    && Boolean.parseBoolean(System.getProperty("greatwall.wonderSample", "true"))
                    && level.getChunkSource().getGenerator()
                            instanceof net.minecraft.world.level.levelgen.FlatLevelSource) {
                var spawn = level.getSharedSpawnPos();
                if (local.plaincraft.greatwall.generation.ShowcaseMarker.alreadyComplete(level, spawn)) {
                    // 已完成的展台保留玩家修改。
                    GreatWallMod.LOGGER.info("[GreatWall:wonder] SHOWCASE_SKIPPED marker=complete");
                } else {
                    // 此时出生点区块可能尚未加载，稍后再检查现有展台。
                    SHOWCASE_PENDING_CHECK.put(level, System.nanoTime());
                    GreatWallMod.LOGGER.info("[GreatWall:wonder] SHOWCASE_START_DEFERRED awaiting anchor chunks");
                }
            }
        });
        ServerChunkEvents.CHUNK_LOAD.register((level, chunk) -> {
            var service = find(level.getServer());
            if (service != null && service.barrier(level) != null) service.barrier(level).verifyLoaded(chunk);
            if (service == null || service.recipeRejected()) return;
            if (service.production != null) {
                // 先登记加载，再查计划。与后台先发布计划、再查加载表互补，避免漏掉同时到达的两端。
                if (Level.OVERWORLD.equals(level.dimension())) {
                    service.biomeChunks.loaded(chunk.getPos().toLong(), chunk);
                    WallBodyBackfill.onChunkLoaded(level, chunk);
                }
                service.loadSiteChunk(chunk);
            }
        });
        ServerChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> {
            var service = find(level.getServer());
            if (service == null || service.production == null) return;
            service.siteChunks.unloaded(chunk, service.production.sitesIfReady());
            if (Level.OVERWORLD.equals(level.dimension())) {
                service.biomeChunks.unloaded(chunk.getPos().toLong(), chunk);
                if (!service.biomeChunks.isLoaded(chunk.getPos().toLong())) {
                    WallBodyBackfill.onChunkUnloaded(level,
                            new ChunkKey(level.dimension().location().toString(), chunk.getPos().x, chunk.getPos().z));
                }
            }
        });
        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            var service = find(level.getServer());
            if (service == null || service.production == null) return;
            var garrison = service.production.garrisonIfReady();
            if (garrison != null) garrison.loaded(entity);
        });
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
            var service = find(level.getServer());
            if (service == null || service.production == null) return;
            var garrison = service.production.garrisonIfReady();
            if (garrison != null) garrison.unloaded(entity);
        });
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            var services = find(server);
            if (services == null) return;
            if (services.production != null) { services.production.started(); return; }
            services.planner.transition(BootstrapState.WARMING, BootstrapState.ACTIVE);
            var counts = services.planner.trace().counts();
            if (counts.getOrDefault("STAGE_ENTER", 0L) == 0L
                    || counts.getOrDefault("WAIT_WHILE_LOCKED", 0L) != 0L) {
                throw new IllegalStateException("S0 injection did not execute or waited inside a write lock: " + counts);
            }
            if (System.getProperty("greatwall.s0.expectedAdapter", "vanilla").equals("c2me")
                    && counts.getOrDefault("WRITE_LOCK_ACQUIRED", 0L) == 0L) {
                throw new IllegalStateException("C2ME lock witness was not hit; cannot certify the adapter");
            }
            GreatWallMod.LOGGER.info("[GreatWall:S0-02] ACTIVE session={} counts={}", services.planner.session(), counts);
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var services = find(server);
            if (services != null && services.production != null) services.production.tick();
            var overworld = server.overworld();
            if (services != null && !services.recipeRejected() && services.production != null)
                services.refreshLoadedBiomes(overworld);
            maybeStartFlatShowcase(overworld);
            // 计划读取器在世界加载时安装，拒绝重载后停止消费施工队列。
            if (services != null && !services.recipeRejected()) WallBodyBackfill.drain(overworld);
            local.plaincraft.greatwall.generation.GateStamp.tick(overworld);
            local.plaincraft.greatwall.generation.WallStamp.tick(overworld);
            local.plaincraft.greatwall.generation.StairStamp.tick(overworld);
            local.plaincraft.greatwall.generation.ShowcaseStamp.tick(overworld);
            local.plaincraft.greatwall.generation.DiagonalWallShowcase.tick(overworld);
            local.plaincraft.greatwall.generation.TerrainShowcase.tick(overworld);
            ImportedShowcase.tick(overworld);
            if (local.plaincraft.greatwall.generation.ShowcaseGate.completed()
                    && overworld.getChunkSource().getGenerator()
                            instanceof net.minecraft.world.level.levelgen.FlatLevelSource) {
                local.plaincraft.greatwall.generation.ShowcaseMarker.markComplete(
                        overworld, overworld.getSharedSpawnPos(), "stamped");
            }
        });
        // 完整保存之后才承认展位已施工；停服保存到来前不能丢掉本会话的完工状态。
        ServerLifecycleEvents.AFTER_SAVE.register((server, flush, force) -> {
            var level = server.overworld();
            if (level != null) ImportedShowcase.afterSave(level, flush, force);
        });
        ServerLifecycleEvents.END_DATA_PACK_RELOAD.register((server, resources, successful) -> {
            var services = find(server);
            if (services == null || !successful) return;
            if (services.production != null) {
                // 展台不冻结世界生成配方；已终止的会话也不能被一次资源重载重新启动。
                if (!flatWorkshop(server) && !services.production.rejected()) services.production.validateReload();
                return;
            }
            try {
                for (var entry : services.recipes.entrySet()) {
                    ServerLevel level = server.getAllLevels().iterator().next();
                    for (var candidate : server.getAllLevels()) {
                        if (candidate.dimension().location().toString().equals(entry.getKey())) level = candidate;
                    }
                    entry.getValue().validate(GenerationResourceFingerprint.capture(level, resources));
                }
                services.trace("RECIPE_ACCEPTED", "*", 0, 0, "reload", "none");
                GreatWallMod.LOGGER.info("[GreatWall:S0-02] RECIPE_ACCEPTED: unchanged generation semantics");
            } catch (IOException | RuntimeException incompatible) {
                services.failure.put("reason", incompatible.toString());
                services.planner.close();
                services.trace("RECIPE_REJECTED", "*", 0, 0, "reload", "none");
                GreatWallMod.LOGGER.error("[GreatWall:S0-02] RECIPE_REJECTED: new generation is disabled; use a new world", incompatible);
            }
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            // 世界关闭前释放展台任务和区块票，防止下次开档沿用。
            var overworld = server.overworld();
            SHOWCASE_PENDING_CHECK.remove(overworld);
            local.plaincraft.greatwall.generation.ShowcaseStamp.resetAll(overworld);
            local.plaincraft.greatwall.generation.GateStamp.reset(overworld);
            local.plaincraft.greatwall.generation.WallStamp.reset(overworld);
            local.plaincraft.greatwall.generation.StairStamp.reset(overworld);
            local.plaincraft.greatwall.generation.DiagonalWallShowcase.reset(overworld);
            local.plaincraft.greatwall.generation.TerrainShowcase.reset(overworld);
            ImportedShowcase.reset(overworld);
            local.plaincraft.greatwall.generation.ChunkHold.releaseAll(overworld);
            // 停止阶段先注销通知，避免关闭中的生产会话再收到河流广播。
            RIVERS_READY.detach(server);
            var services = find(server);
            if (services != null) {
                if (services.production != null) {
                    // 先封住发布临界区再清理静态保护，避免停服中的迟到发布把旧走廊重新写回来。
                    services.production.close();
                    long stoppingEpoch = PrewarmProgress.epoch();
                    services.production.drain().whenComplete((ignored, error) -> {
                        // 排空可能晚于下一世界启动；编号核对与清理共锁，旧回调不能清掉新世界。
                        PrewarmProgress.ifCurrent(stoppingEpoch, () -> {
                            local.plaincraft.greatwall.generation.WallBodyBackfill.clearAll();
                            local.plaincraft.greatwall.compat.road.WallRoadGuard.clear();
                        });
                    });
                    services.production.export("STOPPING"); return;
                }
                local.plaincraft.greatwall.generation.WallBodyBackfill.clearAll();
                local.plaincraft.greatwall.compat.road.WallRoadGuard.clear();
                services.planner.close();
                services.barriers.values().forEach(WallStageCoordinator::close);
                // 出错的世界生成可能导致保存失败，先记录验证结果。
                services.writeEvidence("STOPPING");
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            // 停服的最后一次保存已结束，再移除展位和道路等待状态。
            ImportedShowcase.forget(server.overworld());
            ShowcaseGate.reset();
            RIVERS_READY.detach(server);
            var services = SESSIONS.remove(server);
            if (services != null) {
                if (services.production != null) {
                    services.production.close(); services.production.export("STOPPED");
                } else {
                    services.planner.close();
                    services.writeEvidence("STOPPED");
                }
            }
            // 清理跨会话的河流信号和启动进度。
            RIVERS_READY.clear();
            PrewarmProgress.clear();
            PrewarmProgress.request();
            // 计划缓存以世界为键，停服时一并释放世界引用。
            local.plaincraft.greatwall.generation.WallWorldgenPlanCache.clearAll();
            local.plaincraft.greatwall.generation.WallBodyBackfill.clearAll();
            local.plaincraft.greatwall.compat.road.WallRoadGuard.clear();
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, access, selection) ->
                GreatWallCommands.register(dispatcher, access, selection));
    }

    private void openDimension(ServerLevel level) {
        if (production != null) { production.openDimension(level); return; }
        String dimension = level.dimension().location().toString();
        try {
            Path manifest = evidenceDirectory.resolve("recipes")
                    .resolve(ProbePlanner.hash(dimension) + ".json");
            recipes.put(dimension, new WorldRecipeGuard(manifest, authorizedNewWorld,
                    GenerationResourceFingerprint.capture(level, server.getResourceManager())));
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot authorize the S0 world recipe", failure);
        }
        if (level.dimension().equals(Level.OVERWORLD)) {
            if (Boolean.getBoolean("greatwall.s0.terrain")) {
                barriers.put(level, new WallStageCoordinator(level, this, recipes.get(dimension).hash(),
                        evidenceDirectory.resolve("terrain")));
            }
            planner.transition(BootstrapState.BOOTSTRAP, BootstrapState.RECIPE_READY);
        }
    }

    /** 等检测区块可读或等待超时后再启动展台。 */
    private static void maybeStartFlatShowcase(ServerLevel level) {
        Long since = SHOWCASE_PENDING_CHECK.get(level);
        if (since == null) return;
        if (!(level.getChunkSource().getGenerator()
                instanceof net.minecraft.world.level.levelgen.FlatLevelSource)) {
            SHOWCASE_PENDING_CHECK.remove(level);
            return;
        }
        var spawn = level.getSharedSpawnPos();
        if (local.plaincraft.greatwall.generation.ShowcaseMarker.alreadyComplete(level, spawn)) {
            SHOWCASE_PENDING_CHECK.remove(level);
            GreatWallMod.LOGGER.info("[GreatWall:wonder] SHOWCASE_SKIPPED marker=complete");
            return;
        }
        boolean inspectable = local.plaincraft.greatwall.generation.ShowcaseMarker.canInspect(level, spawn);
        boolean timedOut = System.nanoTime() - since > 60_000_000_000L;
        if (!inspectable && !timedOut) return;
        SHOWCASE_PENDING_CHECK.remove(level);
        if (inspectable && local.plaincraft.greatwall.generation.ShowcaseMarker.detectExisting(level, spawn)) {
            // 已有展台只补完成标记。
            local.plaincraft.greatwall.generation.ShowcaseMarker.markComplete(level, spawn, "adopted");
            GreatWallMod.LOGGER.info("[GreatWall:wonder] SHOWCASE_SKIPPED marker=adopted-existing");
            return;
        }
        GreatWallMod.LOGGER.info("[GreatWall:wonder] SHOWCASE_START spawn=({}, {})",
                spawn.getX(), spawn.getZ());
        startFlatShowcase(level, spawn);
    }

    private static void startFlatShowcase(ServerLevel level, net.minecraft.core.BlockPos spawn) {
        // 展台模式：墙、城门、敌台各占一个独立位置，互不相连，便于逐个验收与手工精修。
        local.plaincraft.greatwall.generation.ShowcaseLayout.reset();
        local.plaincraft.greatwall.generation.GateStamp.start(spawn.getX() - 64, spawn.getZ());
        local.plaincraft.greatwall.generation.WallStamp.start(spawn.getX() - 64, spawn.getZ() - 64);
        // 单独留一区做「门楼 + 左墙 + 右墙」拼接验收，不覆盖上面的独立墙/门楼展台。
        int joinedX = spawn.getX() + 256;
        int joinedZ = spawn.getZ();
        // 直线与斜向演示共用拼接方式。直线演示在完整门楼两端各接一段墙体。
        local.plaincraft.greatwall.generation.DiagonalWallShowcase.start(
                level, joinedX, joinedZ, false);
        GreatWallMod.LOGGER.info("[GreatWall:wonder] SHOWCASE_JOINED gate={} leftWall={} rightWall={} phases=47/3",
                joinedX, joinedX - 96, joinedX + 97);
        // 斜向走势演示区：门楼保持正东西/正南北，墙先正接再分两段过渡到 45°。
        local.plaincraft.greatwall.generation.DiagonalWallShowcase.start(level,
                joinedX, spawn.getZ() + 120);
        // 生产等价地形演示区：模拟高台/低谷/水塘，再用真实 WallSection 生成 45° 墙与端楼。
        local.plaincraft.greatwall.generation.TerrainShowcase.start(level,
                spawn.getX() + 1600, spawn.getZ() + 300);
        local.plaincraft.greatwall.generation.StairStamp.start(spawn.getX() - 64, spawn.getZ() + 128);
        // 在相邻展位并排保留两代敌台与两款实物马道，便于逐面核对楼口和踏步。
        local.plaincraft.greatwall.generation.ShowcaseStamp.start("stair2.csv", 32, 18, 12, 16, 6, spawn.getX() - 128, spawn.getZ() + 128);
        local.plaincraft.greatwall.generation.ShowcaseStamp.start("tower.csv", 24, 34, 24, 12, 12, spawn.getX() - 128, spawn.getZ() + 96);
        local.plaincraft.greatwall.generation.ShowcaseStamp.start("beacon.csv", 16, 26, 16, 8, 8, spawn.getX() - 64, spawn.getZ() + 192);
        local.plaincraft.greatwall.generation.ShowcaseStamp.start("corner.csv", 48, 26, 48, 24, 24, spawn.getX() - 64, spawn.getZ() + 320);
        local.plaincraft.greatwall.generation.ShowcaseStamp.start("fort.csv", 14, 12, 14, 7, 7, spawn.getX() - 64, spawn.getZ() + 448);
        // v2 对比位：与 v1 并排放置，互不覆盖
        local.plaincraft.greatwall.generation.ShowcaseStamp.start("tower2.csv", 24, 35, 24, 12, 12, spawn.getX() - 64, spawn.getZ() + 96);
        // 展示从 3ds Max 导入并体素化的构件。
        local.plaincraft.greatwall.generation.ShowcaseStamp.start("palace2.csv", 74, 40, 46, 37, 23, spawn.getX() - 64, spawn.getZ() + 640);
        local.plaincraft.greatwall.generation.ShowcaseStamp.start("watergate.csv", 46, 27, 13, 23, 6, spawn.getX() - 64, spawn.getZ() + 704);
        // 长城套件：36 件体素化后按行列摆开的选型台
        local.plaincraft.greatwall.generation.ShowcaseStamp.start("kitset.csv", 784, 34, 421, 392, 210, spawn.getX() + 900, spawn.getZ() + 400);
    }

    /** 客户端尚未托管世界时，服务端及本世界服务都可能为空。 */
    public static WorldServices find(MinecraftServer server) {
        if (server == null) return null;
        return SESSIONS.get(server);
    }
    public static Optional<WorldServices> find(UUID session) {
        return SESSIONS.values().stream().filter(value -> value.production != null
                && value.production.runtime().equals(session) && !value.production.rejected()).findFirst();
    }
    public boolean productionFixture() { return production != null; }
    /** 供联动模块识别当前服务端会话。 */
    public UUID runtimeSession() { return requireProductionSession().runtime(); }
    public ServerLevel overworld() { assertActiveSession(); return server.overworld(); }
    public java.util.concurrent.Executor serverOwner() { return server; }
    public WorldRecipe recipe() { return requireProductionSession().recipe(); }
    public PlannerScheduler planning() { return requireProductionSession().planning(); }
    public WorldBootstrap bootstrap() { return requireProductionSession().bootstrap(); }
    public VegetationGuard vegetation() { return requireProductionSession().vegetation(); }
    /** 结构放置使用本世界实际施工占地，不能借用宽幅植被走廊。 */
    public local.plaincraft.greatwall.generation.StructurePlacementGuard structures() {
        return requireProductionSession().structures();
    }
    /** 关闭群系身份功能时返回空值。 */
    public local.plaincraft.greatwall.compat.biome.GreatWallBiomeRuntime biomeRuntime() {
        return requireProductionSession().biomeRuntime();
    }
    public TreeBoundsCatalog trees() { return requireProductionSession().trees(); }
    public CompletableFuture<WorldRecipe> recipeReady() { return requireProductionSession().recipeReady(); }
    public Map<String, Object> productionDiagnostics() {
        var result = new java.util.HashMap<>(requireProductionSession().diagnostics());
        result.put("loaded-biome-checks", biomeChunks.completed());
        result.put("loaded-biome-changes", biomeRefreshChanges);
        result.put("loaded-biome-failures", biomeRefreshFailures);
        return Map.copyOf(result);
    }
    public BeaconLedger beacons() { return requireProductionSession().requireGameplay().beacons(); }
    private GameplayServices gameplayIfReady() {
        return production == null ? null : production.gameplayIfReady();
    }
    /** 任务检查可能早于玩法装配或晚于会话关闭，只向当前存档提供已经恢复的台账。 */
    public BeaconLedger beaconsIfReady() {
        var current = gameplayIfReady();
        return current == null ? null : current.beacons();
    }
    public GateLedger gates() { return requireProductionSession().requireGameplay().gates(); }
    public SiteRuntimeIndex sites() { return requireProductionSession().requireGameplay().sites(); }

    void activateSites(ServerLevel level, SiteRuntimeIndex sites, IgnitionService ignition, GarrisonController garrison) {
        siteChunks.activate(level, sites, ignition, garrison);
    }

    /** 施工发布只查自然加载的主世界区块，复用群系补刷已经维护的实例索引。 */
    public boolean hasLoadedWallChunk(ChunkKey key) {
        return biomeChunks.isLoaded(net.minecraft.world.level.ChunkPos.asLong(key.x(), key.z()));
    }

    private void loadSiteChunk(LevelChunk chunk) {
        var gameplay = production.gameplayIfReady();
        if (gameplay == null) siteChunks.beforeActivation(chunk);
        else LoadedSiteChunks.loaded(chunk, gameplay.sites(), gameplay.ignition(), gameplay.garrison());
    }

    /** 补刷早于窗口发布的外圈区块，只访问已经加载的区块并同步真正改变的群系。 */
    private void refreshLoadedBiomes(ServerLevel level) {
        var runtime = production.biomeRuntime();
        if (runtime == null || runtime.closed() || !runtime.identityBound()) return;
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(1);
        try {
            biomeChunks.advance(runtime.coverageRevision(),
                    () -> System.nanoTime() >= deadline, chunk -> {
                        var mask = runtime.find(new ChunkKey(runtime.dimension(),
                                chunk.getPos().x, chunk.getPos().z)).orElse(null);
                        if (mask != null && local.plaincraft.greatwall.compat.biome.GreatWallBiomeWriter.paint(
                                chunk, level.getChunkSource().randomState().sampler(), mask, runtime.requireIdentity())) {
                            biomeRefreshChanges++;
                            level.getChunkSource().chunkMap.resendBiomesForChunks(java.util.List.of(chunk));
                            local.plaincraft.greatwall.generation.WholeStructureRemoval.protectionPublished(level);
                        }
                    });
        } catch (RuntimeException failure) {
            long failures = ++biomeRefreshFailures;
            if (failures == 1 || failures % 100 == 0)
                GreatWallMod.LOGGER.warn("[GreatWall] BIOME_REFRESH_RETRY failures={}", failures, failure);
        }
    }

    /** 施工完成或复用旧完成章时，按实际落块恢复保护和站点。 */
    public static void onWallChunkReady(ServerLevel level,
                                        net.minecraft.world.level.chunk.ChunkAccess chunk,
                                        local.plaincraft.greatwall.model.WallTypes.ChunkWritePlan plan) {
        onWallChunkReady(level, chunk, plan, null);
    }

    /** 已加载区块补建复用后台准备的占地，普通生成和重开入口仍可自行恢复保护。 */
    public static void onWallChunkReady(ServerLevel level,
                                        net.minecraft.world.level.chunk.ChunkAccess chunk,
                                        local.plaincraft.greatwall.model.WallTypes.ChunkWritePlan plan,
                                        local.plaincraft.greatwall.generation.WallPlanSupport.Prepared prepared) {
        if (level == null || chunk == null || plan == null) return;
        wallChunkPublication(level, chunk, plan, prepared).advance(() -> false);
    }

    /** 回填持有发布游标直到所有阶段结束，启动保护发布继续沿原有完整确认路径。 */
    public static WallChunkPublication wallChunkPublication(ServerLevel level,
            net.minecraft.world.level.chunk.ChunkAccess chunk,
            local.plaincraft.greatwall.model.WallTypes.ChunkWritePlan plan,
            local.plaincraft.greatwall.generation.WallPlanSupport.Prepared prepared) {
        var services = find(level.getServer());
        return new WallChunkPublication(() -> {
            if (services != null && services.recipeRejected()) return;
            // 仅真实施工结案才通知远景刷新，不能把计划发布当成已落块。
            net.shiroha233.roadweaver.api.outgoing.WorldgenPreviewApi.completed(level,plan.owner().x(),plan.owner().z());
            // 区块从磁盘恢复也复用实际体素占地，不能只恢复道路保护而漏掉结构保护。
            var structures = services == null || services.production == null ? null : services.structures();
            if (prepared == null) local.plaincraft.greatwall.generation.WallPlanSupport.publishPlannedColumns(plan, structures);
            else local.plaincraft.greatwall.generation.WallPlanSupport.publishPlannedColumns(plan, structures, prepared);
        }, () -> {
            if (services == null || services.production == null || services.recipeRejected()) return;
            // 开局加载区块可能先于走廊发布；落地后补刷本区块，且只同步确实改变的群系。
            var runtime = services.production.biomeRuntime();
            if (runtime != null && runtime.identityBound() && level.dimension() == net.minecraft.world.level.Level.OVERWORLD) {
                var mask = runtime.find(plan.owner()).orElse(null);
                if (mask != null && local.plaincraft.greatwall.compat.biome.GreatWallBiomeWriter.paint(
                        chunk, level.getChunkSource().randomState().sampler(), mask, runtime.requireIdentity())
                        && chunk instanceof net.minecraft.world.level.chunk.LevelChunk) {
                    level.getChunkSource().chunkMap.resendBiomesForChunks(java.util.List.of(chunk));
                    local.plaincraft.greatwall.generation.WholeStructureRemoval.protectionPublished(level);
                }
            }
        }, () -> {
            if (services == null || services.production == null || services.recipeRejected()
                    || !(chunk instanceof LevelChunk loadedChunk)) return;
            if (level.getServer().isSameThread()) services.loadSiteChunk(loadedChunk);
            else level.getServer().execute(() -> {
                // 异步完工通知到达时，原区块可能已经卸载，或世界已经切换。
                if (find(level.getServer()) == services && !services.recipeRejected()
                        && level.getChunkSource().getChunkNow(plan.owner().x(), plan.owner().z()) == loadedChunk) {
                    services.loadSiteChunk(loadedChunk);
                }
            });
        });
    }

    public GarrisonController garrison() { return requireProductionSession().requireGameplay().garrison(); }
    public IgnitionService ignition() { return requireProductionSession().requireGameplay().ignition(); }
    /** 装配前或关闭后交还原版点火流程。 */
    public IgnitionService ignitionIfReady() {
        var current = gameplayIfReady();
        return current == null ? null : current.ignition();
    }
    public WallSpawnerGuard spawners() { return requireProductionSession().requireGameplay().spawners(); }
    /** 装配前或关闭后交还原版刷怪流程。 */
    public WallSpawnerGuard spawnersIfReady() {
        var current = gameplayIfReady();
        return current == null ? null : current.spawners();
    }
    public HistoryJournal history() { return requireProductionSession().requireGameplay().history(); }
    public NegotiatedGateService negotiated() { return requireProductionSession().requireGameplay().negotiated(); }
    /** 门洞回填只对当前已就绪会话开放。 */
    public local.plaincraft.greatwall.compat.road.WallArchBackfill backfillIfReady() {
        var current = gameplayIfReady();
        return current == null ? null : current.backfill();
    }
    public DebugService debug() { return requireProductionSession().requireGameplay().debug(); }
    public DiagnosticExporter diagnosticExporter() { return requireProductionSession().requireGameplay().diagnosticExporter(); }
    public UUID session() { return requireProductionSession().session(); }
    public WallWorldState worldState() { return requireProductionSession().requireGameplay().worldState(); }
    public WallStageCoordinator barrier(ServerLevel level) {
        return barriers.get(level);
    }
    public CompletableFuture<Void> closeProduction() {
        var value = requireProductionSession(); value.close(); return value.drain();
    }
    private ProductionSession requireProductionSession() {
        if (production == null) throw new IllegalStateException("S0 laboratory has no production services");
        return production;
    }
    private static boolean flatWorkshop(MinecraftServer server) {
        return server.overworld().getChunkSource().getGenerator() instanceof net.minecraft.world.level.levelgen.FlatLevelSource;
    }

    /** 河流可能在 prepareLevels 的另一个 HEAD 才启动；先让出线程，所有 HEAD 都返回后再复查。 */
    public static boolean runWallStartup(MinecraftServer server, boolean afterRiverHook) {
        var services = find(server);
        if (services == null) return false;
        return services.riverStartup.enter(afterRiverHook,
                () -> local.plaincraft.greatwall.compat.RiverStartupQuery.prerequisite(server.overworld(),
                        services.production != null && !flatWorkshop(server) && FabricLoader.getInstance().isModLoaded("streamsreflowing")),
                () -> { warming(server); blockAndPumpUntilPrewarmSettled(server); },
                reason -> {
                    GreatWallMod.LOGGER.error("[GreatWall] RIVER_PREREQUISITE_FAILED {}，本次长城预热取消", reason);
                    // 尚未冻结输入，关闭本会话才能释放等待配方的区块和运行期请求。
                    if (services.production != null) {
                        services.production.abortStartup();
                        services.production.close();
                    } else PrewarmProgress.finish(false);
                });
    }

    private static void warming(MinecraftServer server) {
        // 超平坦展台没有山脊采样所需的噪声地形。
        if (server != null && server.overworld().getChunkSource().getGenerator()
                instanceof net.minecraft.world.level.levelgen.FlatLevelSource) {
            GreatWallMod.LOGGER.info("[GreatWall:S1C] WALL_SKIPPED flat=true reason=wonder-sample-world");
            return;
        }
        var services = find(server);
        if (services != null) {
            // 在发起采样前登记本轮预热。
            local.plaincraft.greatwall.lifecycle.PrewarmProgress.request();
            if (services.production != null) { services.production.warming(); return; }
            services.planner.transition(BootstrapState.RECIPE_READY, BootstrapState.WARMING);
            services.trace("STARTUP_WARMING", "*", 0, 0, "prepareLevels", "none");
        }
    }

    /** 在准备世界的末尾复查启动时序，补发生产会话尚未收到的通知。 */
    public static void afterRoadReached(MinecraftServer server) {
        try {
            var services = find(server);
            if (services != null && services.production != null && !services.production.rejected())
                services.production.afterRoadReached();
        } catch (Throwable t) {
            // 此处仍在原版加载流程内，长城会话自行处理失败。
            GreatWallMod.LOGGER.error("[GreatWall:S0-02] ROAD_REACHED_HOOK_FAILED; the wall is skipped, "
                    + "the world continues", t);
        }
    }

    /** 河流模组发布就绪后触发长城预热，道路随后等待长城发布占地。 */
    public static void riversPrewarmed() {
        // 同步保留与分发，防止通知落在构造器检查之后、SESSIONS入表之前而永久丢失。
        PrewarmProgress.request();
        RIVERS_READY.publish();
    }

    /** 等待长城计划与占地完成发布。未启动、失败、超时或展台仍待盖章时返回 false。 */
    public static boolean awaitPrewarm(long timeout, java.util.concurrent.TimeUnit unit) {
        if (!PrewarmProgress.awaitWorldgenReadyStrict(timeout, unit)) return false;
        // 模板世界：盖章还没铺完时，道路必须继续等，否则它会在墙列被标记之前就把路铺过去。
        return !local.plaincraft.greatwall.generation.ShowcaseGate.pending();
    }

    /**
     * 服务端在预热、编译和占地恢复期间同时推进两类任务。
     * 原版 managedBlock 处理服务端回调，区块源的就绪回调还需逐世界轮询。
     */
    public static void blockAndPumpUntilPrewarmSettled(MinecraftServer server) {
        if (server == null) return;
        // 超平坦世界只需展示模板。
        if (server.overworld().getChunkSource().getGenerator()
                instanceof net.minecraft.world.level.levelgen.FlatLevelSource) {
            GreatWallMod.LOGGER.info("[GreatWall:S1C] WALL_SKIPPED flat=true reason=wonder-sample-world");
            // 此时出生点已经确定。先发布新展位和待办，再开长城就绪门，避免道路抢占接缝。
            var services = find(server);
            if (services != null && Boolean.parseBoolean(System.getProperty("greatwall.wonderSample", "true"))) {
                var level = server.overworld();
                ImportedShowcase.start(level, level.getSharedSpawnPos(), services.authorizedNewWorld);
            }
            PrewarmProgress.finish(true);
            return;
        }
        long timeoutMinutes = Math.max(1L, Long.getLong("greatwall.prewarmTimeoutMinutes", 30L));
        var stall = new StartupStallClock(System.nanoTime(), java.util.concurrent.TimeUnit.MINUTES.toNanos(timeoutMinutes));
        // 在当前启动阶段完成编译和发布，供后续道路规划读取。
        final boolean[] compiled = {false};
        // 细采样完成后可直接重试一次，减少等待服务端队列的时间。
        final boolean[] retriedDeferred = {false};
        server.managedBlock(() -> {
            // 已终止的会话不会再发布计划，继续重试会阻塞世界加载。
            if (PrewarmProgress.isFinished() && PrewarmProgress.isFailed()) {
                var failedOwner = SESSIONS.get(server);
                if (failedOwner != null && failedOwner.production != null) failedOwner.production.abortStartup();
                // 此返回值只解除世界加载等待，道路另按长城失败状态关闭初始规划。
                GreatWallMod.LOGGER.warn("[GreatWall:S1C] PREWARM_TERMINAL_ABORT - 墙体启动阶段已终态失败"
                        + "，结束世界加载等待。初始道路仍受长城保护联动限制，失败详情见上方日志");
                return true;
            }
            var startupOwner = SESSIONS.get(server);
            if (startupOwner != null && startupOwner.production != null) {
                startupOwner.production.logCompileRetryProbe();
            }
            if (!retriedDeferred[0] && startupOwner != null && startupOwner.production != null
                    && startupOwner.production.compileRetryPending()) {
                retriedDeferred[0] = true;
                compiled[0] = compileWhileBlocked(server) || compiled[0];
            }
            // 逐世界推进区块就绪回调，供结构筛查读取。
            for (var level : server.getAllLevels()) {
                while (level.getChunkSource().pollTask()) {
                    // 取完本世界当前可执行的任务。
                }
            }
            if (stall.stalled(System.nanoTime(), () -> PrewarmProgress.snapshot().workSignature())) {
                // 超时与编译异常同样属于失败；结束世界等待，同时阻止在途任务继续发布占地。
                GreatWallMod.LOGGER.error("[GreatWall:S1C] PREWARM_WAIT_TIMEOUT 长城连续 {} 分钟未报告进展，本次初始道路保持关闭",
                        timeoutMinutes);
                abortStartup(startupOwner);
                return true;
            }
            // 当前阶段等待分段采样，后续编译发布才会通知道路。
            if (!PrewarmProgress.awaitCompletion(0, java.util.concurrent.TimeUnit.NANOSECONDS)) return false;
            if (!compiled[0]) {
                // 细采样可能仍在运行，实际开始编译后才标记已提交。
                compiled[0] = compileWhileBlocked(server);
            }
            if (!compiled[0]) return false;
            if (PrewarmProgress.awaitWorldgenReadyStrict(0L, java.util.concurrent.TimeUnit.NANOSECONDS)) return true;
            // 申请编译成功不代表已经发布；启动只还原保护，等待区块生成再落块。
            if (!PrewarmProgress.isPublished()) return false;
            StartupRoadProtection.finishAfterRestore(() -> WallBodyBackfill.seedRoadGuardFromPlans(server.overworld()));
            return true;
        });
    }

    /** 启动线程提交编译。出现异常时终止本会话并解除世界加载等待。 */
    private static boolean compileWhileBlocked(MinecraftServer server) {
        var services = SESSIONS.get(server);
        if (services == null || services.production == null) return true;
        try {
            boolean ran = services.production.compileAtStartup();
            if (ran) GreatWallMod.LOGGER.info("[GreatWall:S1C] PRODUCTION_STARTUP_COMPILE ran=true");
            return ran;
        } catch (Throwable error) {
            GreatWallMod.LOGGER.error("[GreatWall:S1C] PRODUCTION_STARTUP_COMPILE_FAILED", error);
            abortStartup(services);
            return true;
        }
    }

    private static void abortStartup(WorldServices services) {
        // 只终止当前长城任务，保留玩家进入世界和读取既有方块的能力。
        if (services != null && services.production != null) services.production.abortStartup();
        PrewarmProgress.finish(false);
    }

    /** 供诊断和加载界面读取预热进度。 */
    public static PrewarmProgress.Snapshot prewarmSnapshot() {
        return PrewarmProgress.snapshot();
    }
    public void assertActiveSession() {
        if (production != null) {
            if (SESSIONS.get(server) != this) throw new CancellationException("Stale production session");
            production.active(); return;
        }
        if (!planner.accepting() || SESSIONS.get(server) != this) {
            throw new CancellationException("Closed or stale world session");
        }
    }
    /** 当前会话是否只运行启动探针。 */
    public boolean probeOnly() { return production == null; }

    public CompletableFuture<ProbePlanner.Plan> require(String dimension, int x, int z, String stage) {
        if (production != null) throw new IllegalStateException("Production cannot use ProbePlanner");
        if (!planner.accepting() || SESSIONS.get(server) != this) {
            return CompletableFuture.failedFuture(new CancellationException("Closed or stale world session"));
        }
        planner.trace().assertOutsideLock();
        trace("REQUEST_PLAN", dimension, x, z, stage, "none");
        trace("WAIT_PLAN_NO_LOCK", dimension, x, z, stage, "none");
        if (planner.trace().counts().getOrDefault("WAIT_PLAN_NO_LOCK", 0L) == 1L) {
            GreatWallMod.LOGGER.info("[GreatWall:S0-02] WAIT_PLAN_NO_LOCK session={} chunk={},{} stage={}",
                    planner.session(), x, z, stage);
        }
        // 探针按诊断轴分段。
        var result = planner.require(new ProbePlanner.Key(dimension, Math.floorDiv(x, 128)));
        return result.whenComplete((plan, error) -> {
            if (error == null) trace("PLAN_READY", dimension, x, z, stage, "none");
        });
    }
    public void trace(String event, String dimension, int x, int z, String stage, String token) {
        if (production != null) { production.trace(event, dimension, x, z, stage, token); return; }
        planner.trace().record(event, dimension, x, z, stage, token);
    }
    public Map<String, Long> counts() { return production == null ? planner.trace().counts() : production.counts(); }
    public boolean hasCompletedStage(String dimension, int x, int z) {
        if (production != null) return production.completedStage(dimension, x, z);
        return planner.trace().snapshot().stream().anyMatch(event -> event.event().equals("STAGE_EXIT")
                && event.dimension().equals(dimension) && event.chunkX() == x && event.chunkZ() == z);
    }
    public boolean recipeRejected() { return production == null ? failure.containsKey("reason") : production.rejected(); }

    public void failBootstrap(Throwable cause) {
        if (production != null) { production.fail(cause); return; }
        BootstrapState current = planner.state();
        if (current != BootstrapState.BOOTSTRAP && current != BootstrapState.RECIPE_READY
                && current != BootstrapState.WARMING) return;
        failRequiredPlan(cause);
    }

    public void failRequiredPlan(Throwable cause) {
        if (production != null) { production.fail(cause); return; }
        if (SESSIONS.get(server) != this || !server.isRunning()) return;
        BootstrapState current = planner.state();
        if ((current == BootstrapState.STOPPING || current == BootstrapState.CLOSED) && !recipeRejected()) return;
        if (failure.putIfAbsent("requiredPlan", cause.toString()) != null) return;
        boolean startup = current == BootstrapState.BOOTSTRAP || current == BootstrapState.RECIPE_READY
                || current == BootstrapState.WARMING;
        trace(startup ? "BOOTSTRAP_FAILED" : "REQUIRED_PLAN_FAILED", "*", 0, 0, "required-plan", "none");
        // 探针沿用生产会话对无可用选址和配方不匹配的处理。
        String survivable = ProductionSession.survivableReason(cause);
        if (survivable != null) {
            GreatWallMod.LOGGER.error("[GreatWall:S0-02] {} the wall is skipped for this session and the "
                    + "world loads without it", survivable);
            planner.close();
            return;
        }
        // C2ME 事务失败可能使出生点搜索一直挂起，通过原版异常通道通知加载和运行循环。
        MinecraftServer.setFatalException(new IllegalStateException("GreatWall required planning dependency failed", cause));
        planner.close();
    }

    private void writeEvidence(String lifecycleEvent) {
        try {
            Files.createDirectories(evidenceDirectory);
            var gson = new GsonBuilder().setPrettyPrinting().create();
            Files.writeString(evidenceDirectory.resolve("session.json"), gson.toJson(Map.of(
                    "session", planner.session(), "state", planner.state(), "inFlight", planner.inFlightCount(),
                    "counts", planner.trace().counts(), "planner", planner.stats(), "failure", Map.copyOf(failure),
                    "lifecycleEvent", lifecycleEvent)));
            Files.writeString(evidenceDirectory.resolve("events.json"), gson.toJson(planner.trace().snapshot()));
            GreatWallMod.LOGGER.info("[GreatWall:S0-02] CLOSED session={} futures={} evidence={}",
                    planner.session(), planner.inFlightCount(), evidenceDirectory);
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot persist S0 verification evidence", failure);
        }
    }
}
