package local.plaincraft.greatwall.generation;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.model.WallTypes.ChunkWritePlan;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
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
    /** 没有可续建工作时节流，避免每 tick 重扫候选队列。 */
    private static final int DRAIN_INTERVAL_TICKS = 10;
    /** 仅实际施工失败才占重试次数。 */
    private static final int MAX_ATTEMPTS = 3;

    /** 计划先落盘再发布。重开后从同一存档补读尚未进入缓存的计划。 */
    public interface PlanStore {
        java.util.Optional<ChunkWritePlan> read(ChunkKey owner) throws java.io.IOException;

        void write(ChunkWritePlan plan) throws java.io.IOException;
    }

    private static volatile PlanStore planStore;
    private static final AtomicLong PERSISTED = new AtomicLong();
    private static final AtomicLong PERSIST_FAILURES = new AtomicLong();

    /** 切换存档时一并更换计划读取器和完工提示，避免沿用上一世界的记录。 */
    public static void installIfAbsent(java.nio.file.Path greatWallRoot) {
        if (planStore != null && greatWallRoot.equals(installedRoot)) return;
        flushDone();
        var evidence = local.plaincraft.greatwall.persistence.ChunkEvidenceStore
                .production(greatWallRoot.resolve("evidence"));
        install(new PlanStore() {
            @Override public java.util.Optional<ChunkWritePlan> read(ChunkKey owner) throws java.io.IOException {
                return evidence.readPlan(owner);
            }
            @Override public void write(ChunkWritePlan plan) throws java.io.IOException {
                evidence.persistPlan(plan);
            }
        });
        installedRoot = greatWallRoot;
        loadDone(greatWallRoot);
        GreatWallMod.LOGGER.info("[GreatWall:S1C] WALL_BACKFILL_STORE_INSTALLED root={}", greatWallRoot);
    }

    /** 盘点磁盘计划，恢复在当前会话加载事件之前就已生成的区块。 */
    public static int seedFromDisk(ServerLevel level, java.nio.file.Path greatWallRoot) {
        State state = STATES.computeIfAbsent(level, ignored -> new State());
        int added = 0;
        var evidence = greatWallRoot.resolve("evidence");
        String dimension = level.dimension().location().toString();
        // 完工提示只由主世界长城写入，没有维度字段；即使计划目录丢了也保留已施工线索。
        if (level.dimension().equals(net.minecraft.world.level.Level.OVERWORLD)) {
            for (String token : DONE) {
                int split = token.indexOf('_');
                if (split <= 0) continue;
                try {
                    state.doneHint.add(new ChunkKey(dimension, Integer.parseInt(token.substring(0, split)),
                            Integer.parseInt(token.substring(split + 1))));
                } catch (NumberFormatException ignored) {
                    // 不把非法坐标伪造成某个区块。
                }
            }
        }
        try {
            var store = local.plaincraft.greatwall.persistence.ChunkEvidenceStore.production(evidence);
            for (ChunkKey key : store.planOwners(dimension)) {
                state.knownOwners.add(key);
                if (state.completed.contains(key) || state.doneHint.contains(key)) continue;
                if (state.pending.add(key)) added++;
            }
            state.inventoryReady = true;
            state.inventoryFailed = false;
        } catch (java.io.IOException | java.nio.file.DirectoryIteratorException unreadable) {
            state.inventoryReady = false;
            state.inventoryFailed = true;
            GreatWallMod.LOGGER.warn("[GreatWall:S1C] WALL_BACKFILL_SEED_FAILED 无法盘点长城计划 root={} reason={}",
                    evidence, unreadable.toString());
        }
        state.total = Math.max(state.total, state.completed.size() + state.pending.size());
        GreatWallMod.LOGGER.info("[GreatWall:S1C] WALL_BACKFILL_SEEDED pending={} added={} settled={}",
                state.pending.size(), added, state.completed.size());
        return added;
    }

    /** 超时后释放区块票，待建任务留在队列。 */
    private static final long REQUEST_GIVE_UP_NANOS = 90_000_000_000L;
    /** 体素施工使用软预算；单次原版更新和实体结案不能从中间打断。 */
    private static final long DRAIN_BUDGET_NANOS = 4_000_000L;
    /** 同时持有的区块票上限。 */
    private static final int MAX_DRAIN_REQUESTS = 8;
    /** 每轮最多检查的区块数。 */
    private static final int MAX_DRAIN_CHECKS = 64;
    /** 延迟放行道路时的最长等待时间。 */
    private static final long GATE_DEFER_LIMIT_NANOS = 600_000_000_000L;
    /** 持有至施工结案，避免区块在请求与落块之间卸载。 */
    private static final net.minecraft.server.level.TicketType<String> BACKFILL_TICKET =
            net.minecraft.server.level.TicketType.create("greatwall_s1c_backfill",
                    java.util.Comparator.<String>naturalOrder());

    private record StartupRequest(net.minecraft.world.level.ChunkPos pos, String ticketId, long requestedAt) {}

    /** 仅发出请求，后续轮询已加载区块。服务端线程等待区块会阻塞生成所需的回调。 */
    private static StartupRequest requestChunk(ServerLevel level, ChunkKey key, String ticketId) {
        var access = (local.plaincraft.greatwall.mixin.TerrainChunkAccess) level.getChunkSource();
        var pos = new net.minecraft.world.level.ChunkPos(key.x(), key.z());
        int fullTicketLevel = net.minecraft.server.level.ChunkLevel.byStatus(
                net.minecraft.world.level.chunk.status.ChunkStatus.FULL);
        try {
            access.greatwall$distanceManager().addTicket(BACKFILL_TICKET, pos, fullTicketLevel, ticketId);
        } catch (RuntimeException cannotTicket) {
            return null;
        }
        try {
            access.greatwall$request(key.x(), key.z(),
                    net.minecraft.world.level.chunk.status.ChunkStatus.FULL, true);
            return new StartupRequest(pos, ticketId, System.nanoTime());
        } catch (RuntimeException cannotRequest) {
            releaseTicket(level, pos, ticketId);
            return null;
        }
    }

    /** 请求失败和正常结案都走同一释放路径。 */
    private static void releaseTicket(ServerLevel level, net.minecraft.world.level.ChunkPos pos,
            String ticketId) {
        try {
            ((local.plaincraft.greatwall.mixin.TerrainChunkAccess) level.getChunkSource())
                    .greatwall$distanceManager()
                    .removeTicket(BACKFILL_TICKET, pos,
                            net.minecraft.server.level.ChunkLevel.byStatus(
                                    net.minecraft.world.level.chunk.status.ChunkStatus.FULL), ticketId);
        } catch (RuntimeException alreadyGone) {
            // 世界关闭时距离管理器可能已清理票据。
        }
    }

    private static void releaseDrainRequest(ServerLevel level, State state, ChunkKey key) {
        StartupRequest done = state.requests.remove(key);
        if (done != null) releaseTicket(level, done.pos(), done.ticketId());
    }

    /** 去重覆盖从提交到主线程接收的整个窗口，避免同一计划重复读盘。 */
    private static void requestPlanRead(ServerLevel level, State state, ChunkKey key) {
        PlanStore store = planStore;
        if (store == null) return;
        var session = WallWorldgenPlanCache.readSession(level);
        var ticket = session.beginRead(key);
        if (ticket == null) return;
        try {
            IO.execute(() -> {
                ChunkWritePlan loaded = readPlan(store, key);
                try {
                    level.getServer().execute(() -> {
                        // 回到服务器线程后验证原会话与存储，不能借回调重新创建已卸载的状态。
                        boolean current = STATES.get(level) == state && planStore == store
                                && WallWorldgenPlanCache.isReadSessionCurrent(level, session);
                        if (session.finishRead(key, ticket, current ? loaded : null)) {
                            state.knownOwners.add(key);
                            state.pending.add(key);
                            state.candidates.ready(key);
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

    private static ChunkWritePlan readPlan(PlanStore store, ChunkKey key) {
        try {
            return store.read(key).orElse(null);
        } catch (java.io.IOException | RuntimeException failure) {
            GreatWallMod.LOGGER.warn("[GreatWall:施工] 读取施工计划失败 owner={},{} 原因={}",
                    key.x(), key.z(), failure.toString());
            return null;
        }
    }

    /** 多人时按玩家平均位置排序，无人时按队列顺序检查自然加载的区块。 */
    private static List<ChunkKey> nearestFirst(ServerLevel level, State state, int limit) {
        var players = level.players();
        if (players.isEmpty()) return state.candidates.next(state.pending, limit, false, 0, 0);
        double cx = 0.0D;
        double cz = 0.0D;
        for (var player : players) {
            cx += player.getX();
            cz += player.getZ();
        }
        cx /= players.size();
        cz /= players.size();
        return state.candidates.next(state.pending, limit, true, cx, cz);
    }

    /** 启动阶段只处理内存中的区块，区块源尚未开始逐刻推进。返回实际写入的方块数。 */
    public static int paintPendingAtStartup(ServerLevel level) {
        State state = STATES.get(level);
        if (state == null || state.pending.isEmpty()) return 0;
        final int total = state.pending.size();
        local.plaincraft.greatwall.lifecycle.PrewarmProgress.setStage(
                local.plaincraft.greatwall.lifecycle.PrewarmProgress.Stage.BACKFILL);
        local.plaincraft.greatwall.lifecycle.PrewarmProgress.setSubProgress(
                local.plaincraft.greatwall.lifecycle.PrewarmProgress.Stage.BACKFILL, 0, total);
        int painted = 0;
        int written = 0;
        long voxels = 0L;
        long startedAt = System.nanoTime();
        for (ChunkKey key : List.copyOf(state.pending)) {
            try {
                LevelChunk chunk = level.getChunkSource().getChunkNow(key.x(), key.z());
                if (chunk == null) continue;
                if (WallWorldgenPlanCache.get(level, key) == null) {
                    // 重开后计划可能只在磁盘上，交给异步读取和后续逐刻施工。
                    requestPlanRead(level, state, key);
                    continue;
                }
                Sweep sweep = settle(level, chunk, key);
                var plan = WallWorldgenPlanCache.get(level, key);
                if (plan != null) voxels += plan.voxels().size();
                if (sweep.status() != Status.SETTLED) continue;
                written += sweep.written();
                markDone(key);
                state.pending.remove(key);
                state.candidates.ready(key);
                state.completed.record(key, sweep.planHash());
                painted++;
            } catch (RuntimeException failed) {
                // 保留待建状态，进入世界后重试。
            }
        }
        local.plaincraft.greatwall.lifecycle.PrewarmProgress.setSubProgress(
                local.plaincraft.greatwall.lifecycle.PrewarmProgress.Stage.BACKFILL,
                total - state.pending.size(), total);
        GreatWallMod.LOGGER.info("[GreatWall:S1C] WALL_BACKFILL_STARTUP_DONE painted={} written={} voxels={} pending={} elapsedMs={}",
                painted, written, voxels, state.pending.size(),
                (System.nanoTime() - startedAt) / 1_000_000L);
        return written;
    }


    /** 首次建档尚无完工提示文件。 */
    private static void loadDone(java.nio.file.Path greatWallRoot) {
        doneFile = greatWallRoot.resolve("backfilled.txt");
        DONE.clear();
        doneReadFailed = false;
        if (java.nio.file.Files.notExists(doneFile)) return;
        try {
            for (String line : java.nio.file.Files.readAllLines(doneFile)) {
                if (line != null && !line.isBlank()) DONE.add(line.trim());
            }
            GreatWallMod.LOGGER.info("[GreatWall:S1C] WALL_BACKFILL_DONE_LOADED chunks={}", DONE.size());
        } catch (java.io.IOException | RuntimeException unreadable) {
            doneReadFailed = true;
            GreatWallMod.LOGGER.warn("[GreatWall:S1C] WALL_BACKFILL_DONE_LOAD_FAILED reason={}",
                    unreadable.toString());
        }
    }

    /** 完工后追加恢复提示；真正的完成证据仍然是区块的持久完成章。 */
    private static void markDone(ChunkKey key) {
        String token = key.x() + "_" + key.z();
        if (!DONE.add(token)) return;
        synchronized (DONE_WRITE_LOCK) {
            if (doneFile == null) return;
            DONE_BUFFER.add(token);
            if (DONE_BUFFER.size() >= DONE_FLUSH_THRESHOLD) {
                flushDoneLocked();
            }
        }
    }

    /** 批量追加完工提示，避免每完成一个区块就同步打开一次文件。 */
    private static void flushDoneLocked() {
        java.nio.file.Path file = doneFile;
        if (file == null || DONE_BUFFER.isEmpty()) return;
        String text = String.join(System.lineSeparator(), DONE_BUFFER) + System.lineSeparator();
        try {
            java.nio.file.Files.writeString(file, text,
                    java.nio.charset.StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            DONE_BUFFER.clear();
        } catch (java.io.IOException | RuntimeException unwritable) {
            if (DONE_PENDING.incrementAndGet() % 64 == 1) {
                GreatWallMod.LOGGER.warn("[GreatWall:S1C] WALL_BACKFILL_DONE_WRITE_FAILED batch={} reason={}",
                        DONE_BUFFER.size(), unwritable.toString());
            }
        }
    }

    /** 停服或切换存档前强制写完内存中的完工提示。 */
    private static void flushDone() {
        synchronized (DONE_WRITE_LOCK) {
            flushDoneLocked();
        }
    }

    public static void install(PlanStore store) {
        planStore = store;
    }

    /** 先取得持久确认再发布；临时 IO 只重试三次，避免无限卡住整个编译窗口。 */
    public static void persist(ChunkWritePlan plan) {
        java.util.Objects.requireNonNull(plan, "施工计划不能为空");
        PlanStore store = planStore;
        if (store == null) throw new IllegalStateException("长城计划存储未安装，禁止发布未落盘计划");
        for (int attempt = 1; attempt <= 3; attempt++) {
            // 取消不是磁盘故障；保留中断位，让会话清理仍能识别关闭请求。
            if (Thread.currentThread().isInterrupted()) {
                throw new java.util.concurrent.CancellationException("长城计划持久化已取消");
            }
            try {
                store.write(plan);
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
    /** 仅显式重绘命令可以绕过区块的持久完成章。 */
    private static final Set<ChunkKey> FORCE_REPAIR = ConcurrentHashMap.newKeySet();

    /** 先撤销在途读盘和新施工的资格，游标和区块票据归服务端线程释放。 */
    public static void retire(ServerLevel level) {
        WallWorldgenPlanCache.invalidate(level);
        State state = STATES.remove(level);
        if (state == null) return;
        level.getServer().execute(() -> {
            if (state.active != null) state.active.cursor().cancel();
            for (StartupRequest request : state.requests.values()) {
                releaseTicket(level, request.pos(), request.ticketId());
            }
        });
    }

    public static void clearAll() {
        STATES.keySet().forEach(WallBodyBackfill::retire);
        FORCE_REPAIR.clear();
        synchronized (DONE_WRITE_LOCK) {
            flushDoneLocked();
            DONE.clear();
            DONE_BUFFER.clear();
            doneFile = null;
        }
        doneReadFailed = false;
        installedRoot = null;
        planStore = null;
        gateDeferredAtNanos = 0L;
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
            ChunkKey key = entry.getKey();
            state.knownOwners.add(key);
            if (state.completed.matches(key, entry.getValue())) continue;
            boolean replaced = state.completed.forget(key);
            if (!replaced && DONE.contains(key.x() + "_" + key.z())
                    && level.getChunkSource().getChunkNow(key.x(), key.z()) == null) {
                // 未加载的旧完工区块等自然加载验证，不为重新核对强拉整条旧走廊。
                state.doneHint.add(key);
            } else {
                state.doneHint.remove(key);
                if (state.pending.add(key)) added++;
                state.candidates.ready(key);
            }
        }
        state.total = Math.max(state.total, state.completed.size() + state.pending.size());
        GreatWallMod.LOGGER.info("[GreatWall:施工] 新计划入队 added={} pending={} 同会话完工={} 待加载复核={}",
                added, state.pending.size(), state.completed.size(), state.doneHint.size());
    }

    /** 世界生成阶段报告未完工，直接入队。 */
    public static void enqueueUnfinished(ServerLevel level, ChunkKey key) {
        State state = STATES.get(level);
        if (state == null) return;
        state.knownOwners.add(key);
        state.completed.forget(key);
        state.doneHint.remove(key);
        state.pending.add(key);
        state.candidates.ready(key);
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

    /** 加载事件只排队；区块完成章必须在实际施工入口按当前计划哈希验证。 */
    public static void onChunkLoaded(ServerLevel level, ChunkKey key) {
        if (level == null || key == null) return;
        State state = STATES.get(level);
        if (state == null || state.settling.contains(key)) return;
        ChunkWritePlan plan = WallWorldgenPlanCache.get(level, key);
        if (plan != null && state.completed.matches(key, plan.hash())) return;
        if (state.doneHint.remove(key) || plan != null) state.pending.add(key);
        if (plan != null) state.candidates.ready(key);
        // 完整盘点后普通地形区块无需查盘；真实墙块即使耗尽过本轮施工重试，下次加载仍可再试。
        boolean mayHavePlan = !state.inventoryReady || state.knownOwners.contains(key) || state.pending.contains(key);
        if (plan == null && mayHavePlan && (!state.completed.contains(key) || state.pending.contains(key))) {
            requestPlanRead(level, state, key);
        }
    }

    /** 续建时不重排候选；缺区块仍由异步请求负责，不能在 tick 内等待。 */
    public static void drain(ServerLevel level) {
        if (level == null) return;
        State state = STATES.get(level);
        if (state == null) return;
        // 空闲节流不取时钟；实际有工作才计完整回调，包含排队、落块、结案和放行。
        boolean measure = PEAK_TIMINGS && (state.active != null
                || state.tick + 1 >= DRAIN_INTERVAL_TICKS && (!state.pending.isEmpty() || !state.requests.isEmpty()));
        ChunkKey resumedOwner = measure && state.active != null ? state.active.key() : null;
        long tickStarted = measure ? System.nanoTime() : 0L;
        try {
            if (state.active != null) {
                advanceActive(level, state, System.nanoTime());
                openGateIfDrained(level, state);
                return;
            }
            if (++state.tick < DRAIN_INTERVAL_TICKS) return;
            state.tick = 0;
            pollDrainRequests(level, state);
            if (state.pending.isEmpty()) {
                openGateIfDrained(level, state);
                return;
            }

            long startedAt = System.nanoTime();
            List<ChunkKey> candidates = nearestFirst(level, state, MAX_DRAIN_CHECKS);
            long selectionNanos = BACKFILL_TIMINGS ? System.nanoTime() - startedAt : 0L;
            // 选择开销单独计时，否则大队列选候选超时会导致每一轮都不检查区块。
            long scanStartedAt = System.nanoTime();
            boolean mayLoadChunks = FORCE_LOAD.get() && !level.players().isEmpty();
            int inspected = state.candidates.inspect(candidates,
                    () -> System.nanoTime() - scanStartedAt >= DRAIN_BUDGET_NANOS,
                    key -> tryStart(level, state, key, mayLoadChunks));
            if (state.active != null) advanceActive(level, state, scanStartedAt);
            if (!state.pending.isEmpty() && ++drainsSinceLog >= 200) {
                drainsSinceLog = 0;
                GreatWallMod.LOGGER.info("[GreatWall:施工] 长城补建进度 pending={} settled={} totalWritten={} alreadyBuilt={}",
                        state.pending.size(), state.completed.size(), TOTAL_BLOCKS.get(), ALREADY_BUILT.get());
            }
            if (BACKFILL_TIMINGS) {
                GreatWallMod.LOGGER.info("[GreatWall:耗时] WALL_BACKFILL_TIMING selectionUs={} totalUs={} candidates={} inspected={} pending={}",
                        selectionNanos / 1000, (System.nanoTime() - startedAt) / 1000,
                        candidates.size(), inspected, state.pending.size());
            }
            openGateIfDrained(level, state);
        } finally {
            if (measure) recordDrainPeak(state, resumedOwner, System.nanoTime() - tickStarted);
        }
    }

    /** 区块和计划都已就绪才占用施工游标。缺项暂缓到下一轮，加载或发布后可提前唤醒。 */
    private static boolean tryStart(ServerLevel level, State state, ChunkKey key, boolean mayLoadChunks) {
        LevelChunk chunk = level.getChunkSource().getChunkNow(key.x(), key.z());
        if (chunk == null) {
            if (mayLoadChunks && state.requests.size() < MAX_DRAIN_REQUESTS
                    && !state.requests.containsKey(key)) {
                StartupRequest request = requestChunk(level, key, "drain");
                if (request != null) state.requests.put(key, request);
            }
            return false;
        }
        var session = WallWorldgenPlanCache.readSession(level);
        ChunkWritePlan plan = session.get(key);
        if (plan == null) {
            requestPlanRead(level, state, key);
            return false;
        }
        var cursor = createSettlement(level, chunk, key, plan,
                () -> WallWorldgenPlanCache.isReadSessionCurrent(level, session)
                        && level.getChunkSource().getChunkNow(key.x(), key.z()) == chunk
                        && session.get(key) == plan);
        state.settling.add(key);
        state.active = new ActiveBackfill(key, plan.hash(), cursor);
        return true;
    }

    private static void recordDrainPeak(State state, ChunkKey resumedOwner, long elapsed) {
        long samples = ++state.measuredDrainTicks;
        if (elapsed <= state.maxDrainNanos) return;
        state.maxDrainNanos = elapsed;
        GreatWallMod.LOGGER.info(
                "【长城单次 tick 补建耗时峰值】 WALL_BACKFILL_TICK_PEAK maxUs={} measuredTicks={} pending={} resumedOwner={}",
                elapsed / 1000, samples, state.pending.size(), resumedOwner);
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
                    state.completed.record(key, active.hash());
                    state.pending.remove(key);
                    state.attempts.remove(key);
                    FORCE_REPAIR.remove(key);
                    markDone(key);
                    // 已有进展时下一 tick 可选新块；只有等区块或读盘时才节流。
                    state.tick = DRAIN_INTERVAL_TICKS - 1;
                    if (state.pending.isEmpty()) {
                        GreatWallMod.LOGGER.info("[GreatWall:施工] 长城补建队列已处理完，本会话完工区块={}", state.completed.size());
                    }
                } else {
                    recordBackfillFailure(state, key);
                }
            }
        } catch (RuntimeException failure) {
            GreatWallMod.LOGGER.warn("[GreatWall:施工] 补建事务异常 owner={},{}", key.x(), key.z(), failure);
            recordBackfillFailure(state, key);
        } finally {
            if (cursor.terminal()) {
                state.active = null;
                state.settling.remove(key);
                // 请求来的区块保留票据直到结案；自然加载的区块在续建时复核身份。
                releaseDrainRequest(level, state, key);
            }
            if (BACKFILL_TIMINGS) {
                GreatWallMod.LOGGER.info("[GreatWall:耗时] WALL_BACKFILL_SLICE owner={},{} stage={}->{} writtenAtClose={} sliceUs={}",
                        key.x(), key.z(), before, cursor.stage(), written, (System.nanoTime() - startedAt) / 1000);
            }
        }
    }

    private static void recordBackfillFailure(State state, ChunkKey key) {
        if (state.attempts.merge(key, 1, Integer::sum) < MAX_ATTEMPTS) return;
        state.pending.remove(key);
        state.attempts.remove(key);
        GreatWallMod.LOGGER.warn("[GreatWall:施工] 补建重试耗尽，未记录完成 owner={},{} attempts={}",
                key.x(), key.z(), MAX_ATTEMPTS);
    }

    /** 释放超时请求持有的区块票。 */
    private static void pollDrainRequests(ServerLevel level, State state) {
        if (state.requests.isEmpty()) return;
        for (var iterator = state.requests.entrySet().iterator(); iterator.hasNext(); ) {
            var entry = iterator.next();
            if (System.nanoTime() - entry.getValue().requestedAt() < REQUEST_GIVE_UP_NANOS) continue;
            releaseTicket(level, entry.getValue().pos(), entry.getValue().ticketId());
            iterator.remove();
        }
    }

    /** 预热阶段先按计划登记墙体占地，使道路在实际落块前就能避让。 */
    public static WallRoadRecovery.Report seedRoadGuardFromPlans(ServerLevel level) {
        State state = level == null ? null : STATES.get(level);
        if (state == null) return new WallRoadRecovery.Report(0, 0, 0, 0, 0, 0, doneReadFailed);
        java.util.Set<ChunkKey> keys = new java.util.LinkedHashSet<>(state.pending);
        keys.addAll(state.completed.keys());
        keys.addAll(state.doneHint);
        // 已完工区块也需恢复保护；否则旧档漏墙列却能通过只看待办的检查。
        PlanStore store = planStore;
        var services = local.plaincraft.greatwall.lifecycle.WorldServices.find(level.getServer());
        return WallRoadRecovery.restore(keys, state.inventoryFailed || doneReadFailed,
                key -> WallWorldgenPlanCache.get(level, key),
                key -> store == null ? null : store.read(key).orElse(null),
                plan -> WallWorldgenPlanCache.put(level, plan),
                services == null || !services.productionFixture() ? null : services.structures(),
                done -> local.plaincraft.greatwall.lifecycle.PrewarmProgress.setSubProgress(
                        local.plaincraft.greatwall.lifecycle.PrewarmProgress.Stage.DONE, done, keys.size()), state.published);
    }

    /** 只在编译成功发布真实占地后留回执，最终确认可省去对同一实体的二次遍历。 */
    public static void publishStartupFootprint(ServerLevel level, ChunkWritePlan plan, StructurePlacementGuard structures) {
        State state = STATES.get(level);
        if (state == null) throw new IllegalStateException("施工会话已关闭");
        state.published.publish(plan, structures);
    }

    /** 本世界待建和施工中的区块都已清空。 */
    public static boolean complete(ServerLevel level) {
        State state = level == null ? null : STATES.get(level);
        return state != null && state.pending.isEmpty() && state.settling.isEmpty();
    }

    public static int pending(ServerLevel level) {
        State state = level == null ? null : STATES.get(level);
        return state == null ? 0 : state.pending.size();
    }

    /** 需要延迟放行时记录开始时间。 */
    private static volatile long gateDeferredAtNanos;

    /** 将等待道路放行的工作交给后续施工轮询。 */
    public static void deferGateToDrain(ServerLevel level) {
        gateDeferredAtNanos = System.nanoTime();
        GreatWallMod.LOGGER.info("[GreatWall:S1C] WALL_BACKFILL_DEFERRED 施工完成后放行道路 pending={}", pending(level));
    }

    /** 施工完成或等待超时时放行。 */
    private static void openGateIfDrained(ServerLevel level, State state) {
        long deferredAt = gateDeferredAtNanos;
        if (deferredAt == 0L) return;
        boolean drained = state.pending.isEmpty() && state.settling.isEmpty();
        if (!drained && System.nanoTime() - deferredAt < GATE_DEFER_LIMIT_NANOS) return;
        gateDeferredAtNanos = 0L;
        long elapsedMs = (System.nanoTime() - deferredAt) / 1_000_000L;
        if (!drained) {
            GreatWallMod.LOGGER.error("[GreatWall:S1C] WALL_BACKFILL_DRAIN_TIMEOUT pending={} "
                    + "elapsedMs={} 走廊尚未完工，已超时放行道路",
                    state.pending.size(), elapsedMs);
        }
        local.plaincraft.greatwall.lifecycle.PrewarmProgress.finish(true);
        GreatWallMod.LOGGER.info("[GreatWall:S1C] WALL_BACKFILL_COMPLETE 已放行道路 pending={} elapsedMs={}",
                state.pending.size(), elapsedMs);
    }
    private enum Status { SETTLED, PENDING }

    private record Sweep(Status status, int written, String planHash) {
    }

    private static Sweep settle(ServerLevel level, LevelChunk chunk, ChunkKey key) {
        ChunkWritePlan plan = WallWorldgenPlanCache.get(level, key);
        if (plan == null) {
            // 计划异步预取中，保留待建状态。
            return new Sweep(Status.PENDING, 0, null);
        }
        var result = createSettlement(level, chunk, key, plan, () -> true).runAll();
        if (result.complete()) FORCE_REPAIR.remove(key);
        return new Sweep(result.complete() ? Status.SETTLED : Status.PENDING, result.written(), plan.hash());
    }

    private static WallSettlementCursor<BlockState> createSettlement(ServerLevel level, LevelChunk chunk,
            ChunkKey key, ChunkWritePlan plan, java.util.function.BooleanSupplier current) {
        // 强制重画请求必须保留到成功，否则暂停后会误用上一次完工证据。
        boolean forcedRepair = FORCE_REPAIR.contains(key);
        var existingMarker = chunk.getAttached(TerrainMarkers.PRODUCTION);
        return new WallSettlementCursor<>(plan, new WallSettlementCursor.Boundary<BlockState>() {
            public boolean current() { return current.getAsBoolean(); }
            public boolean preserveCompleted() {
                return existingMarker != null && PublishedPlanPainter.preserveCompleted(forcedRepair,
                        existingMarker.complete(),existingMarker.planHash(),plan.hash());
            }
            public void reuseCompleted() {
                ALREADY_BUILT.incrementAndGet();
                WallPlanSupport.markPlannedColumns(plan);
                local.plaincraft.greatwall.lifecycle.WorldServices.onWallChunkReady(level, chunk, plan);
            }
            public void prepare() {
                WallPlanSupport.markPlannedColumns(plan);
                // 强制修复先撤销旧完成章，后续实体失败不得留下旧成功证据。
                if (existingMarker != null && existingMarker.complete()) WallPlanSupport.writeMarkers(chunk,plan,false);
            }
            public PublishedPlanPainter.World<BlockState> world() {
                return createSettlementWorld(level,chunk,key,plan);
            }
            public void publish() {
                local.plaincraft.greatwall.lifecycle.WorldServices.onWallChunkReady(level, chunk, plan);
            }
        });
    }
    /** 世界适配仅搬读写边界，随机、更新标志、抽样回读和元数据次序保持原样。 */
    private static PublishedPlanPainter.World<BlockState> createSettlementWorld(ServerLevel level, LevelChunk chunk,
            ChunkKey key, ChunkWritePlan plan) {
        var services=local.plaincraft.greatwall.lifecycle.WorldServices.find(level.getServer());
        boolean authored=services!=null&&services.productionFixture()
                &&local.plaincraft.greatwall.component.ImportedSiteGeometry.enabled(services.recipe());
        return new PublishedPlanPainter.World<BlockState>() {
            public boolean validHeight(int y) { return !level.isOutsideBuildHeight(y); }
            public BlockState resolve(local.plaincraft.greatwall.model.WallTypes.BlockSpec spec) {
                return BlockCatalog.resolveState(spec);
            }
            public BlockState read(Point3i p) { return chunk.getBlockState(new BlockPos(p.x(),p.y(),p.z())); }
            public boolean write(Point3i p,BlockState target) {
                // 规划已经负责结构避让；首次施工按计划覆盖漏检建筑，沿用服务端高度/光照与客户端更新。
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
            // 跨 tick 只保留需复核的实体坐标；普通墙体仍逐格校验写入结果。
            public boolean trackOnlyEntityPositions() { return true; }
            public void finish(java.util.Set<Point3i> satisfied,boolean complete) {
                // 跨 tick 时实体位置可能已变；重试该块，不能把模板数据装到别的方块上。
                WallPlanSupport.requireCurrentEntityBlocks(chunk, plan, satisfied);
                WallPlanSupport.writeBlockEntities(chunk,plan,satisfied);
                WallPlanSupport.writeMarkers(chunk,plan,complete);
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
    /** 是否允许为已进入主世界的玩家主动请求施工区块。 */
    private static final java.util.concurrent.atomic.AtomicBoolean FORCE_LOAD =
            new java.util.concurrent.atomic.AtomicBoolean(Boolean.parseBoolean(
                    System.getProperty("greatwall.backfillForceLoad", "true")));
    /** 完工提示按 x_z 逐行保存，重开后以实际区块完成章为准。 */
    private static final java.util.Set<String> DONE = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 完工台账按批次追加，降低施工线程的同步文件 I/O 次数。 */
    private static final int DONE_FLUSH_THRESHOLD = 64;
    private static final Object DONE_WRITE_LOCK = new Object();
    private static final java.util.Set<String> DONE_BUFFER = new java.util.LinkedHashSet<>();
    private static volatile java.nio.file.Path doneFile;
    private static volatile boolean doneReadFailed;
    /** 安装读取器时采用的存档目录。 */
    private static volatile java.nio.file.Path installedRoot;
    private static final java.util.concurrent.atomic.AtomicInteger DONE_PENDING = new java.util.concurrent.atomic.AtomicInteger();

    /** 带上原计划的标识，因为完工台账必须登记实际落块的版本。 */
    private record ActiveBackfill(ChunkKey key, String hash, WallSettlementCursor<BlockState> cursor) {}

    private static final class State {
        final Set<ChunkKey> pending = ConcurrentHashMap.newKeySet();
        final BackfillCandidateSelection candidates = new BackfillCandidateSelection();
        final Set<ChunkKey> knownOwners = ConcurrentHashMap.newKeySet();
        final WallRoadRecovery.Published published = new WallRoadRecovery.Published();
        volatile boolean inventoryReady;
        /** 从完工提示恢复、等待区块加载后核验的记录。 */
        final Set<ChunkKey> doneHint = ConcurrentHashMap.newKeySet();
        final BackfillCompletions completed = new BackfillCompletions();
        final Set<ChunkKey> settling = ConcurrentHashMap.newKeySet();
        final Map<ChunkKey, Integer> attempts = new ConcurrentHashMap<>();
        /** 主动申请的区块票据。 */
        final Map<ChunkKey, StartupRequest> requests = new ConcurrentHashMap<>();
        ActiveBackfill active;
        int tick;
        int total;
        long measuredDrainTicks;
        long maxDrainNanos;
        boolean inventoryFailed;
    }

    /** 显式重绘时撤回指定范围内的完成记录，重新排队。 */
    public static int requeueAround(ServerLevel level, int centerChunkX, int centerChunkZ, int radiusChunks) {
        State state = level == null ? null : STATES.get(level);
        if (state == null) return 0;
        java.util.List<ChunkKey> back = new java.util.ArrayList<>();
        for (ChunkKey k : state.completed.keys()) {
            if (Math.abs(k.x() - centerChunkX) <= radiusChunks && Math.abs(k.z() - centerChunkZ) <= radiusChunks) {
                back.add(k);
            }
        }
        for (ChunkKey k : back) {
            state.completed.forget(k);
            state.pending.add(k);
            FORCE_REPAIR.add(k);
            DONE.remove(k.x() + "_" + k.z());
        }
        java.nio.file.Path file = doneFile;
        if (file != null) {
            try {
                java.nio.file.Files.write(file, DONE, java.nio.charset.StandardCharsets.UTF_8);
            } catch (java.io.IOException | RuntimeException unwritable) {
                GreatWallMod.LOGGER.warn("[GreatWall:S1C] WALL_REPAINT_LEDGER_FAILED reason={}", unwritable.toString());
            }
        }
        GreatWallMod.LOGGER.info("[GreatWall:S1C] WALL_REPAINT_REQUEUED chunks={} center={},{} radius={}",
                back.size(), centerChunkX, centerChunkZ, radiusChunks);
        return back.size();
    }
}
