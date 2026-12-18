package local.plaincraft.greatwall.gameplay;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import local.plaincraft.greatwall.generation.TerrainMarkers;
import local.plaincraft.greatwall.model.WallTypes.BeaconId;
import local.plaincraft.greatwall.model.WallTypes.BlockEntityIntent;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.model.WallTypes.DecayState;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.SiteId;
import local.plaincraft.greatwall.model.WallTypes.SpawnSlot;
import local.plaincraft.greatwall.model.WallTypes.WorldRecipe;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * Loaded-site snapshot index. It answers only from chunks the server has
 * already loaded; a missing entry is an empty result, never a reason to
 * plan or load a chunk. Permanent history is never deleted here.
 */
public final class SiteRuntimeIndex implements AutoCloseable {
    private final WorldRecipe recipe;
    private final ConcurrentHashMap<ChunkKey, List<BlockEntityIntent>> loaded = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ChunkKey, List<SpawnSlot>> slotBuckets = new ConcurrentHashMap<>();
    private final HashSet<SpawnSlot> consumed = new HashSet<>();
    private List<SpawnSlot> pendingSlots = List.of();
    private final ConcurrentHashMap<SiteId, DecayState> realizedStates = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    public SiteRuntimeIndex(WorldRecipe recipe) {
        this.recipe = Objects.requireNonNull(recipe, "recipe");
    }

    public void loaded(LevelChunk chunk, TerrainMarkers.Marker marker) {
        Objects.requireNonNull(chunk, "chunk");
        loaded(new ChunkKey(recipe.dimension(), chunk.getPos().x, chunk.getPos().z), marker);
    }

    /** 区块身份与不可变标记共用同一登记正文，离线核对无需构造世界对象。 */
    synchronized void loaded(ChunkKey key, TerrainMarkers.Marker marker) {
        Objects.requireNonNull(marker, "marker");
        ensureOpen();
        if (marker.recipe() == null || !marker.recipe().equals(recipe.recipeHash())) return;
        if (!marker.complete()) return;
        // Same hash is idempotent: a reload must not duplicate the bucket.
        loaded.putIfAbsent(key, List.copyOf(marker.gameplay()));
        if (!marker.spawnSlots().isEmpty() && slotBuckets.putIfAbsent(key, marker.spawnSlots()) == null) {
            pendingSlots = null;
        }
        marker.realizedStates().forEach(realizedStates::putIfAbsent);
    }

    public synchronized void unloaded(ChunkKey chunk) {
        if (chunk == null) return;
        loaded.remove(chunk);
        var removed = slotBuckets.remove(chunk);
        if (removed != null) {
            removed.forEach(consumed::remove);
            pendingSlots = null;
        }
    }

    public Optional<GameplayTypes.Firepit> firepit(Point3i pos) {
        Objects.requireNonNull(pos, "pos");
        ensureOpen();
        for (BlockEntityIntent intent : loaded.getOrDefault(owner(pos), List.of())) {
            if (!intent.pos().equals(pos)) continue;
            if (!"minecraft:campfire".equals(intent.type())) return Optional.empty();
            // 新模板里门楼也有装饰营火，只有挂了烽火身份的营火才参与点火接力。
            if (intent.fields().containsKey(local.plaincraft.greatwall.component.ImportedWallTemplate.DECORATION)
                    && !intent.fields().containsKey("beaconWall")) return Optional.empty();
            int ordinal = Integer.parseInt(intent.fields().getOrDefault("firepitOrdinal", Integer.toString(intent.localId())));
            BeaconId beacon = new BeaconId(intent.site().wallId(), intent.site().ordinal());
            boolean lit = Boolean.parseBoolean(intent.fields().getOrDefault("lit", "false"));
            boolean waterlogged = Boolean.parseBoolean(
                    intent.fields().getOrDefault("waterlogged", "false"));
            boolean credited = Boolean.parseBoolean(intent.fields().getOrDefault("credited", "false"));
            return Optional.of(new GameplayTypes.Firepit(beacon, intent.site(), ordinal, pos,
                    lit, waterlogged, credited));
        }
        return Optional.empty();
    }

    public Optional<BlockEntityIntent> spawner(Point3i pos) {
        Objects.requireNonNull(pos, "pos");
        ensureOpen();
        for (BlockEntityIntent intent : loaded.getOrDefault(owner(pos), List.of())) {
            if (!intent.pos().equals(pos)) continue;
            if (!"minecraft:mob_spawner".equals(intent.type())) return Optional.empty();
            if (Boolean.parseBoolean(intent.fields().getOrDefault("tombstoned", "false"))) {
                return Optional.empty();
            }
            return Optional.of(intent);
        }
        return Optional.empty();
    }

    public List<SpawnSlot> nearbySlots(Point3i pos, int radius) {
        Objects.requireNonNull(pos, "pos");
        if (radius < 0 || radius > 64) throw new IllegalArgumentException("radius 0..64 required");
        ensureOpen();
        long limit = (long) radius * radius;
        List<SpawnSlot> result = new ArrayList<>();
        // 半径是格数；先用长整型求边界，避免负坐标及整数端点相加时越界。
        int minX = (int) Math.floorDiv((long) pos.x() - radius, 16);
        int maxX = (int) Math.floorDiv((long) pos.x() + radius, 16);
        int minZ = (int) Math.floorDiv((long) pos.z() - radius, 16);
        int maxZ = (int) Math.floorDiv((long) pos.z() + radius, 16);
        for (int chunkX = minX; chunkX <= maxX; chunkX++) {
            for (int chunkZ = minZ; chunkZ <= maxZ; chunkZ++) {
                var bucket = slotBuckets.getOrDefault(new ChunkKey(recipe.dimension(), chunkX, chunkZ), List.of());
                for (SpawnSlot slot : bucket) {
                    long dx = (long) slot.feet().x() - pos.x();
                    long dz = (long) slot.feet().z() - pos.z();
                    if (dx * dx + dz * dz <= limit) result.add(slot);
                }
            }
        }
        result.sort(Comparator.comparing((SpawnSlot slot) -> slot.site().kind().name())
                .thenComparingLong(slot -> slot.site().ordinal())
                .thenComparingInt(SpawnSlot::slot)
                .thenComparingInt(slot -> slot.feet().y())
                .thenComparingInt(slot -> slot.feet().z())
                .thenComparingInt(slot -> slot.feet().x()));
        return List.copyOf(result);
    }

    /**
     * True only when the recorded proof matches and the block was not
     * tombstoned. A campfire whose LIT toggled keeps its identity; replacing
     * or moving the block revokes it permanently.
     */
    public boolean generatedAndUntouched(Point3i pos, String proofHash) {
        Objects.requireNonNull(pos, "pos");
        Objects.requireNonNull(proofHash, "proofHash");
        ensureOpen();
        for (BlockEntityIntent intent : loaded.getOrDefault(owner(pos), List.of())) {
            if (!intent.pos().equals(pos)) continue;
            if (Boolean.parseBoolean(intent.fields().getOrDefault("tombstoned", "false"))) return false;
            String recorded = intent.fields().get("proof");
            return proofHash.equals(recorded);
        }
        return false;
    }

    /** The recorded realized decay state for a site, or empty when not loaded. */
    public Optional<DecayState> realized(SiteId site) {
        Objects.requireNonNull(site, "site");
        ensureOpen();
        return Optional.ofNullable(realizedStates.get(site));
    }

    /** 已加载的全部槽位，包含已经消费的记录，供外部检查使用。 */
    public List<SpawnSlot> allSlots() {
        ensureOpen();
        List<SpawnSlot> result = new ArrayList<>();
        for (List<SpawnSlot> bucket : slotBuckets.values()) result.addAll(bucket);
        return List.copyOf(result);
    }

    /** 驻军轮询共享只读快照。仅在槽位装卸或确认消费后重建，普通墙块不触发复制。 */
    synchronized List<SpawnSlot> pendingSlots() {
        ensureOpen();
        if (pendingSlots == null) {
            pendingSlots = slotBuckets.values().stream().flatMap(List::stream)
                    .filter(slot -> !consumed.contains(slot)).toList();
        }
        return pendingSlots;
    }

    /** 仅接受永久历史的肯定答复。卸载后丢弃本地记录，重载再由永久历史裁定。 */
    synchronized void markConsumed(GameplayTypes.SpawnRequest request) {
        if (closed.get() || request.ordinal() != request.localSlot()) return;
        for (var slot : slotBuckets.getOrDefault(owner(request.feet()), List.of())) {
            if (slot.site().equals(request.site()) && slot.slot() == request.localSlot()
                    && slot.feet().equals(request.feet()) && consumed.add(slot)) {
                pendingSlots = null;
            }
        }
    }

    /** Snapshot of every loaded site bucket, for diagnostics. */
    public int loadedChunks() {
        ensureOpen();
        return loaded.size();
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("STALE_SESSION: site index belongs to a closed session");
        }
    }

    @Override public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        loaded.clear();
        slotBuckets.clear();
        consumed.clear();
        pendingSlots = List.of();
        realizedStates.clear();
    }

    private ChunkKey owner(Point3i pos) {
        return new ChunkKey(recipe.dimension(), Math.floorDiv(pos.x(), 16), Math.floorDiv(pos.z(), 16));
    }

    boolean inDimension(String dimension) { return recipe.dimension().equals(dimension); }

    static SiteId siteOf(BlockEntityIntent intent) { return intent.site(); }
}
