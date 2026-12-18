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
import local.plaincraft.greatwall.model.WallTypes.SiteKind;
import local.plaincraft.greatwall.model.WallTypes.SpawnSlot;
import local.plaincraft.greatwall.model.WallTypes.WorldRecipe;
import net.minecraft.world.level.chunk.LevelChunk;

/** 只索引当前已加载区块的完成章。区块卸载时移除本地快照，永久进度由台账持有。 */
public final class SiteRuntimeIndex implements AutoCloseable {
    private final WorldRecipe recipe;
    private final ConcurrentHashMap<ChunkKey, TerrainMarkers.Marker> loaded = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ChunkKey, List<SpawnSlot>> slotBuckets = new ConcurrentHashMap<>();
    private final HashSet<SpawnSlot> consumed = new HashSet<>();
    private List<SpawnSlot> pendingSlots = List.of();
    private final AtomicBoolean closed = new AtomicBoolean();

    public SiteRuntimeIndex(WorldRecipe recipe) {
        this.recipe = Objects.requireNonNull(recipe, "recipe");
    }

    public void loaded(LevelChunk chunk, TerrainMarkers.Marker marker) {
        Objects.requireNonNull(chunk, "chunk");
        loaded(new ChunkKey(recipe.dimension(), chunk.getPos().x, chunk.getPos().z), marker);
    }

    /** 同一区块的加载与施工完成通知可能重复，只有首次登记或计划更新才核对落地和点火凭据。 */
    synchronized boolean loaded(ChunkKey key, TerrainMarkers.Marker marker) {
        Objects.requireNonNull(marker, "marker");
        ensureOpen();
        if (!inDimension(key.dimension()) || !marker.complete() || !recipe.recipeHash().equals(marker.recipe())) {
            return false;
        }
        var previous = loaded.get(key);
        if (previous != null && previous.planHash().equals(marker.planHash())
                && previous.gateRevision() == marker.gateRevision()) return false;
        if (previous != null) unloaded(key);
        loaded.put(key, marker);
        if (!marker.spawnSlots().isEmpty()) {
            slotBuckets.put(key, marker.spawnSlots());
            pendingSlots = null;
        }
        return true;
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

    private List<BlockEntityIntent> gameplayAt(Point3i pos) {
        var marker = loaded.get(owner(pos));
        return marker == null ? List.of() : marker.gameplay();
    }

    public Optional<GameplayTypes.Firepit> firepit(Point3i pos) {
        Objects.requireNonNull(pos, "pos");
        ensureOpen();
        for (BlockEntityIntent intent : gameplayAt(pos)) {
            if (!intent.pos().equals(pos)) continue;
            if (!"minecraft:campfire".equals(intent.type()) || intent.site().kind() != SiteKind.BEACON
                    || !recipe.wallId().equals(intent.site().wallId()) || intent.site().ordinal() < 1
                    || Boolean.parseBoolean(intent.fields().get("tombstoned"))) return Optional.empty();
            // 门楼也有装饰营火，只有明确归属烽火台的营火才计入台账。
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
        for (BlockEntityIntent intent : gameplayAt(pos)) {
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

    /** 营火点灭保留原始归属，移动或替换会留下墓碑。 */
    public boolean generatedAndUntouched(Point3i pos, String proofHash) {
        Objects.requireNonNull(pos, "pos");
        Objects.requireNonNull(proofHash, "proofHash");
        ensureOpen();
        for (BlockEntityIntent intent : gameplayAt(pos)) {
            if (!intent.pos().equals(pos)) continue;
            if (Boolean.parseBoolean(intent.fields().getOrDefault("tombstoned", "false"))) return false;
            String recorded = intent.fields().get("proof");
            return proofHash.equals(recorded);
        }
        return false;
    }

    /** 同一楼体可跨区块，卸载其中一块不影响其他已加载区块的记录。 */
    public Optional<DecayState> realized(SiteId site) {
        Objects.requireNonNull(site, "site");
        ensureOpen();
        for (var marker : loaded.values()) {
            var state = marker.realizedStates().get(site);
            if (state != null) return Optional.of(state);
        }
        return Optional.empty();
    }

    /** 驻军轮询有脚点，直接取所属区块的实际楼况。 */
    DecayState realized(SpawnSlot slot) {
        var marker = loaded.get(owner(slot.feet()));
        return marker == null ? DecayState.RUIN : marker.realizedStates().getOrDefault(slot.site(), DecayState.RUIN);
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

    synchronized boolean pending(SpawnSlot slot) {
        return !closed.get() && !consumed.contains(slot)
                && slotBuckets.getOrDefault(owner(slot.feet()), List.of()).contains(slot);
    }

    /** 只有永久历史或实际入世的证据才能移出候选。重载时重新核对该区块的凭据。 */
    synchronized void markConsumed(SpawnSlot slot) {
        if (pending(slot)) {
            consumed.add(slot);
            pendingSlots = null;
        }
    }

    /** 当前登记了完成章的区块数。 */
    public int loadedChunks() {
        ensureOpen();
        return loaded.size();
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("STALE_SESSION: 站点索引所属会话已关闭");
        }
    }

    @Override public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        loaded.clear();
        slotBuckets.clear();
        consumed.clear();
        pendingSlots = List.of();
    }

    private ChunkKey owner(Point3i pos) {
        return new ChunkKey(recipe.dimension(), Math.floorDiv(pos.x(), 16), Math.floorDiv(pos.z(), 16));
    }

    boolean inDimension(String dimension) { return recipe.dimension().equals(dimension); }

}
