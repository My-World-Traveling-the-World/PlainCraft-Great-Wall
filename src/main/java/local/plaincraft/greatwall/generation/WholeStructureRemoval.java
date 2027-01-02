package local.plaincraft.greatwall.generation;

import com.mojang.serialization.Codec;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.compat.road.WallRoadGuard;
import local.plaincraft.greatwall.compat.biome.GreatWallBiomeWriter;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import local.plaincraft.greatwall.model.StructureRemoval;
import local.plaincraft.greatwall.model.WallTypes.Bounds;
import local.plaincraft.greatwall.persistence.StructureRemovalStore;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerWorldEvents;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.StructureStart;

/**
 * 普通结构按整座身份取消。已经落块的构件分刻清理，未加载部分由存档记录和区块加载事件续办。
 * 保护发布只置脏标记，生成线程只登记结构及取消回执，两处都不等待磁盘或天然列采样。
 */
public final class WholeStructureRemoval {
    private static final ConcurrentHashMap<ServerLevel, State> STATES = new ConcurrentHashMap<>();
    private static final AttachmentType<Set<String>> CLEARED = AttachmentRegistry.createPersistent(
            ResourceLocation.fromNamespaceAndPath("plaincraft_great_wall", "cleared_structures"),
            Codec.STRING.listOf().xmap(Set::copyOf, List::copyOf));
    private static final long TICK_BUDGET_NANOS = 2_000_000L;

    private WholeStructureRemoval() {}

    public static void register() {
        ServerWorldEvents.LOAD.register((server, level) -> {
            var services = WorldServices.find(server);
            if (Level.OVERWORLD.equals(level.dimension()) && services != null && services.productionFixture()) {
                STATES.put(level, new State(level));
            }
        });
        ServerChunkEvents.CHUNK_LOAD.register((level, chunk) -> {
            var state = STATES.get(level);
            if (state != null) state.loaded(chunk);
        });
        ServerChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> {
            var state = STATES.get(level);
            if (state != null) state.loaded.remove(chunk.getPos().toLong(), chunk);
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var state = STATES.get(server.overworld());
            if (state != null) state.tick();
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            var state = STATES.remove(server.overworld());
            if (state != null) state.close();
        });
    }

    /** 与正式选线共用同一个圣域快照，避免生成线程重新读取可选模组。 */
    public static void configure(ServerLevel level, SanctuaryAvoidance sanctuary) {
        var state = STATES.get(level);
        if (state == null) return;
        state.sanctuary = sanctuary;
        state.configured = true;
        state.dirty.set(true);
    }

    public static void protectionPublished(ServerLevel level) {
        var state = STATES.get(level);
        if (state != null) state.dirty.set(true);
    }

    /** 旧档可能在准备世界前就收到加载事件。等实际布局冻结后再补读施工计划。 */
    static boolean awaitingConfiguration(ServerLevel level) {
        var state = STATES.get(level);
        return state != null && !state.configured;
    }

    /** 生成、回填和景观共用选线时已冻结的布局，工作线程不读取外部存档。 */
    public static SanctuaryAvoidance sanctuaries(ServerLevel level) {
        var state = STATES.get(level);
        return state == null ? SanctuaryAvoidance.none() : state.sanctuary;
    }

    /** 在任何构件落块前决定整座去留，四边跨区块的切片使用同一个结构身份。 */
    public static boolean suppress(WorldGenLevel world, StructureStart start, ChunkPos owner) {
        var state = STATES.get(world.getLevel());
        if (state == null || !start.isValid()) return false;
        var removal = state.describe(start);
        // 当前切片属于正在装饰的区块。生成区域内其他区块可能只允许读取结构起点。
        ChunkAccess chunk = world.getChunk(owner.x, owner.z);
        boolean blocked = state.blocked(removal, chunk);
        state.observe(removal, blocked);
        if (!blocked) return false;
        // FEATURES 尚未开始写这座结构，此块可直接确认已取消，避免以后清理原生地形。
        if (!chunk.getPersistedStatus().isOrAfter(ChunkStatus.FEATURES)) markCleared(chunk, removal.id() + "@unplaced");
        return true;
    }

    /** 部分原版构件在放置时校正高度，回传其最终构件范围。 */
    public static void placed(ServerLevel level, StructureStart start) {
        var state = STATES.get(level);
        if (state != null && start.isValid()) state.observe(state.describe(start));
    }

    private static boolean cleared(ChunkAccess chunk, StructureRemoval removal) {
        var done = chunk.getAttached(CLEARED);
        return done != null && (done.contains(removal.id() + "@unplaced") || done.contains(removal.receipt()));
    }

    private static void markCleared(ChunkAccess chunk, String id) {
        var old = chunk.getAttached(CLEARED);
        if (old != null && old.contains(id)) return;
        var done = new HashSet<String>();
        if (old != null) done.addAll(old);
        done.add(id);
        chunk.setAttached(CLEARED, Set.copyOf(done));
        chunk.setUnsaved(true);
    }

    private record Work(StructureRemoval removal, long chunk) {}

    /** 生成线程已经看到的相交证据随整座结构移交，主线程接手时该区块可能尚未加载。 */
    record Observation(StructureRemoval removal, boolean confirmed) {
        Observation merge(Observation other) {
            return new Observation(removal.merge(other.removal), confirmed || other.confirmed);
        }
    }

    /** 整座决定由任一真实构件触发，不能用跨空地或跨高度的总包围盒代替构件。 */
    static boolean intersectsProtectedPieces(StructureRemoval removal,
            java.util.function.Predicate<Bounds> protectedArea) {
        for (var piece : removal.pieces()) if (protectedArea.test(piece)) return true;
        return false;
    }

    /** 生成时仅检查本块的四格群系列。服务端加载复查时由调用方提供已加载区块表。 */
    static boolean intersectsBiome(StructureRemoval removal, ChunkPos owner, WallRoadGuard.BiomeColumn columns) {
        for (var piece : removal.pieces()) {
            if (owner != null) {
                int x0 = Math.max(piece.minX(), owner.getMinBlockX());
                int z0 = Math.max(piece.minZ(), owner.getMinBlockZ());
                int x1 = Math.min(piece.maxXExclusive(), owner.getMaxBlockX() + 1);
                int z1 = Math.min(piece.maxZExclusive(), owner.getMaxBlockZ() + 1);
                if (x0 >= x1 || z0 >= z1) continue;
                piece = new Bounds(x0, piece.minY(), z0, x1, piece.maxYExclusive(), z1);
            }
            if (WallRoadGuard.biomeExcludesStructure(piece, columns)) return true;
        }
        return false;
    }

    private static final class State implements AutoCloseable {
        private final ServerLevel level;
        private final StructureRemovalStore store;
        private final ConcurrentHashMap<String, Observation> observed = new ConcurrentHashMap<>();
        private final AtomicBoolean dirty = new AtomicBoolean();
        private final Map<Long, LevelChunk> loaded = new HashMap<>();
        private final ArrayDeque<Work> pending = new ArrayDeque<>();
        private final Set<Work> queued = new HashSet<>();
        private final ArrayDeque<StructureRemoval> scheduling = new ArrayDeque<>();
        private final Map<Long, CompletableFuture<java.util.Optional<CompoundTag>>> reads = new HashMap<>();
        private final ArrayDeque<ChunkPos> origins = new ArrayDeque<>();
        private final Set<Long> requestedOrigins = new HashSet<>();
        private final java.util.concurrent.ExecutorService terrain = java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, "pgw-structure-cleanup");
            thread.setDaemon(true);
            return thread;
        });
        private volatile SanctuaryAvoidance sanctuary = SanctuaryAvoidance.none();
        private volatile boolean configured;
        private Iterator<Observation> checking = java.util.Collections.emptyIterator();
        // 分刻迭代器在下一轮发布前可能长期驻留。只保留坐标，不能借快照继续持有已卸载区块。
        private Iterator<Long> scanning = java.util.Collections.emptyIterator();
        private Iterator<Long> schedulingChunks = java.util.Collections.emptyIterator();
        private StructureRemoval schedulingRemoval;
        private Work active;
        private LevelChunk activeChunk;
        private NaturalStructureCleanup cleanup;
        private final Map<Work, Long> retryAt = new HashMap<>();

        private State(ServerLevel level) {
            this.level = level;
            store = level.getDataStorage().computeIfAbsent(StructureRemovalStore.FACTORY, "greatwall_removed_structures");
        }

        private StructureRemoval describe(StructureStart start) {
            return StructureRemovalSource.describe(level.registryAccess(), start);
        }

        private void observe(StructureRemoval removal) {
            observe(removal, false);
        }

        private void observe(StructureRemoval removal, boolean confirmed) {
            observed.merge(removal.id(), new Observation(removal, confirmed), Observation::merge);
        }

        private boolean blocked(StructureRemoval removal, ChunkAccess owner) {
            if (!configured || sanctuary.intersects(removal.bounds())) return false;
            var previous = observed.get(removal.id());
            if ((previous != null && previous.confirmed()) || store.contains(removal.id())) return true;
            var services = WorldServices.find(level.getServer());
            if (services == null) return false;
            // 已发布的墙体三维占地覆盖整座建筑，无需逐块读取世界。
            if (intersectsProtectedPieces(removal, services.structures()::intersects)) return true;
            var runtime = services.biomeRuntime();
            if (runtime == null || runtime.closed() || !runtime.identityBound()) return false;
            var identity = runtime.requireIdentity();
            return intersectsBiome(removal, owner == null ? null : owner.getPos(), (x, z, minY, maxY) -> {
                var chunk = owner == null ? loaded.get(ChunkPos.asLong(x >> 4, z >> 4)) : owner;
                return chunk != null && GreatWallBiomeWriter.intersectsPaintedBiome(
                        chunk, x, z, minY, maxY, identity);
            });
        }

        private void loaded(LevelChunk chunk) {
            loaded.put(chunk.getPos().toLong(), chunk);
            inspect(chunk);
            for (var removal : store.inChunk(chunk.getPos().x, chunk.getPos().z)) enqueue(removal, chunk);
        }

        private void inspect(LevelChunk chunk) {
            for (var start : chunk.getAllStarts().values()) if (start.isValid()) observe(describe(start));
            for (var references : chunk.getAllReferences().values()) {
                for (long origin : references) {
                    var pos = new ChunkPos(origin);
                    var nativeChunk = level.getChunkSource().getChunkNow(pos.x, pos.z);
                    if (nativeChunk != null) {
                        for (var start : nativeChunk.getAllStarts().values()) if (start.isValid()) observe(describe(start));
                    } else if (requestedOrigins.add(origin)) {
                        origins.add(pos);
                    }
                }
            }
        }

        /** 直接异步读起点 NBT，不能为了拆楼而强制生成或同步加载远处区块。 */
        private void readOrigins(long deadline) {
            var done = reads.entrySet().iterator();
            while (done.hasNext() && System.nanoTime() < deadline) {
                var entry = done.next();
                if (!entry.getValue().isDone()) continue;
                try {
                    var tag = entry.getValue().join();
                    if (tag.isPresent()) {
                        var starts = tag.get().getCompound("structures").getCompound("starts");
                        for (var key : starts.getAllKeys()) {
                            var saved = starts.getCompound(key);
                            if ("INVALID".equals(saved.getString("id"))) continue;
                            var type = level.registryAccess().registryOrThrow(Registries.STRUCTURE)
                                    .get(ResourceLocation.parse(saved.getString("id")));
                            if (type == null) throw new IllegalArgumentException("结构类型不在当前注册表中 " + key);
                            var removal = StructureRemovalSource.fromTag(saved, type::adjustBoundingBox);
                            if (removal != null) observe(removal);
                        }
                    }
                } catch (RuntimeException error) {
                    // 失败可在下一次加载或发布时重试，不能伪装成无建筑，也不能挡住整条长城。
                    GreatWallMod.LOGGER.warn("[GreatWall] WALL_STRUCTURE_ORIGIN_READ_FAILED origin={}",
                            new ChunkPos(entry.getKey()), error);
                }
                // 只合并在途请求。后加载的远端构件可能首次提供群系相交证据。
                requestedOrigins.remove(entry.getKey());
                done.remove();
            }
            while (reads.size() < 4 && !origins.isEmpty()) {
                var pos = origins.removeFirst();
                reads.put(pos.toLong(), level.getChunkSource().chunkMap.read(pos));
            }
        }

        private void enqueue(StructureRemoval removal, LevelChunk chunk) {
            if (sanctuary.intersects(removal.bounds())
                    || !removal.intersectsChunk(chunk.getPos().x, chunk.getPos().z)
                    || cleared(chunk, removal)) return;
            var work = new Work(removal, chunk.getPos().toLong());
            if (queued.add(work)) pending.add(work);
        }

        private void tick() {
            if (!configured) return;
            long deadline = System.nanoTime() + TICK_BUDGET_NANOS;
            readOrigins(deadline);
            if (!scanning.hasNext() && dirty.getAndSet(false)) {
                scanning = List.copyOf(loaded.keySet()).iterator();
            }
            while (System.nanoTime() < deadline && scanning.hasNext()) {
                var chunk = loaded.get(scanning.next());
                if (chunk != null) inspect(chunk);
            }
            if (!checking.hasNext()) checking = observed.values().iterator();
            while (System.nanoTime() < deadline && checking.hasNext()) {
                var observation = checking.next();
                var removal = observation.removal();
                if (blocked(removal, null) && store.add(removal)) {
                    removal = store.get(removal.id());
                    GreatWallMod.LOGGER.info("[GreatWall] WALL_STRUCTURE_CANCELLED id={} bounds={} pieces={}",
                            removal.id(), removal.bounds(), removal.pieces().size());
                    scheduling.add(removal);
                }
                // 先发布整座决定，再移交登记。期间合并的新构件留到下一轮。
                observed.remove(removal.id(), observation);
            }
            while (System.nanoTime() < deadline) {
                if (!schedulingChunks.hasNext()) {
                    schedulingRemoval = scheduling.poll();
                    if (schedulingRemoval == null) break;
                    schedulingChunks = List.copyOf(loaded.keySet()).iterator();
                }
                if (schedulingChunks.hasNext()) {
                    var chunk = loaded.get(schedulingChunks.next());
                    if (chunk != null) enqueue(schedulingRemoval, chunk);
                }
            }
            try {
                while (System.nanoTime() < deadline) {
                    if (active == null) {
                        int checks = pending.size();
                        while (checks-- > 0 && System.nanoTime() < deadline) {
                            var next = pending.removeFirst();
                            if (level.getGameTime() < retryAt.getOrDefault(next, 0L)) pending.addLast(next);
                            else {
                                active = next;
                                break;
                            }
                        }
                        if (active == null) return;
                    }
                    var chunk = loaded.get(active.chunk());
                    if (chunk == null || sanctuary.intersects(active.removal().bounds())
                            || cleared(chunk, active.removal())) {
                        finish();
                        continue;
                    }
                    if (activeChunk != chunk) {
                        if (cleanup != null) cleanup.close();
                        cleanup = null;
                        activeChunk = chunk;
                    }
                    if (cleanup == null) cleanup = new NaturalStructureCleanup(level, chunk, active.removal(), terrain);
                    if (!cleanup.advance(level, chunk, active.removal(), () -> System.nanoTime() >= deadline)) return;
                    markCleared(chunk, active.removal().receipt());
                    GreatWallMod.LOGGER.info("[GreatWall] WALL_STRUCTURE_REMOVED id={} chunk={} changed={}",
                            active.removal().id(), chunk.getPos(), cleanup.changed());
                    finish();
                }
            } catch (RuntimeException error) {
                GreatWallMod.LOGGER.error("[GreatWall] WALL_STRUCTURE_CLEANUP_RETRY work={}", active, error);
                if (cleanup != null) cleanup.close();
                cleanup = null;
                activeChunk = null;
                retryAt.put(active, level.getGameTime() + 100);
                pending.addLast(active);
                active = null;
            }
        }

        private void finish() {
            if (cleanup != null) cleanup.close();
            cleanup = null;
            activeChunk = null;
            queued.remove(active);
            retryAt.remove(active);
            active = null;
        }

        @Override public void close() {
            if (cleanup != null) cleanup.close();
            terrain.shutdownNow();
            for (var read : reads.values()) read.cancel(false);
            loaded.clear();
            pending.clear();
            scheduling.clear();
            observed.clear();
        }
    }
}
