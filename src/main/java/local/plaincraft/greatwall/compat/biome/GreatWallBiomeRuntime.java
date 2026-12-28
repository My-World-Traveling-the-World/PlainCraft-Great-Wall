package local.plaincraft.greatwall.compat.biome;

import java.util.List;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.component.BuildingLandmarks;
import local.plaincraft.greatwall.generation.CorridorIndex;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;

/**
 * 持有当前主世界会话的长城群系身份，并按归属区块发布走廊掩码。
 * 身份由数据包注册，掩码键包含会话、维度、配方、注册表代次及归属区块。
 * 生成线程读取已发布快照；要求必备掩码的入口在缺失时报告失败。
 */
public final class GreatWallBiomeRuntime {
    /** 本运行时写入的群系资源，也是注入器的目标身份。 */
    public static final ResourceLocation BIOME_ID =
            ResourceLocation.fromNamespaceAndPath("plaincraft_great_wall", "great_wall");
    /** 供数据包注入器使用的自有密度函数，使其匹配条件不成立。 */
    public static final ResourceLocation REGISTRATION_ZERO_ID =
            ResourceLocation.fromNamespaceAndPath("plaincraft_great_wall", "registration_zero");
    /** 同时携带群系身份和注入器的内置数据包。 */
    public static final ResourceLocation PACK_ID =
            ResourceLocation.fromNamespaceAndPath("plaincraft_great_wall", "great_wall_biome");

    private final UUID session;
    private final String dimension;
    private final String recipeHash;
    private final long registryEpoch;
    private final Executor owner;
    private final SanctuaryAvoidance sanctuaries;
    private final ConcurrentHashMap<Long, RouteBiomeMask> masks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> state = new ConcurrentHashMap<>();
    private final RouteBiomeTileCache sharedTiles = new RouteBiomeTileCache(256);
    /** 外圈区块只领取查询掩码，缓存淘汰不撤销墙体计划持有的窗口引用。 */
    private final LinkedHashMap<Long, RouteBiomeMask> queryMasks = new LinkedHashMap<>(16, 0.75f, true);
    private final RouteBiomeTileCache queryTiles = new RouteBiomeTileCache(256);
    private final IdentityHashMap<CorridorIndex, Integer> references = new IdentityHashMap<>();
    private CorridorIndex coverage;
    private long coverageRevision;

    private volatile Holder<Biome> holder;
    private Map<String, Holder<Biome>> buildings = Map.of();
    private BiomeResolver naturalBiomes;
    private final Map<Long, BuildingPaint> zones = new ConcurrentHashMap<>();

    record BuildingZone(Bounds bounds, Holder<Biome> biome) {}
    // 邻窗只发布了走廊时，空列表不能作为撤楼依据。只有本块施工计划能确认楼体去留。
    record BuildingPaint(List<BuildingZone> zones, BiomeResolver natural) {
        static final BuildingPaint UNPUBLISHED = new BuildingPaint(List.of(), null);
    }

    /** 只取本次世界实际注册的群系。缺失某个楼种时，楼体仍可沿用长城大群系。 */
    public synchronized void bindBuildings(Registry<Biome> registry) {
        bindBuildings(registry, (x, y, z, sampler) -> requireIdentity());
    }

    public synchronized void bindBuildings(Registry<Biome> registry, BiomeResolver natural) {
        naturalBiomes = Objects.requireNonNull(natural);
        var registered = new LinkedHashMap<String, Holder<Biome>>();
        for (var name : BuildingLandmarks.names()) {
            var key = ResourceKey.create(Registries.BIOME, BIOME_ID.withPath(name));
            registry.getHolder(key).ifPresent(value -> registered.put(name, value));
        }
        buildings = Map.copyOf(registered);
    }

    BuildingPaint buildingPaint(RouteBiomeMask.MaskKey key) {
        return zones.getOrDefault(((long) key.ownerX() << 32) | (key.ownerZ() & 0xffffffffL), BuildingPaint.UNPUBLISHED);
    }

    public GreatWallBiomeRuntime(UUID session, String dimension, String recipeHash, long registryEpoch,
                                 Executor owner) {
        this(session, dimension, recipeHash, registryEpoch, owner, SanctuaryAvoidance.none());
    }

    public GreatWallBiomeRuntime(UUID session, String dimension, String recipeHash, long registryEpoch,
                                 Executor owner, SanctuaryAvoidance sanctuaries) {
        this.session = Objects.requireNonNull(session, "session");
        this.dimension = Objects.requireNonNull(dimension, "dimension");
        this.recipeHash = Objects.requireNonNull(recipeHash, "recipeHash");
        this.registryEpoch = registryEpoch;
        this.owner = Objects.requireNonNull(owner, "owner");
        this.sanctuaries = Objects.requireNonNull(sanctuaries);
        if (!Level.OVERWORLD.location().toString().equals(dimension)) {
            throw new IllegalArgumentException("Great Wall biome identity is overworld-only: " + dimension);
        }
    }

    public UUID session() { return session; }
    SanctuaryAvoidance sanctuaries() { return sanctuaries; }
    public String dimension() { return dimension; }
    public String recipeHash() { return recipeHash; }
    public long registryEpoch() { return registryEpoch; }
    /** 只有有效窗口集合改变才要求已加载区块重新核对群系。 */
    public synchronized long coverageRevision() { return coverageRevision; }
    public synchronized Map<String, Object> diagnostics() {
        var result = new java.util.HashMap<>(state);
        var tiles = sharedTiles.stats();
        result.put("mask-tiles-compiled", tiles.compiled());
        result.put("mask-tiles-reused", tiles.reused());
        result.put("mask-tiles-retained", tiles.retained());
        result.put("query-masks-retained", queryMasks.size());
        result.put("query-tiles-compiled", queryTiles.stats().compiled());
        result.put("query-tiles-reused", queryTiles.stats().reused());
        result.put("published-corridors", references.size());
        result.put("coverage-revision", coverageRevision);
        return Map.copyOf(result);
    }

    /** 本会话是否已绑定解析后的群系持有者。 */
    public boolean identityBound() { return holder != null; }

    /** 记录数据包是否启用，实际启用状态由调用方核对。 */
    public void markPackEnabled(boolean enabled) {
        state.put(enabled ? "pack-enabled" : "pack-disabled", true);
    }

    /** 绑定当前注册表代次解析出的群系持有者，调用方负责保证其来源。 */
    public synchronized void bindIdentity(Holder<Biome> resolved) {
        Objects.requireNonNull(resolved, "resolved");
        if (state.containsKey("closed")) throw new WallFailure(FailureCode.CLOSED, "biome runtime closed");
        var previous = holder;
        if (previous != null && previous != resolved) {
            throw new WallFailure(FailureCode.RECIPE_MISMATCH, "biome identity rebound with a different holder");
        }
        holder = resolved;
        state.put("identity-bound", true);
    }

    public Holder<Biome> requireIdentity() {
        var current = holder;
        if (current == null) {
            throw new WallFailure(FailureCode.UNSUPPORTED_ADAPTER,
                    "Great Wall biome identity is not bound; the biome data pack is missing or disabled");
        }
        return current;
    }

    /** 在所属线程编译并首次发布归属区块掩码，重复发布由显式刷新入口处理。 */
    public synchronized RouteBiomeMask publish(ChunkKey owner, PlanWindow plans, int writeRadius) {
        requirePublishOwner(owner);
        return publishMask(owner, CorridorIndex.prepare(plans, dimension), writeRadius);
    }

    /** 植被与群系共享同一份走廊，避免每个区块重复提取保护盒。 */
    public synchronized RouteBiomeMask publishPrepared(ChunkKey owner, CorridorIndex corridor, int writeRadius) {
        requirePublishOwner(owner);
        return publishMask(owner, corridor, writeRadius);
    }

    /** 远段定高可重编接缝区块，按区块替换不可变保护快照并保留单份租约。 */
    public synchronized RouteBiomeMask refreshPrepared(ChunkWritePlan plan, CorridorIndex corridor, int writeRadius) {
        var owner = plan.owner();
        var mask = refreshPrepared(owner, corridor, writeRadius);
        if (buildings.isEmpty()) return mask;
        int x = owner.x() * 16, z = owner.z() * 16;
        var parts = new java.util.ArrayList<BuildingZone>();
        for (var entry : plan.metadata().realizedStates().entrySet()) {
            var building = corridor.building(entry.getKey());
            if (building == null || entry.getValue() == DecayState.BURIED) continue;
            for (var zone : building.zones()) {
                var b = zone.bounds();
                var biome = buildings.get(zone.name());
                if (biome != null && b.minX() < x + 16 && b.maxXExclusive() > x
                        && b.minZ() < z + 16 && b.maxZExclusive() > z) parts.add(new BuildingZone(b, biome));
            }
        }
        long key = ownerKey(owner);
        var paint = new BuildingPaint(List.copyOf(parts), naturalBiomes);
        if (!paint.equals(zones.put(key, paint))) coverageRevision++;
        return mask;
    }

    public synchronized RouteBiomeMask refreshPrepared(ChunkKey owner, CorridorIndex corridor, int writeRadius) {
        requirePublishOwner(owner);
        var mask = RouteBiomeMask.compilePrepared(key(owner), corridor, writeRadius,
                owner.x() * 16, owner.z() * 16, sharedTiles);
        var previousMask = masks.put(ownerKey(owner), mask);
        queryMasks.remove(ownerKey(owner));
        replaceReference(previousMask, mask);
        state.merge("masks-published", 1L, (previous, one) -> ((Long) previous) + (Long) one);
        return mask;
    }

    private void requirePublishOwner(ChunkKey owner) {
        Objects.requireNonNull(owner, "owner");
        if (state.containsKey("closed")) throw new WallFailure(FailureCode.CLOSED, "biome runtime closed");
        if (!owner.dimension().equals(dimension)) {
            throw new IllegalArgumentException("foreign dimension mask publish: " + owner.dimension());
        }
    }

    private RouteBiomeMask publishMask(ChunkKey owner, CorridorIndex corridor, int writeRadius) {
        var mask = RouteBiomeMask.compilePrepared(key(owner), corridor, writeRadius,
                owner.x() * 16, owner.z() * 16, sharedTiles);
        if (masks.putIfAbsent(ownerKey(owner), mask) != null) {
            throw new WallFailure(FailureCode.MISSING_FEATURES_PLAN,
                    "FEATURES owner already holds a biome mask " + owner);
        }
        queryMasks.remove(ownerKey(owner));
        replaceReference(null, mask);
        state.merge("masks-published", 1L, (previous, one) -> ((Long) previous) + (Long) one);
        return mask;
    }

    private RouteBiomeMask.MaskKey key(ChunkKey owner) {
        return new RouteBiomeMask.MaskKey(session, dimension, recipeHash, registryEpoch, owner.x(), owner.z());
    }

    /**
     * 按全部有效窗口回答群系查询。外扩区块不必持有墙体施工计划，
     * 同一归属的空掩码也不能遮住相邻窗口；没有覆盖时不编译空圈。
     */
    public synchronized Optional<RouteBiomeMask> find(ChunkKey owner) {
        if (!owner.dimension().equals(dimension) || closed()) return Optional.empty();
        if (references.isEmpty()) return Optional.empty();
        if (coverage == null) coverage = CorridorIndex.combine(dimension, List.copyOf(references.keySet()));
        long packed = ownerKey(owner);
        var own = masks.get(packed);
        if (own != null && own.corridor() == coverage) return Optional.of(own);
        int minX = owner.x() * 16, minZ = owner.z() * 16;
        int growth = RouteBiomeMask.BIOME_GROWTH;
        if (own == null && !coverage.intersects(new Bounds(minX - growth, Integer.MIN_VALUE, minZ - growth,
                minX + 16 + growth, Integer.MAX_VALUE, minZ + 16 + growth))) return Optional.empty();
        var mask = queryMasks.get(packed);
        if (mask == null) {
            mask = RouteBiomeMask.compilePrepared(key(owner), coverage, own == null ? 0 : own.writeRadius(),
                    minX, minZ, queryTiles);
            queryMasks.put(packed, mask);
            if (queryMasks.size() > 256) queryMasks.pollFirstEntry();
        }
        return Optional.of(mask);
    }

    /** 写入入口要求掩码已经发布，缺失时报告明确失败。 */
    public RouteBiomeMask require(ChunkKey owner) {
        return find(owner).orElseThrow(() -> new WallFailure(FailureCode.MISSING_FEATURES_PLAN,
                "missing biome mask for FEATURES owner " + owner));
    }

    public synchronized void release(ChunkKey owner) {
        if (!dimension.equals(owner.dimension())) return;
        if (zones.remove(ownerKey(owner)) != null) coverageRevision++;
        replaceReference(masks.remove(ownerKey(owner)), null);
    }

    /** 只有窗口集合改变才撤销派生缓存；共享窗口的一份租约释放无需重建空间索引。 */
    private void replaceReference(RouteBiomeMask previous, RouteBiomeMask replacement) {
        var old = previous == null ? null : previous.corridor();
        var next = replacement == null ? null : replacement.corridor();
        if (old == next) return;
        boolean changed = false;
        if (old != null) {
            int remaining = references.get(old) - 1;
            if (remaining == 0) { references.remove(old); changed = true; }
            else references.put(old, remaining);
        }
        if (next != null) {
            changed |= !references.containsKey(next);
            references.merge(next, 1, Integer::sum);
        }
        if (changed) {
            coverageRevision++;
            queryMasks.clear();
            coverage = null;
            queryTiles.clear();
        }
    }
    public int leases() { return masks.size(); }
    public boolean closed() { return state.containsKey("closed"); }

    /** 停止接受发布，再由所属执行器清理掩码和群系持有者。 */
    public synchronized CompletableFuture<Void> closeAsync() {
        if (state.putIfAbsent("closed", true) == null) {
            state.put("closed-at", System.nanoTime());
        }
        var done = new CompletableFuture<Void>();
        owner.execute(() -> {
            synchronized (this) {
                masks.clear();
                zones.clear();
                buildings = Map.of();
                naturalBiomes = null;
                references.clear();
                queryMasks.clear();
                coverage = null;
                sharedTiles.clear();
                queryTiles.clear();
                holder = null;
                state.put("drained", true);
            }
            done.complete(null);
        });
        return done;
    }

    private static long ownerKey(ChunkKey owner) {
        return ((long) owner.x() << 32) | (owner.z() & 0xFFFFFFFFL);
    }

    /** 仅用于输出运行时诊断信息。 */
    public List<String> describe() {
        return List.of("session=" + session, "dimension=" + dimension, "epoch=" + registryEpoch,
                "masks=" + masks.size(), "identityBound=" + identityBound());
    }

    /** 返回本运行时写入群系的注册表键。 */
    public static ResourceKey<Biome> biomeKey() {
        return ResourceKey.create(net.minecraft.core.registries.Registries.BIOME, BIOME_ID);
    }
}
