package local.plaincraft.greatwall.gameplay;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.diagnostics.WalkwayCollisionCheck;
import local.plaincraft.greatwall.generation.TerrainMarkers;
import local.plaincraft.greatwall.model.WallTypes.DecayState;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.SiteId;
import local.plaincraft.greatwall.model.WallTypes.SiteKind;
import local.plaincraft.greatwall.model.WallTypes.SpawnSlot;
import local.plaincraft.greatwall.model.WallTypes.WorldRecipe;
import local.plaincraft.greatwall.persistence.DurableLog;
import local.plaincraft.greatwall.persistence.HistoryTypes;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.monster.PatrollingMonster;
import net.minecraft.world.entity.monster.Pillager;
import net.minecraft.world.entity.monster.Vindicator;
import net.minecraft.world.entity.raid.Raider;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameRules;

/**
 * Permanent-garrison policy. Every birth consumes a one-shot durable slot;
 * a kill, an unload, a peace setting or a restart never refunds it, so the
 * wall can never be farmed for infinite mobs. This is deliberately
 * at-most-once: a crash between the durable consume and the entity add
 * loses one mob and is reported instead of being silently regenerated.
 */
public final class GarrisonController implements AutoCloseable {
    /** Global live+reserved ceiling across all owned sites. */
    public static final int MAX_LIVE_AND_RESERVED = 64;
    /**
     * 出生触发窗口：玩家必须在这个距离带内，驻军才会被激活。
     *
     * <p>2026-10-06 修正：规格 S3 同时写了「distance² &gt; 250000」（&ge;500 格）和
     * 「64 格内且至少 24 格」两条距离规则，两者数学上不可同时满足（24..64 格的
     * distance² 恒 &le; 4096 &lt; 250000），导致 {@link #allowed} 对 tick 传入的任何
     * 合法值都返回 false、驻军永远不出生。这里按规格自身的触发语义统一为
     * 「24..64 格」一带：远离玩家由下限 24 格保证（不在玩家脸上刷怪），
     * 上限 64 格保证只在该站点附近有玩家时才激活。全局 500 格门已删除。</p>
     */
    public static final double SPAWN_MIN_DISTANCE = 24.0D;
    public static final double SPAWN_MAX_DISTANCE = 64.0D;
    private static final long SPAWN_MIN_DISTANCE_SQUARED = 24L * 24L;
    private static final long SPAWN_MAX_DISTANCE_SQUARED = 64L * 64L;

    /** Pure spawn policy; unit-testable with no world. */
    public static boolean allowed(GameplayTypes.PolicyInput policy) {
        Objects.requireNonNull(policy, "policy");
        if (policy.peaceful() || !policy.mobSpawning()) return false;
        if (!policy.playerNear()) return false;
        // 单一距离带：太近不在玩家脸上刷怪，太远说明该站点无人激活。
        long distanceSquared = policy.nearestPlayerDistanceSquared();
        if (distanceSquared < SPAWN_MIN_DISTANCE_SQUARED
                || distanceSquared > SPAWN_MAX_DISTANCE_SQUARED) return false;
        long dayTime = Math.floorMod(policy.dayTime(), 24_000L);
        if (dayTime < 13_000L || dayTime >= 23_000L) return false;
        return policy.decay() == DecayState.INTACT || policy.decay() == DecayState.PARTIAL;
    }

    private final ServerLevel level;
    private final WorldRecipe recipe;
    private final DurableLog journal;
    private final SiteRuntimeIndex sites;
    private final UUID session;
    private final ConcurrentHashMap<UUID, GameplayTypes.OwnedMob> alive = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, GameplayTypes.SpawnPermit> reserved = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<Optional<GameplayTypes.SpawnPermit>>> inFlight =
            new ConcurrentHashMap<>();
    private int tickCounter;
    private int slotCursor;
    private volatile boolean closed;

    public GarrisonController(UUID session, ServerLevel level, WorldRecipe recipe, DurableLog journal,
            SiteRuntimeIndex sites) {
        this.session = Objects.requireNonNull(session, "session");
        this.level = Objects.requireNonNull(level, "level");
        this.recipe = Objects.requireNonNull(recipe, "recipe");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.sites = Objects.requireNonNull(sites, "sites");
        // 玩法可能晚于实体加载事件就绪，先恢复已经在场的持久驻军配额。
        for (var entity : level.getAllEntities()) loaded(entity);
    }

    public int loadedAndReserved() {
        return alive.size() + reserved.size() + inFlight.size();
    }

    /**
     * The garrison birth loop. Runs every 20 ticks on the server owner within a
     * shared 2ms main-thread budget. Scans loaded owned ENEMY_TOWER/FORT spawn
     * slots, requires a non-spectator player within 64 blocks and at least 24
     * blocks away, re-checks {@link #allowed}, and reserves at most two tower
     * slots per pass. Queue rotation is a simple cursor so one loaded site can
     * never starve the rest.
     */
    public void tick() {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("tick requires the server owner");
        if (closed || ++tickCounter % 20 != 0) return;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2);
        var slots = sites.allSlots();
        int examined = 0;
        int visited = 0;
        int reservedThisPass = 0;
        while (visited < slots.size() && examined < 8 && reservedThisPass < 2) {
            if (System.nanoTime() > deadline) break;
            int index = (slotCursor + visited++) % slots.size();
            SpawnSlot slot = slots.get(index);
            if (slot.site().kind() != SiteKind.ENEMY_TOWER && slot.site().kind() != SiteKind.FORT) continue;
            examined++;
            var state = sites.realized(slot.site()).orElse(DecayState.RUIN);
            Point3i feet = slot.feet();
            if (level.getChunkSource().getChunkNow(feet.x() >> 4, feet.z() >> 4) == null) continue;
            if (!allowedAt(feet, state)) continue;
            int ordinal = slotOrdinal(slot);
            if (ordinal < 0) continue;
            var request = new GameplayTypes.SpawnRequest(slot.site(), slot.slot(), ordinal, feet,
                    slot.entityType(), 1, GameplayTypes.GarrisonState.valueOf(state.name()), 0, session);
            reserve(request);
            reservedThisPass++;
        }
        // 超预算也推进实际看过的下标，不能每次从同一前缀重新开始。
        slotCursor = (slotCursor + visited) % Math.max(1, slots.size());
    }

    /** 调度与落地前共用现场触发条件，刷怪规则保持原版的正向语义。 */
    private boolean allowedAt(Point3i feet, DecayState state) {
        double nearestSq = Double.MAX_VALUE;
        for (ServerPlayer player : level.players()) {
            if (player.isSpectator()) continue;
            nearestSq = Math.min(nearestSq,
                    player.distanceToSqr(feet.x() + 0.5, feet.y() + 0.5, feet.z() + 0.5));
        }
        if (nearestSq < SPAWN_MIN_DISTANCE_SQUARED || nearestSq > SPAWN_MAX_DISTANCE_SQUARED) return false;
        return allowed(new GameplayTypes.PolicyInput(level.getDifficulty() == Difficulty.PEACEFUL,
                level.getGameRules().getBoolean(GameRules.RULE_DOMOBSPAWNING), true,
                (long) nearestSq, level.getDayTime(), state));
    }

    private static int slotOrdinal(SpawnSlot slot) {
        // The birth ordinal is the local slot index: entityUuid(site, slot) is the
        // deterministic per-slot entity identity, and SlotKey(site, slot, 0) is the
        // one-shot durable consumption key. Stable across restarts, never re-rolled.
        return slot.slot();
    }

    /** Reserves a slot by consuming it durably before any entity exists. */
    public CompletionStage<Optional<GameplayTypes.SpawnPermit>> reserve(GameplayTypes.SpawnRequest request) {
        Objects.requireNonNull(request, "request");
        if (!level.getServer().isSameThread()) throw new IllegalStateException("reserve requires the server owner");
        if (closed || !request.session().equals(session) || loadedAndReserved() >= MAX_LIVE_AND_RESERVED) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        if (!ownsSite(request.site())) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        UUID entity = local.plaincraft.greatwall.geometry.DeterministicHash.entityUuid(
                request.site(), request.ordinal());
        if (alive.containsKey(entity) || reserved.containsKey(entity)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        String key = slotKey(request.site(), request.localSlot(), request.ordinal());
        CompletableFuture<Optional<GameplayTypes.SpawnPermit>> fresh = new CompletableFuture<>();
        CompletableFuture<Optional<GameplayTypes.SpawnPermit>> existing = inFlight.putIfAbsent(key, fresh);
        if (existing != null) return existing;
        try {
            new HistoryTypes.SlotKey(request.site(), request.localSlot(), 0L);
        } catch (IllegalArgumentException unsupported) {
            inFlight.remove(key, fresh);
            return CompletableFuture.completedFuture(Optional.empty());
        }
        // The durable consume is the authority: once it exists the slot is gone.
        journal.lookup(HistoryTypes.Kind.SLOT_CONSUMED.name(),
                        "slot/" + key)
                .thenComposeAsync(found -> {
                    if (closed || fresh.isDone() || found.isPresent()) {
                        fresh.complete(Optional.empty());
                        return CompletableFuture.<Void>completedFuture(null);
                    }
                    var fields = new java.util.LinkedHashMap<String, String>();
                    fields.put("site", request.site().wallId() + "/" + request.site().kind().name()
                            + "/" + request.site().ordinal());
                    fields.put("slot", Integer.toString(request.localSlot()));
                    fields.put("entity", entity.toString());
                    fields.put("type", request.entityType());
                    DurableLog.Entry entry = new DurableLog.Entry("slot/" + key,
                            HistoryTypes.Kind.SLOT_CONSUMED.name(), 1, fields);
                    return journal.append(entry).thenAcceptAsync(receipt -> {
                        if (closed || fresh.isDone()) return;
                        var permit = new GameplayTypes.SpawnPermit(request.site(), request.localSlot(),
                                request.ordinal(), request.feet(), request.entityType(), entity,
                                receipt.sequence(), request.session());
                        reserved.put(entity, permit);
                        // 持久回执返回后仍交回服务端，完成出生后才对调用方发布结果。
                        try {
                            fresh.complete(spawn(permit) ? Optional.of(permit) : Optional.empty());
                        } finally {
                            reserved.remove(entity, permit);
                        }
                    }, level.getServer());
                }, level.getServer())
                .exceptionally(failure -> {
                    reserved.remove(entity);
                    fresh.complete(Optional.empty());
                    if (!closed) GreatWallMod.LOGGER.warn("[GreatWall:驻军] 槽位处理失败，保留永久消费记录 site={} slot={}",
                            request.site(), request.localSlot(), failure);
                    return null;
                })
                .whenComplete((ignored, failure) -> inFlight.remove(key, fresh));
        return fresh;
    }

    /** Adds the entity on the server owner; the slot stays consumed either way. */
    public boolean spawn(GameplayTypes.SpawnPermit permit) {
        Objects.requireNonNull(permit, "permit");
        if (!level.getServer().isSameThread()) throw new IllegalStateException("spawn requires the server owner");
        if (closed || !permit.session().equals(session)) return false;
        if (!reserved.containsKey(permit.entity())) return false;
        if (alive.size() >= MAX_LIVE_AND_RESERVED || !canStandAt(permit)) {
            release(permit, HistoryTypes.SpawnResult.REFUSED);
            return false;
        }
        EntityType<?> type = EntityType.byString(permit.entityType()).orElse(null);
        if (type == null) {
            release(permit, HistoryTypes.SpawnResult.REFUSED);
            return false;
        }
        Entity created = type.create(level);
        if (!(created instanceof Mob mob)) {
            release(permit, HistoryTypes.SpawnResult.REFUSED);
            return false;
        }
        mob.setUUID(permit.entity());
        mob.moveTo(permit.feet().x() + 0.5, permit.feet().y(), permit.feet().z() + 0.5, 0.0F, 0.0F);
        mob.setPersistenceRequired();
        mob.setCanPickUpLoot(false);
        // Finalize on the server owner before adding, matching the vanilla STRUCTURE path.
        BlockPos feet = new BlockPos(permit.feet().x(), permit.feet().y(), permit.feet().z());
        mob.finalizeSpawn(level, level.getCurrentDifficultyAt(feet), MobSpawnType.STRUCTURE, null);
        if (mob instanceof Pillager) {
            mob.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.CROSSBOW));
            mob.setDropChance(EquipmentSlot.MAINHAND, 0.0F);
        } else if (mob instanceof Vindicator) {
            mob.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_AXE));
            mob.setDropChance(EquipmentSlot.MAINHAND, 0.0F);
        }
        if (mob instanceof Raider raider) raider.setCanJoinRaid(false);
        if (mob instanceof PatrollingMonster patroller) patroller.setPatrolLeader(false);
        var owned = new GameplayTypes.OwnedMob(permit.site(), permit.ordinal(), permit.entity(), permit.sequence());
        mob.setAttached(TerrainMarkers.OWNED_MOB, owned);
        try {
            boolean added = level.addFreshEntity(mob);
            if (added) alive.put(permit.entity(), owned);
            else alive.remove(permit.entity(), owned);
            appendResult(permit, added ? HistoryTypes.SpawnResult.ADDED : HistoryTypes.SpawnResult.REFUSED);
            return added;
        } catch (RuntimeException | Error failure) {
            // 实体加载事件可能先于其他模组的异常发生，配额必须与已经落地的实体一致。
            if (level.getEntity(permit.entity()) == mob) alive.put(permit.entity(), owned);
            else alive.remove(permit.entity(), owned);
            throw failure;
        } finally {
            reserved.remove(permit.entity(), permit);
        }
    }

    public void loaded(Entity entity) {
        if (closed || !(entity instanceof Mob) || entity.level() != level) return;
        var owned = entity.getAttached(TerrainMarkers.OWNED_MOB);
        if (owned == null || !ownsSite(owned.site()) || !owned.entity().equals(entity.getUUID())
                || !local.plaincraft.greatwall.geometry.DeterministicHash.entityUuid(owned.site(), owned.ordinal())
                        .equals(entity.getUUID())) return;
        // 重载恢复真实存量；超过上限只暂停新增，不删除已有实体。
        alive.putIfAbsent(entity.getUUID(), owned);
    }

    /** 持久消费与真正出生之间可能隔着磁盘等待，所有现场读取只使用已加载完整区块。 */
    private boolean canStandAt(GameplayTypes.SpawnPermit permit) {
        var feet = permit.feet();
        if (!ownsSite(permit.site()) || feet.y() <= level.getMinBuildHeight()
                || feet.y() + 1 >= level.getMaxBuildHeight()) return false;
        var chunk = level.getChunkSource().getChunkNow(feet.x() >> 4, feet.z() >> 4);
        if (chunk == null) return false;
        var marker = chunk.getAttached(TerrainMarkers.PRODUCTION);
        if (marker == null || !marker.complete() || !recipe.recipeHash().equals(marker.recipe())
                || marker.spawnSlots().stream().noneMatch(slot -> slot.site().equals(permit.site())
                        && slot.slot() == permit.localSlot() && slot.feet().equals(feet)
                        && slot.entityType().equals(permit.entityType()))) return false;
        var floor = new Point3i(feet.x(), feet.y() - 1, feet.z());
        var ownership = chunk.getAttached(TerrainMarkers.OWNERSHIP);
        if (ownership == null || ownership.revision() != marker.gateRevision()
                || !ownership.mask().contains(floor)) return false;
        var tombstones = chunk.getAttached(TerrainMarkers.TOMBSTONES);
        if (tombstones != null && (tombstones.contains(floor) || tombstones.contains(feet))) return false;
        var pos = new BlockPos(feet.x(), feet.y(), feet.z());
        var atFeet = chunk.getBlockState(pos);
        var head = chunk.getBlockState(pos.above());
        if (!atFeet.getFluidState().isEmpty() || !head.getFluidState().isEmpty()) return false;
        return WalkwayCollisionCheck.inspect(atFeet.getCollisionShape(chunk, pos),
                head.getCollisionShape(chunk, pos.above()),
                chunk.getBlockState(pos.below()).getCollisionShape(chunk, pos.below())).valid()
                && allowedAt(feet, marker.realizedStates().getOrDefault(permit.site(), DecayState.RUIN));
    }

    private boolean ownsSite(SiteId site) {
        return recipe.wallId().equals(site.wallId())
                && (site.kind() == SiteKind.ENEMY_TOWER || site.kind() == SiteKind.FORT);
    }

    public void unloaded(Entity entity) {
        if (entity == null) return;
        alive.remove(entity.getUUID());
    }

    /** Releases a reservation and records the outcome; the slot stays consumed. */
    public void release(GameplayTypes.SpawnPermit permit, HistoryTypes.SpawnResult result) {
        Objects.requireNonNull(permit, "permit");
        Objects.requireNonNull(result, "result");
        if (reserved.remove(permit.entity()) == null && alive.remove(permit.entity()) == null) return;
        appendResult(permit, result);
    }

    /** Retires the newest owned mobs when a reload pushes past the ceiling. */
    public List<UUID> retiredOnOverflow() {
        if (loadedAndReserved() <= MAX_LIVE_AND_RESERVED) return List.of();
        List<GameplayTypes.OwnedMob> ordered = new ArrayList<>(alive.values());
        ordered.sort(Comparator.comparingLong(GameplayTypes.OwnedMob::sequence)
                .thenComparing(mob -> mob.entity().toString()));
        int keep = Math.max(0, MAX_LIVE_AND_RESERVED - reserved.size());
        List<UUID> retired = new ArrayList<>();
        for (int i = keep; i < ordered.size(); i++) {
            UUID entity = ordered.get(i).entity();
            alive.remove(entity);
            retired.add(entity);
        }
        return List.copyOf(retired);
    }

    public int liveOwned() { return alive.size(); }

    public void close() {
        closed = true;
        for (var pending : inFlight.values()) pending.complete(Optional.empty());
        inFlight.clear();
        reserved.clear();
        alive.clear();
    }

    private void appendResult(GameplayTypes.SpawnPermit permit, HistoryTypes.SpawnResult result) {
        if (closed) return;
        var fields = new java.util.LinkedHashMap<String, String>();
        fields.put("entity", permit.entity().toString());
        fields.put("result", result.name());
        fields.put("type", permit.entityType());
        DurableLog.Entry entry = new DurableLog.Entry(
                "spawn/" + permit.entity() + "/" + result.name(),
                HistoryTypes.Kind.MOB_SPAWN_RESULT.name(), 1, fields);
        try {
            journal.append(entry).whenComplete((receipt, failure) -> {
                if (failure != null) GreatWallMod.LOGGER.warn("[GreatWall:驻军] 出生结果未写入，槽位消费仍保留 entity={}",
                        permit.entity(), failure);
            });
        } catch (RuntimeException failure) {
            // 结果日志失败不撤销已经生成的实体，也不能留下不存在的活体配额。
            GreatWallMod.LOGGER.warn("[GreatWall:驻军] 出生结果未入队，槽位消费仍保留 entity={}",
                    permit.entity(), failure);
        }
    }

    private static String slotKey(SiteId site, int slot, int ordinal) {
        return site.wallId() + "/" + site.kind().name() + "/" + site.ordinal() + "/" + slot + "/" + ordinal;
    }

    static boolean isOwnedType(Entity entity) {
        return entity instanceof Pillager || entity instanceof Vindicator;
    }

    static Point3i feetOf(Entity entity) {
        return new Point3i((int) Math.floor(entity.getX()), (int) Math.floor(entity.getY()),
                (int) Math.floor(entity.getZ()));
    }
}
