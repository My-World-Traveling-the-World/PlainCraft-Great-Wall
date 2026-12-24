package local.plaincraft.greatwall.compat.biome;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import local.plaincraft.greatwall.generation.CorridorIndex;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;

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
    private final ConcurrentHashMap<Long, RouteBiomeMask> masks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> state = new ConcurrentHashMap<>();
    private final RouteBiomeTileCache sharedTiles = new RouteBiomeTileCache(256);

    private volatile Holder<Biome> holder;

    public GreatWallBiomeRuntime(UUID session, String dimension, String recipeHash, long registryEpoch,
                                 Executor owner) {
        this.session = Objects.requireNonNull(session, "session");
        this.dimension = Objects.requireNonNull(dimension, "dimension");
        this.recipeHash = Objects.requireNonNull(recipeHash, "recipeHash");
        this.registryEpoch = registryEpoch;
        this.owner = Objects.requireNonNull(owner, "owner");
        if (!Level.OVERWORLD.location().toString().equals(dimension)) {
            throw new IllegalArgumentException("Great Wall biome identity is overworld-only: " + dimension);
        }
    }

    public UUID session() { return session; }
    public String dimension() { return dimension; }
    public String recipeHash() { return recipeHash; }
    public long registryEpoch() { return registryEpoch; }
    public Map<String, Object> diagnostics() {
        var result = new java.util.HashMap<>(state);
        var tiles = sharedTiles.stats();
        result.put("mask-tiles-compiled", tiles.compiled());
        result.put("mask-tiles-reused", tiles.reused());
        result.put("mask-tiles-retained", tiles.retained());
        return Map.copyOf(result);
    }

    /** 本会话是否已绑定解析后的群系持有者。 */
    public boolean identityBound() { return holder != null; }

    /** 记录数据包是否启用，实际启用状态由调用方核对。 */
    public void markPackEnabled(boolean enabled) {
        state.put(enabled ? "pack-enabled" : "pack-disabled", true);
    }

    /** 绑定当前注册表代次解析出的群系持有者，调用方负责保证其来源。 */
    public void bindIdentity(Holder<Biome> resolved) {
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
    public RouteBiomeMask publish(ChunkKey owner, PlanWindow plans, int writeRadius) {
        requirePublishOwner(owner);
        return publishMask(owner, CorridorIndex.prepare(plans, dimension), writeRadius);
    }

    /** 植被与群系共享同一份走廊，避免每个区块重复提取保护盒。 */
    public RouteBiomeMask publishPrepared(ChunkKey owner, CorridorIndex corridor, int writeRadius) {
        requirePublishOwner(owner);
        return publishMask(owner, corridor, writeRadius);
    }

    /** 远段定高可重编接缝区块，按区块替换不可变保护快照并保留单份租约。 */
    public RouteBiomeMask refreshPrepared(ChunkKey owner, CorridorIndex corridor, int writeRadius) {
        requirePublishOwner(owner);
        var mask = RouteBiomeMask.compilePrepared(key(owner), corridor, writeRadius,
                owner.x() * 16, owner.z() * 16, sharedTiles);
        masks.put(ownerKey(owner), mask);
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
        state.merge("masks-published", 1L, (previous, one) -> ((Long) previous) + (Long) one);
        return mask;
    }

    private RouteBiomeMask.MaskKey key(ChunkKey owner) {
        return new RouteBiomeMask.MaskKey(session, dimension, recipeHash, registryEpoch, owner.x(), owner.z());
    }

    /** 查询已发布掩码，维度不符或尚未发布时返回空结果。 */
    public Optional<RouteBiomeMask> find(ChunkKey owner) {
        if (!owner.dimension().equals(dimension)) return Optional.empty();
        return Optional.ofNullable(masks.get(ownerKey(owner)));
    }

    /** 写入入口要求掩码已经发布，缺失时报告明确失败。 */
    public RouteBiomeMask require(ChunkKey owner) {
        return find(owner).orElseThrow(() -> new WallFailure(FailureCode.MISSING_FEATURES_PLAN,
                "missing biome mask for FEATURES owner " + owner));
    }

    public void release(ChunkKey owner) { masks.remove(ownerKey(owner)); }
    public int leases() { return masks.size(); }
    public boolean closed() { return state.containsKey("closed"); }

    /** 停止接受发布，再由所属执行器清理掩码和群系持有者。 */
    public CompletableFuture<Void> closeAsync() {
        if (state.putIfAbsent("closed", true) == null) {
            state.put("closed-at", System.nanoTime());
        }
        var done = new CompletableFuture<Void>();
        owner.execute(() -> {
            masks.clear();
            sharedTiles.clear();
            holder = null;
            state.put("drained", true);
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
