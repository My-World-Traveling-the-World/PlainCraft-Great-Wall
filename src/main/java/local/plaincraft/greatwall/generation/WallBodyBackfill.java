package local.plaincraft.greatwall.generation;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.lifecycle.PrewarmProgress;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.model.WallTypes.ChunkWritePlan;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.persistence.PreparedPlan;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * 给早于墙体计划生成的区块补建长城。只读取已加载区块，缺失的计划异步补读。
 * 施工按刻续建，只有区块完成章与计划哈希一致才能跳过落块，保留玩家后续修改。
 */
public final class WallBodyBackfill {
    // 按需采样，避免持续写日志干扰主线程计时。
    private static final boolean BACKFILL_TIMINGS = "on".equalsIgnoreCase(
            System.getProperty("greatwall.backfillTimings", "off"));
    // 单刻耗时只在刷新峰值时记录。
    private static final boolean PEAK_TIMINGS = "on".equalsIgnoreCase(
            System.getProperty("greatwall.backfillPeakTimings", "off"));
    /** 计划先落盘再发布。重开后从同一存档补读尚未进入缓存的计划。 */
    public interface PlanStore {
        java.util.Optional<ChunkWritePlan> read(ChunkKey owner) throws java.io.IOException;

        void write(ChunkWritePlan plan) throws java.io.IOException;
        default void writePrepared(PreparedPlan proof) throws java.io.IOException { write(proof.plan()); }
        default Map<String, Long> writeCosts() { return Map.of(); }

        /** 只有显式远段重编译可以提交修订，存储必须比较旧摘要后原子替换。 */
        default void revise(ChunkWritePlan plan, String previousHash) throws java.io.IOException {
            throw new java.io.IOException("计划存储不支持修订");
        }
    }

    private static volatile PlanStore planStore;
    private static final AtomicLong PERSISTED = new AtomicLong();
    private static final AtomicLong PERSIST_FAILURES = new AtomicLong();

    /** 切换存档时一并更换计划读取器和完工提示，避免沿用上一世界的记录。 */
    public static void installIfAbsent(java.nio.file.Path greatWallRoot) {
        if (planStore != null && greatWallRoot.equals(installedRoot)) return;
        var evidence = local.plaincraft.greatwall.persistence.ChunkEvidenceStore
                .production(greatWallRoot.resolve("evidence"));
        HINTS.open(greatWallRoot);
        install(new PlanStore() {
            @Override public java.util.Optional<ChunkWritePlan> read(ChunkKey owner) throws java.io.IOException {
                return evidence.readPlan(owner);
            }
            @Override public void write(ChunkWritePlan plan) throws java.io.IOException {
                evidence.persistPlan(plan);
            }
            @Override public void writePrepared(PreparedPlan proof) throws java.io.IOException {
                evidence.persistPrepared(proof);
            }
            @Override public void revise(ChunkWritePlan plan, String previousHash) throws java.io.IOException {
                evidence.revisePlan(plan, previousHash);
            }
            @Override public Map<String, Long> writeCosts() { return evidence.planWriteCosts(); }
        });
        installedRoot = greatWallRoot;
        GreatWallMod.LOGGER.info("[GreatWall:S1C] WALL_BACKFILL_STORE_INSTALLED root={}", greatWallRoot);
    }

    /** 整窗发布只读取计数快照，诊断本身不触发重新编码或文件扫描。 */
    public static Map<String, Long> planWriteCosts() {
        var store = planStore;
        return store == null ? Map.of() : store.writeCosts();
    }

    /** 盘点磁盘计划，恢复在当前会话加载事件之前就已生成的区块。 */
    public static int seedFromDisk(ServerLevel level, java.nio.file.Path greatWallRoot) {
        if (level.dimension() != net.minecraft.world.level.Level.OVERWORLD) return 0;
        var services = local.plaincraft.greatwall.lifecycle.WorldServices.find(level.getServer());
        State state = STATES.computeIfAbsent(level, ignored -> new State(services::hasLoadedWallChunk));
        int added = 0;
        var evidence = greatWallRoot.resolve("evidence");
        String dimension = level.dimension().location().toString();
        HINTS.seed(dimension, state.doneHint);
        try {
            var store = local.plaincraft.greatwall.persistence.ChunkEvidenceStore.production(evidence);
            for (ChunkKey key : store.planOwners(dimension)) {
                state.work.owners.add(key);
                if (state.work.retry(key)) added++;
            }
            state.inventoryReady = true;
            state.inventoryFailed = false;
            if (HINTS.readFailed()) HINTS.rebuildAfterInventory(state.work.owners);
        } catch (java.io.IOException | java.nio.file.DirectoryIteratorException unreadable) {
            state.inventoryReady = false;
            state.inventoryFailed = true;
            GreatWallMod.LOGGER.warn("[GreatWall:S1C] WALL_BACKFILL_SEED_FAILED 无法盘点长城计划 root={} reason={}",
                    evidence, unreadable.toString());
        }
        GreatWallMod.LOGGER.info("[GreatWall:S1C] WALL_BACKFILL_SEEDED pending={} added={} settled={}",
                state.work.pending.size(), added, state.work.completed.size());
        return added;
    }

    /** 施工共用软预算；单次原版更新或单个实体安装仍不可从中间打断。 */
    private static final long DRAIN_BUDGET_NANOS = 4_000_000L;
    /** 每轮只检查已加载的待补区块。 */
    private static final int MAX_DRAIN_CHECKS = 64;

    /** 去重覆盖从提交到主线程接收的整个窗口，避免同一计划重复读盘。 */
    private static void requestPlanRead(ServerLevel level, State state, ChunkKey key) {
        PlanStore store = planStore;
        if (store == null || WholeStructureRemoval.awaitingConfiguration(level)) return;
        var session = WallWorldgenPlanCache.readSession(level);
        var ticket = session.beginRead(key);
        if (ticket == null) return;
        try {
            IO.execute(() -> {
                var loaded = readPlan(store, key, session);
                try {
                    level.getServer().execute(() -> {
                        // 回到服务器线程后验证原会话与存储，不能借回调重新创建已卸载的状态。
                        boolean current = STATES.get(level) == state && planStore == store
                                && WallWorldgenPlanCache.isReadSessionCurrent(level, session);
                        if (session.finishRead(key, ticket, current ? loaded : null)) {
                            state.work.published(key, loaded.plan().hash());
                        }
                    });
                } catch (java.util.concurrent.RejectedExecutionException closing) {
                    session.finishRead(key, ticket, null);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException closing) {
            session.finishRead(key, ticket, null);
        }
    }

    private static WallWorldgenPlanCache.Session.Entry readPlan(PlanStore store, ChunkKey key,
            WallWorldgenPlanCache.Session session) {
        try {
            return store.read(key).map(session::prepare).orElse(null);
        } catch (java.io.IOException | RuntimeException failure) {
            GreatWallMod.LOGGER.warn("[GreatWall:施工] 读取施工计划失败 owner={},{} 原因={}",
                    key.x(), key.z(), failure.toString());
            return null;
        }
    }

    /** 多人时按玩家平均位置排序，无人时按队列顺序检查自然加载的区块。 */
    private static List<ChunkKey> nearestFirst(ServerLevel level, State state, int limit, BooleanSupplier expired) {
        var players = level.players();
        if (players.isEmpty()) return state.work.candidates.next(state.work.pending, limit, false, 0, 0, expired);
        double cx = 0.0D;
        double cz = 0.0D;
        for (var player : players) {
            cx += player.getX();
            cz += player.getZ();
        }
        cx /= players.size();
        cz /= players.size();
        return state.work.candidates.next(state.work.pending, limit, true, cx, cz, expired);
    }

    public static void install(PlanStore store) {
        planStore = store;
    }

    /** 先取得持久确认再发布；临时 IO 只重试三次，避免无限卡住整个编译窗口。 */
    public static void persist(ChunkWritePlan plan) {
        persist(PreparedPlan.streaming(plan), false);
    }

    public static void persistPrepared(PreparedPlan proof) {
        persist(proof, false);
    }

    /** 远段串行定高后允许替换同配方旧计划，其余持久化入口继续拒绝覆盖。 */
    public static void persistRevision(ChunkWritePlan plan) {
        persist(PreparedPlan.streaming(plan), true);
    }

    private static void persist(PreparedPlan proof, boolean revision) {
        var plan = proof.plan();
        PlanStore store = planStore;
        if (store == null) throw new IllegalStateException("长城计划存储未安装，禁止发布未落盘计划");
        final String previousHash;
        try {
            var previous = revision ? store.read(plan.owner()) : java.util.Optional.<ChunkWritePlan>empty();
            if (previous.isPresent() && !previous.get().recipeHash().equals(plan.recipeHash()))
                throw new java.io.IOException("禁止跨配方修订长城计划");
            previousHash = previous.map(ChunkWritePlan::hash).orElse(null);
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException("长城计划修订基线读取失败", failure);
        }
        for (int attempt = 1; attempt <= 3; attempt++) {
            // 取消不是磁盘故障；保留中断位，让会话清理仍能识别关闭请求。
            if (Thread.currentThread().isInterrupted()) {
                throw new java.util.concurrent.CancellationException("长城计划持久化已取消");
            }
            try {
                if (previousHash == null) store.writePrepared(proof);
                else store.revise(plan, previousHash);
                PERSISTED.incrementAndGet();
                return;
            } catch (java.io.IOException failure) {
                recordPersistFailure(plan, failure, attempt);
                if (attempt == 3) throw new java.io.UncheckedIOException("长城计划写盘失败，禁止发布", failure);
            } catch (RuntimeException failure) {
                // 配方/载荷非法不会因重复写入变好，原原因直接交给发布失败台账。
                recordPersistFailure(plan, failure, attempt);
                throw failure;
            }
        }
    }

    private static void recordPersistFailure(ChunkWritePlan plan, Exception failure, int attempt) {
        long failed = PERSIST_FAILURES.incrementAndGet();
        if (failed <= 4 || failed % 512 == 0) {
            GreatWallMod.LOGGER.warn("[GreatWall:持久化] 计划写入失败 WALL_PLAN_PERSIST_FAILED owner={},{} attempt={} totalFailures={} reason={}",
                    plan.owner().x(), plan.owner().z(), attempt, failed, failure.toString());
        }
    }

    public static long persisted() { return PERSISTED.get(); }

    public static long persistFailures() { return PERSIST_FAILURES.get(); }
    private static final Map<ServerLevel, State> STATES = new ConcurrentHashMap<>();
    /** 旧计划的空白区可能已有玩家建筑。按计划归属记住增补策略，区块首次进入视距时才落块。 */
    public static void onlyAddMissing(ServerLevel level, ChunkKey key) {
        State state = STATES.get(level);
        if (state != null) state.additionsOnly.add(key);
    }
    /** 仅显式重绘命令可以绕过区块的持久完成章。 */
    private static final Set<ChunkKey> FORCE_REPAIR = ConcurrentHashMap.newKeySet();

    /** 先撤销在途读盘和新施工的资格，游标归服务端线程释放。 */
    public static void retire(ServerLevel level) {
        WallWorldgenPlanCache.invalidate(level);
        State state = STATES.remove(level);
        if (state == null) return;
        level.getServer().execute(() -> {
            if (state.active != null) state.active.cursor().cancel();
        });
    }

    public static void clearAll() {
        STATES.keySet().forEach(WallBodyBackfill::retire);
        FORCE_REPAIR.clear();
        HINTS.close();
        installedRoot = null;
        planStore = null;
        drainsSinceLog = 0L;
        unresolvableVoxels = 0;
        verifyMissing = 0;
        verifyWrong = 0;
    }
    private static final AtomicLong TOTAL_BLOCKS = new AtomicLong();

    private WallBodyBackfill() {
    }

    /** 新发布按实际计划哈希判断；旧 DONE 不能吞掉已经加载区块的新计划。 */
    public static void enqueueCompiled(ServerLevel level, Map<ChunkKey, String> hashes) {
        if (level == null || hashes.isEmpty()) return;
        State state = STATES.get(level);
        if (state == null) return;
        int added = 0;
        for (var entry : hashes.entrySet()) {
            if (state.work.published(entry.getKey(), entry.getValue())) added++;
        }
        GreatWallMod.LOGGER.info("[GreatWall:施工] 计划发布 plans={} loadedRepairs={} pending={} settled={}",
                hashes.size(), added, state.work.pending.size(), state.work.completed.size());
    }

    /** 原型区块也能在特征阶段完成施工。区块实际加载时仍要核对落盘的完成章。 */
    static void featureComplete(ServerLevel level, ChunkWritePlan plan) {
        State state = STATES.get(level);
        if (state == null) return;
        ChunkKey key = plan.owner();
        if (state.work.finish(key, plan.hash(), () -> !FORCE_REPAIR.contains(key)
                && !state.work.completed.matches(key, plan.hash())
                && WallWorldgenPlanCache.peek(level, key) == plan)) {
            int count = state.generated.incrementAndGet();
            if (count == 1 || count % 128 == 0) {
                GreatWallMod.LOGGER.info("[GreatWall:施工] 随生成落墙 generated={} loadedRepairs={}",
                        count, state.work.pending.size());
            }
        }
    }

    /** 生成阶段未写完时记住归属，待本块自然加载后续建。 */
    public static void enqueueUnfinished(ServerLevel level, ChunkKey key) {
        State state = STATES.get(level);
        if (state == null) return;
        state.work.owners.add(key);
        state.work.retry(key);
    }

    /** 独立读盘线程池，避免玩家沿墙移动时主线程串行读取施工计划。 */
    private static final int IO_THREADS = Math.max(1, Math.min(8,
            Integer.getInteger("greatwall.backfillIoThreads", 3)));

    private static final java.util.concurrent.ExecutorService IO =
            java.util.concurrent.Executors.newFixedThreadPool(IO_THREADS, task -> {
                Thread thread = new Thread(task, "pgw-wall-backfill-io");
                thread.setDaemon(true);
                return thread;
            });
    /** 无法解析方块的体素数。 */
    private static int unresolvableVoxels;
    /** 抽样回读时发现的空气格数。 */
    private static int verifyMissing;
    /** 抽样回读时发现的其他方块格数。 */
    private static int verifyWrong;
    /** 复用同一计划完成章的区块数，便于区分已建成与没有实际落块。 */
    private static final java.util.concurrent.atomic.AtomicLong ALREADY_BUILT =
            new java.util.concurrent.atomic.AtomicLong();

    /** 只凭当前区块的真实完成章复用，缺计划时在已加载窗口内异步读取。 */
    public static void onChunkLoaded(ServerLevel level, LevelChunk chunk) {
        State state = STATES.get(level);
        if (state == null) return;
        var key = new ChunkKey(level.dimension().location().toString(), chunk.getPos().x, chunk.getPos().z);
        ChunkWritePlan plan = WallWorldgenPlanCache.peek(level, key);
        if (plan == null) {
            if (!state.inventoryReady || state.work.owners.contains(key) || state.doneHint.contains(key)) {
                if (state.work.owners.contains(key)) state.work.retry(key);
                requestPlanRead(level, state, key);
            }
            return;
        }
        var marker = chunk.getAttached(TerrainMarkers.PRODUCTION);
        if (marker == null && dismissEmpty(level, state, plan)) return;
        if (marker != null) WallPlanSupport.restoreFootings(chunk, plan, WallClearance.published(level));
        if (PublishedPlanPainter.preserveCompleted(level, FORCE_REPAIR.contains(key), marker, plan)
                && state.work.finish(key, plan.hash(), () -> WallWorldgenPlanCache.peek(level, key) == plan)) {
            HINTS.record(key);
            return;
        }
        state.work.retry(key);
    }

    private static boolean dismissEmpty(ServerLevel level, State state, ChunkWritePlan plan) {
        if (!plan.voxels().isEmpty()) return false;
        var key = plan.owner();
        if (!state.work.dismissEmpty(plan, () -> WallWorldgenPlanCache.peek(level, key) == plan)) return false;
        FORCE_REPAIR.remove(key);
        return true;
    }

    /** 卸载仅移出本轮候选。下一次加载会核实真实进度，跨刻游标自行核对区块实例。 */
    public static void onChunkUnloaded(ServerLevel level, ChunkKey key) {
        State state = STATES.get(level);
        if (state == null) return;
        state.work.unload(key);
    }

    /** 只处理当前已加载的漏建块，不向区块管理器发起生成请求。 */
    public static void drain(ServerLevel level) {
        if (level == null) return;
        State state = STATES.get(level);
        if (state == null || (state.active == null && state.work.pending.isEmpty())) return;
        // 重进时加载事件可能先于新版增补策略。等启动窗发布后再消费旧凭据。
        if (PrewarmProgress.isActive() && !PrewarmProgress.isPublished()) return;
        if (WholeStructureRemoval.awaitingConfiguration(level)) return;
        if (state.active == null && !state.work.beginRound()) return;
        // 空闲节流不取时钟；实际有工作才计完整回调，包含排队、落块、结案和放行。
        boolean measure = PEAK_TIMINGS;
        ChunkKey resumedOwner = measure && state.active != null ? state.active.key() : null;
        long tickStarted = measure ? System.nanoTime() : 0L;
        try {
            if (state.active != null) {
                advanceActive(level, state, System.nanoTime());
                return;
            }
            long startedAt = System.nanoTime();
            // 候选排序、查块和落块共用本刻额度，扫描到期时保留迭代位置。
            BooleanSupplier expired = () -> System.nanoTime() - startedAt >= DRAIN_BUDGET_NANOS;
            List<ChunkKey> candidates = nearestFirst(level, state, MAX_DRAIN_CHECKS, expired);
            long selectionNanos = BACKFILL_TIMINGS ? System.nanoTime() - startedAt : 0L;
            int inspected = state.work.candidates.inspect(candidates, expired, key -> tryStart(level, state, key));
            if (state.active != null) advanceActive(level, state, startedAt);
            if (!state.work.pending.isEmpty() && ++drainsSinceLog >= 200) {
                drainsSinceLog = 0;
                GreatWallMod.LOGGER.info("[GreatWall:施工] 长城补建进度 pending={} settled={} totalWritten={} alreadyBuilt={}",
                        state.work.pending.size(), state.work.completed.size(), TOTAL_BLOCKS.get(), ALREADY_BUILT.get());
            }
            if (BACKFILL_TIMINGS) {
                GreatWallMod.LOGGER.info("[GreatWall:耗时] WALL_BACKFILL_TIMING selectionUs={} totalUs={} candidates={} inspected={} pending={}",
                        selectionNanos / 1000, (System.nanoTime() - startedAt) / 1000,
                        candidates.size(), inspected, state.work.pending.size());
            }
        } finally {
            if (measure) recordDrainPeak(state, resumedOwner, System.nanoTime() - tickStarted);
        }
    }

    /** 区块和计划都已就绪才占用施工游标。缺项暂缓到下一轮，加载或发布后可提前唤醒。 */
    private static boolean tryStart(ServerLevel level, State state, ChunkKey key) {
        if (!state.work.pending.contains(key)) return false;
        LevelChunk chunk = level.getChunkSource().getChunkNow(key.x(), key.z());
        if (chunk == null) return false;
        var session = WallWorldgenPlanCache.readSession(level);
        ChunkWritePlan plan = session.get(key);
        if (plan == null) {
            requestPlanRead(level, state, key);
            return false;
        }
        if (plan.voxels().isEmpty() && (chunk.getAttached(TerrainMarkers.PRODUCTION) == null
                || WholeStructureRemoval.sanctuaries(level).intersects(
                key.x() * 16, key.z() * 16, key.x() * 16 + 16, key.z() * 16 + 16))) {
            // 补读和迟到的发布也会送来空计划。保护区外已有旧章的区块仍按修订流程处理。
            dismissEmpty(level, state, plan);
            return false;
        }
        var cursor = createSettlement(level, chunk, key, plan, state.additionsOnly.contains(key),
                () -> WallWorldgenPlanCache.isReadSessionCurrent(level, session)
                        && level.getChunkSource().getChunkNow(key.x(), key.z()) == chunk
                        && session.get(key) == plan);
        state.active = new ActiveBackfill(key, plan.hash(), cursor);
        return true;
    }

    private static void recordDrainPeak(State state, ChunkKey resumedOwner, long elapsed) {
        long samples = ++state.measuredDrainTicks;
        if (elapsed <= state.maxDrainNanos) return;
        state.maxDrainNanos = elapsed;
        GreatWallMod.LOGGER.info(
                "【长城单次 tick 补建耗时峰值】 WALL_BACKFILL_TICK_PEAK maxUs={} measuredTicks={} pending={} resumedOwner={}",
                elapsed / 1000, samples, state.work.pending.size(), resumedOwner);
    }

    /** 只有施工终态失败才消耗重试次数；区块卸载或换计划只撤销临时游标。 */
    private static void advanceActive(ServerLevel level, State state, long startedAt) {
        ActiveBackfill active = state.active;
        var cursor = active.cursor();
        ChunkKey key = active.key();
        var before = cursor.stage();
        int written = 0;
        try {
            WallBackfillSlice.advance(cursor, () -> System.nanoTime() - startedAt >= DRAIN_BUDGET_NANOS);
            if (cursor.stage() == WallSettlementCursor.Stage.CLOSED) {
                var result = cursor.result();
                written = result.written();
                TOTAL_BLOCKS.addAndGet(written);
                if (result.complete()) {
                    if (!state.work.finish(key, active.hash(), () -> active.current(level))) return;
                    FORCE_REPAIR.remove(key);
                    HINTS.record(key);
                    if (++state.repairs == 1 || state.repairs % 64 == 0) {
                        GreatWallMod.LOGGER.info("[GreatWall:施工] 已加载区块补建结案 repairs={} pending={} settled={}",
                                state.repairs, state.work.pending.size(), state.work.completed.size());
                    }
                } else {
                    recordBackfillFailure(level, state, active);
                }
            }
        } catch (RuntimeException failure) {
            GreatWallMod.LOGGER.warn("[GreatWall:施工] 补建事务异常 owner={},{}", key.x(), key.z(), failure);
            recordBackfillFailure(level, state, active);
        } finally {
            if (cursor.terminal()) {
                state.active = null;
            }
            if (BACKFILL_TIMINGS) {
                GreatWallMod.LOGGER.info("[GreatWall:耗时] WALL_BACKFILL_SLICE owner={},{} stage={}->{} writtenAtClose={} sliceUs={}",
                        key.x(), key.z(), before, cursor.stage(), written, (System.nanoTime() - startedAt) / 1000);
            }
        }
    }

    private static void recordBackfillFailure(ServerLevel level, State state, ActiveBackfill active) {
        var key = active.key();
        if (!state.work.recordFailure(key, active.hash(), () -> active.current(level))) return;
        GreatWallMod.LOGGER.warn("[GreatWall:施工] 补建重试耗尽，未记录完成 owner={},{} attempts={}",
                key.x(), key.z(), LoadedWallRepairs.MAX_ATTEMPTS);
    }

    /** 预热阶段先按计划登记墙体占地，使道路在实际落块前就能避让。 */
    public static WallRoadRecovery.Report seedRoadGuardFromPlans(ServerLevel level) {
        State state = level == null ? null : STATES.get(level);
        if (state == null) return new WallRoadRecovery.Report(0, 0, 0, 0, 0, 0, HINTS.readFailed());
        java.util.Set<ChunkKey> keys = new java.util.LinkedHashSet<>(state.work.pending);
        keys.addAll(state.work.owners);
        keys.addAll(state.work.completed.keys());
        keys.addAll(state.doneHint);
        // 已完工区块也需恢复保护；否则旧档漏墙列却能通过只看待办的检查。
        PlanStore store = planStore;
        var services = local.plaincraft.greatwall.lifecycle.WorldServices.find(level.getServer());
        return WallRoadRecovery.restore(keys, state.inventoryFailed || HINTS.readFailed(),
                key -> WallWorldgenPlanCache.get(level, key),
                key -> store == null ? null : store.read(key).orElse(null),
                plan -> WallWorldgenPlanCache.readSession(level).put(plan.owner(), plan),
                services == null || !services.productionFixture() ? null : services.structures(),
                done -> local.plaincraft.greatwall.lifecycle.PrewarmProgress.setSubProgress(
                        local.plaincraft.greatwall.lifecycle.PrewarmProgress.Stage.DONE, done, keys.size()), state.published);
    }

    /** 只在编译成功发布真实占地后留回执，最终确认可省去对同一实体的二次遍历。 */
    public static void publishStartupFootprint(ServerLevel level, ChunkWritePlan plan, StructurePlacementGuard structures) {
        State state = STATES.get(level);
        if (state == null) throw new IllegalStateException("施工会话已关闭");
        state.published.publish(ChunkPlanCompiler.outsideSanctuaries(plan, WholeStructureRemoval.sanctuaries(level)), structures);
    }

    private static WallSettlementCursor<BlockState> createSettlement(ServerLevel level, LevelChunk chunk,
            ChunkKey key, ChunkWritePlan plan, boolean additionsOnly, java.util.function.BooleanSupplier current) {
        // 强制重画请求必须保留到成功，否则暂停后会误用上一次完工证据。
        boolean forcedRepair = FORCE_REPAIR.contains(key);
        var existingMarker = chunk.getAttached(TerrainMarkers.PRODUCTION);
        boolean patch = additionsOnly && !forcedRepair;
        var previous = patch && existingMarker != null && existingMarker.complete()
                ? chunk.getAttached(TerrainMarkers.OWNERSHIP) : null;
        // 区块加载早于异步计划回读时，从结案入口补做一次实际接地保护。
        if (existingMarker != null) WallPlanSupport.restoreFootings(chunk, plan, WallClearance.published(level));
        return new WallSettlementCursor<>(plan, new WallSettlementCursor.Boundary<BlockState>() {
            private final java.util.concurrent.atomic.AtomicBoolean released = new java.util.concurrent.atomic.AtomicBoolean();
            private java.util.concurrent.CompletableFuture<WallPlanSupport.Prepared> preparation;
            private WallPlanSupport.Prepared prepared;
            private local.plaincraft.greatwall.lifecycle.WallChunkPublication publication;

            private boolean prepareData() {
                if (prepared != null) return true;
                if (preparation == null) {
                    preparation = java.util.concurrent.CompletableFuture.supplyAsync(() ->
                            WallPlanSupport.prepare(plan, () -> {
                                if (released.get()) throw new java.util.concurrent.CancellationException("补建准备已撤销");
                            }), IO);
                }
                if (!preparation.isDone()) return false;
                prepared = preparation.join();
                preparation = null;
                return true;
            }

            public boolean current() { return current.getAsBoolean(); }
            public boolean preserveCompleted() {
                return PublishedPlanPainter.preserveCompleted(level, forcedRepair, existingMarker, plan);
            }
            public void reuseCompleted() {
                ALREADY_BUILT.incrementAndGet();
                local.plaincraft.greatwall.lifecycle.WorldServices.onWallChunkReady(level, chunk, plan, prepared);
            }
            public boolean reuseCompleted(BooleanSupplier shouldYield) {
                if (!prepareData()) return false;
                if (!publish(shouldYield)) return false;
                ALREADY_BUILT.incrementAndGet();
                return true;
            }
            public void prepare() {
                WallPlanSupport.publishPlannedColumns(plan, null, prepared);
                // 先安装本版归属和未完成章，自有重画不会误记为玩家拆墙。
                WallPlanSupport.writeMarkers(chunk,plan,false,prepared);
            }
            public boolean prepare(BooleanSupplier shouldYield) {
                if (!prepareData()) return false;
                prepare();
                return true;
            }
            public PublishedPlanPainter.World<BlockState> world() {
                boolean initial = (existingMarker == null || !existingMarker.complete()) && !forcedRepair && !patch;
                return createSettlementWorld(level,chunk,key,plan,prepared,initial,patch,previous);
            }
            public boolean paint(BooleanSupplier batch) {
                try (var authorization = OwnershipMutations.beginOwnedWrite(key, plan.metadata().gateRevision())) {
                    return batch.getAsBoolean();
                }
            }
            public void publish() {
                local.plaincraft.greatwall.lifecycle.WorldServices.onWallChunkReady(level, chunk, plan, prepared);
            }
            public boolean publish(BooleanSupplier shouldYield) {
                if (publication == null) publication =
                        local.plaincraft.greatwall.lifecycle.WorldServices.wallChunkPublication(level, chunk, plan, prepared);
                return publication.advance(shouldYield);
            }
            public void release() {
                released.set(true);
                if (preparation != null) preparation.cancel(false);
                preparation = null;
                prepared = null;
                publication = null;
            }
        });
    }
    /** 世界适配仅搬读写边界，随机、更新标志、抽样回读和元数据次序保持原样。 */
    private static PublishedPlanPainter.World<BlockState> createSettlementWorld(ServerLevel level, LevelChunk chunk,
            ChunkKey key, ChunkWritePlan plan, WallPlanSupport.Prepared prepared, boolean initial,
            boolean patch, TerrainMarkers.Ownership previous) {
        var services=local.plaincraft.greatwall.lifecycle.WorldServices.find(level.getServer());
        boolean authored=services!=null&&services.productionFixture()
                &&local.plaincraft.greatwall.component.ImportedSiteGeometry.enabled(services.recipe());
        return new PublishedPlanPainter.World<BlockState>() {
            private int nextEntity;
            private final StructurePlacementGuard structures = WallClearance.published(level);
            private final WallFooting footing = initial && WallFooting.enabled(level) ? prepared.footing(chunk,
                    structures, WholeStructureRemoval.sanctuaries(level)) : null;
            private final WallClearance clearance = initial ? prepared.clearance(chunk,
                    WallClearance.published(level), WholeStructureRemoval.sanctuaries(level)) : null;
            public boolean validHeight(int y) { return !level.isOutsideBuildHeight(y); }
            public BlockState resolve(local.plaincraft.greatwall.model.WallTypes.BlockSpec spec) {
                return BlockCatalog.resolveState(spec);
            }
            public BlockState read(Point3i p) { return chunk.getBlockState(new BlockPos(p.x(),p.y(),p.z())); }
            public boolean preserve(Point3i p, BlockState state) {
                return patch && (previous != null && previous.mask().contains(p)
                        || OwnershipMutations.wasChanged(chunk, p) || !WallFooting.gap(state));
            }
            public boolean write(Point3i p,BlockState target) {
                // 高程已按自然地表冻结，普通建筑按计划覆盖，不能临时把墙抬到屋顶上。
                // 实物已冻结墙连接和楼梯形状；避免补建按临时邻居改形，发光方块仍触发原版光照更新。
                int flags=updateFlags(authored,target.getLightEmission());
                return level.setBlock(new BlockPos(p.x(),p.y(),p.z()),target,flags);
            }
            public void written(Point3i p,BlockState target,int count) {
                if ((count & 63) != 0) return;
                BlockState landed=read(p);
                if (landed != target) {
                    if (landed.isAir()) verifyMissing++; else verifyWrong++;
                    // 抽样发现未落地也必须保持未完成，不能只有告警却宣布建成。
                    throw new IllegalStateException("长城方块回读不一致: "+p);
                }
            }
            // 跨刻只保留需复核的实体坐标；普通墙体仍逐格校验写入结果。
            public boolean trackOnlyEntityPositions() { return true; }
            public Set<Point3i> trackedEntityPositions() { return prepared.entityPositions(); }
            public void finish(java.util.Set<Point3i> satisfied,boolean complete) {
                if (complete && footing != null) prepared.ground(chunk, structures, footing, this, () -> false);
                // 跨刻时实体位置可能已变；重试该块，不能把模板数据装到别的方块上。
                WallPlanSupport.requireCurrentEntityBlocks(chunk, plan, satisfied, prepared);
                WallPlanSupport.writeBlockEntities(chunk,plan,satisfied);
                WallPlanSupport.writeMarkers(chunk,plan,complete,prepared);
            }
            public boolean finish(java.util.Set<Point3i> satisfied, boolean complete, BooleanSupplier shouldYield) {
                if (complete && footing != null && !prepared.ground(chunk, structures, footing, this, shouldYield))
                    return false;
                if (complete && clearance != null && !clearance.advance(chunk, shouldYield)) return false;
                nextEntity = WallPlanSupport.writeBlockEntities(chunk, plan, satisfied, prepared, nextEntity,
                        16, shouldYield);
                if (nextEntity < plan.blockEntities().size() || shouldYield.getAsBoolean()) return false;
                WallPlanSupport.writeMarkers(chunk, plan, complete, prepared);
                return true;
            }
            public void failure(Point3i p,RuntimeException failure) {
                if (++unresolvableVoxels % 512 == 1) {
                    GreatWallMod.LOGGER.warn("[GreatWall:施工] 首次补建未完成，保留重试 owner={},{} pos={} 原因={}",
                            key.x(),key.z(),p,failure.toString());
                }
            }
        };
    }
    /** 旧配方保持原标志，新配方按冻结形状落块并唤醒光照相关邻居。 */
    static int updateFlags(boolean authored,int emission) {
        if(!authored)return net.minecraft.world.level.block.Block.UPDATE_CLIENTS;
        return net.minecraft.world.level.block.Block.UPDATE_CLIENTS|net.minecraft.world.level.block.Block.UPDATE_KNOWN_SHAPE
                |(emission>0?net.minecraft.world.level.block.Block.UPDATE_NEIGHBORS:0);
    }

    /** 距上次进度日志的扫描轮数。 */
    private static long drainsSinceLog;
    private static final BackfillHints HINTS = new BackfillHints(IO);
    /** 安装读取器时采用的存档目录。 */
    private static volatile java.nio.file.Path installedRoot;

    /** 带上原计划的标识，因为完工台账必须登记实际落块的版本。 */
    private record ActiveBackfill(ChunkKey key, String hash, WallSettlementCursor<BlockState> cursor) {
        boolean current(ServerLevel level) {
            var plan = WallWorldgenPlanCache.peek(level, key);
            return plan != null && hash.equals(plan.hash());
        }
    }

    private static final class State {
        final LoadedWallRepairs work;
        final Set<ChunkKey> additionsOnly = ConcurrentHashMap.newKeySet();
        final java.util.concurrent.atomic.AtomicInteger generated = new java.util.concurrent.atomic.AtomicInteger();

        State(java.util.function.Predicate<ChunkKey> loaded) {
            work = new LoadedWallRepairs(loaded);
        }

        final WallRoadRecovery.Published published = new WallRoadRecovery.Published();
        volatile boolean inventoryReady;
        /** 从完工提示恢复、等待区块加载后核验的记录。 */
        final Set<ChunkKey> doneHint = ConcurrentHashMap.newKeySet();
        ActiveBackfill active;
        int repairs;
        long measuredDrainTicks;
        long maxDrainNanos;
        boolean inventoryFailed;
    }

    /** 显式重绘时撤回指定范围内的完成记录，重新排队。 */
    public static int requeueAround(ServerLevel level, int centerChunkX, int centerChunkZ, int radiusChunks) {
        State state = level == null ? null : STATES.get(level);
        if (state == null) return 0;
        java.util.List<ChunkKey> back = new java.util.ArrayList<>();
        for (ChunkKey k : state.work.completed.keys()) {
            if (Math.abs(k.x() - centerChunkX) <= radiusChunks && Math.abs(k.z() - centerChunkZ) <= radiusChunks) {
                back.add(k);
            }
        }
        for (ChunkKey k : back) {
            FORCE_REPAIR.add(k);
            state.doneHint.remove(k);
            state.work.retry(k);
        }
        HINTS.forget(back);
        GreatWallMod.LOGGER.info("[GreatWall:S1C] WALL_REPAINT_REQUEUED chunks={} center={},{} radius={}",
                back.size(), centerChunkX, centerChunkZ, radiusChunks);
        return back.size();
    }
}
