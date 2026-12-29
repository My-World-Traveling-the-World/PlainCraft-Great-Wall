package local.plaincraft.greatwall.gameplay;

import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.diagnostics.WalkwayCollisionCheck;
import local.plaincraft.greatwall.generation.TerrainMarkers;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.DecayState;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.SiteId;
import local.plaincraft.greatwall.model.WallTypes.SiteKind;
import local.plaincraft.greatwall.model.WallTypes.SpawnSlot;
import local.plaincraft.greatwall.model.WallTypes.WorldRecipe;
import local.plaincraft.greatwall.persistence.DurableLog;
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
import net.minecraft.world.level.chunk.LevelChunk;

/** 驻军每个槽位仅生成一次。预约时核对历史，入世后提交消费，击杀只归还在场配额。 */
public final class GarrisonController implements AutoCloseable {
    /** 所有站点共享的在场和预留上限。 */
    public static final int MAX_LIVE_AND_RESERVED = 64;
    /** 仅激活距最近非旁观玩家 24 至 64 格的站点。 */
    public static final double SPAWN_MIN_DISTANCE = 24.0D;
    public static final double SPAWN_MAX_DISTANCE = 64.0D;
    private static final double SPAWN_MIN_DISTANCE_SQUARED = SPAWN_MIN_DISTANCE * SPAWN_MIN_DISTANCE;
    private static final double SPAWN_MAX_DISTANCE_SQUARED = SPAWN_MAX_DISTANCE * SPAWN_MAX_DISTANCE;

    /** 距离、时间和站点状态共用同一判据。 */
    public static boolean allowed(GameplayTypes.PolicyInput policy) {
        Objects.requireNonNull(policy, "policy");
        if (policy.peaceful() || !policy.mobSpawning()) return false;
        if (!policy.playerNear()) return false;
        // 单一距离带：太近不在玩家脸上刷怪，太远说明该站点无人激活。
        double distanceSquared = policy.nearestPlayerDistanceSquared();
        if (distanceSquared < SPAWN_MIN_DISTANCE_SQUARED
                || distanceSquared > SPAWN_MAX_DISTANCE_SQUARED) return false;
        if (!night(policy.dayTime())) return false;
        return policy.decay() == DecayState.INTACT || policy.decay() == DecayState.PARTIAL;
    }

    /** 只有加入回调结束后仍由当前世界持有的实体才算实际落地。 */
    static boolean landed(boolean added, boolean removed, boolean registered) {
        return added && !removed && registered;
    }

    private static boolean night(long gameTime) {
        long dayTime = Math.floorMod(gameTime, 24_000L);
        return dayTime >= 13_000L && dayTime < 23_000L;
    }

    private final ServerLevel level;
    private final WorldRecipe recipe;
    private final GarrisonLedger ledger;
    private final SiteRuntimeIndex sites;
    private final UUID session;
    private final Set<UUID> alive = ConcurrentHashMap.newKeySet();
    private final Map<SpawnSlot, Float> directions;
    // addFreshEntity 内部会同步触发实体加载事件，由返回值统一判定本次落地。
    private Entity joining;
    private int tickCounter;
    private int slotCursor;
    private volatile boolean closed;

    public GarrisonController(UUID session, ServerLevel level, WorldRecipe recipe, DurableLog journal,
            SiteRuntimeIndex sites) {
        this(session, level, recipe, journal, sites, Map.of());
    }

    /** 只读当前会话发布的朝向，槽位账本仍以站点和序号标识出生记录。 */
    public GarrisonController(UUID session, ServerLevel level, WorldRecipe recipe, DurableLog journal,
            SiteRuntimeIndex sites, Map<SpawnSlot, Float> directions) {
        this.session = Objects.requireNonNull(session, "session");
        this.level = Objects.requireNonNull(level, "level");
        this.recipe = Objects.requireNonNull(recipe, "recipe");
        this.directions = Objects.requireNonNull(directions, "directions");
        this.ledger = new GarrisonLedger(Objects.requireNonNull(journal, "journal"), level.getServer(), this::confirmed);
        this.sites = Objects.requireNonNull(sites, "sites");
        // 玩法可能晚于实体加载事件就绪，先恢复已经在场的持久驻军配额。
        for (var entity : level.getAllEntities()) loaded(entity);
    }

    public int loadedAndReserved() {
        return alive.size() + ledger.reservations();
    }

    /** 每 20 刻轮询一次，主线程预算两毫秒，最多检查八个槽位并预约两个。 */
    public void tick() {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("驻军轮询必须在服务端线程执行");
        if (closed || ++tickCounter % 20 != 0) return;
        ledger.retryPending();
        if (!night(level.getDayTime()) || level.players().isEmpty() || loadedAndReserved() >= MAX_LIVE_AND_RESERVED
                || level.getDifficulty() == Difficulty.PEACEFUL
                || !level.getGameRules().getBoolean(GameRules.RULE_DOMOBSPAWNING)) return;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2);
        var slots = sites.pendingSlots();
        int examined = 0;
        int visited = 0;
        int reservedThisPass = 0;
        while (visited < slots.size() && examined < 8 && reservedThisPass < 2) {
            if (System.nanoTime() > deadline) break;
            int index = (slotCursor + visited++) % slots.size();
            SpawnSlot slot = slots.get(index);
            if (!ownsSite(slot.site())) continue;
            examined++;
            Point3i feet = slot.feet();
            if (!allowedAt(feet, sites.realized(slot)) || spawnChunk(slot) == null) continue;
            reserve(slot);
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
        return allowed(new GameplayTypes.PolicyInput(level.getDifficulty() == Difficulty.PEACEFUL,
                level.getGameRules().getBoolean(GameRules.RULE_DOMOBSPAWNING), nearestSq != Double.MAX_VALUE,
                nearestSq, level.getDayTime(), state));
    }

    /** 预约仅占用在途配额。历史为空且现场仍满足条件时才入世。 */
    public CompletionStage<Optional<GameplayTypes.SpawnPermit>> reserve(GameplayTypes.SpawnRequest request) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("驻军预约必须在服务端线程执行");
        if (!request.session().equals(session) || !ownsSite(request.site()) || request.ordinal() != request.localSlot()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return reserve(new SpawnSlot(request.site(), request.localSlot(), request.feet(), request.entityType()));
    }

    private CompletionStage<Optional<GameplayTypes.SpawnPermit>> reserve(SpawnSlot slot) {
        if (closed || loadedAndReserved() >= MAX_LIVE_AND_RESERVED || !sites.pending(slot)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        var identity = GarrisonLedger.Slot.of(slot);
        if (alive.contains(identity.entity())) {
            sites.markConsumed(slot);
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return ledger.reserve(identity, () -> spawn(slot, identity), () -> sites.markConsumed(slot))
                .<Optional<GameplayTypes.SpawnPermit>>thenApply(sequence -> sequence.isEmpty()
                        ? Optional.empty()
                        : Optional.of(new GameplayTypes.SpawnPermit(slot.site(), slot.slot(), slot.slot(), slot.feet(),
                                slot.entityType(), identity.entity(), sequence.getAsLong(), session)))
                .exceptionally(failure -> {
                    if (!closed) GreatWallMod.LOGGER.warn("[GreatWall:驻军] 未能完成预约 site={} slot={}",
                            slot.site(), slot.slot(), failure);
                    return Optional.empty();
                });
    }

    private boolean spawn(SpawnSlot slot, GarrisonLedger.Slot identity) {
        if (closed || alive.size() >= MAX_LIVE_AND_RESERVED || !sites.pending(slot)) return false;
        var feet = slot.feet();
        var chunk = spawnChunk(slot);
        if (chunk == null || level.getEntity(identity.entity()) != null || !canStandAt(chunk, slot)) return false;
        EntityType<?> type = EntityType.byString(slot.entityType()).orElse(null);
        if (type == null || !(type.create(level) instanceof Mob mob)) return false;
        mob.setUUID(identity.entity());
        float yaw = directions.getOrDefault(slot, 0.0F);
        mob.moveTo(feet.x() + 0.5, feet.y(), feet.z() + 0.5, yaw, 0.0F);
        mob.setPersistenceRequired();
        mob.setCanPickUpLoot(false);
        var pos = new BlockPos(feet.x(), feet.y(), feet.z());
        mob.finalizeSpawn(level, level.getCurrentDifficultyAt(pos), MobSpawnType.STRUCTURE, null);
        mob.setYHeadRot(yaw);
        mob.setYBodyRot(yaw);
        if (mob instanceof Pillager) {
            mob.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.CROSSBOW));
            mob.setDropChance(EquipmentSlot.MAINHAND, 0.0F);
        } else if (mob instanceof Vindicator) {
            mob.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_AXE));
            mob.setDropChance(EquipmentSlot.MAINHAND, 0.0F);
        }
        if (mob instanceof Raider raider) raider.setCanJoinRaid(false);
        if (mob instanceof PatrollingMonster patroller) patroller.setPatrolLeader(false);
        // 序号 0 表示实体已经携带身份，尚未收到永久日志回执。
        mob.setAttached(TerrainMarkers.OWNED_MOB, new GameplayTypes.OwnedMob(
                slot.site(), slot.slot(), identity.entity(), 0L));
        joining = mob;
        boolean added;
        try {
            added = level.addFreshEntity(mob);
        } catch (RuntimeException failure) {
            // 其他模组的监听器可能在实体已经入世后抛出异常。
            if (level.getEntity(identity.entity()) != mob) throw failure;
            added = true;
            GreatWallMod.LOGGER.warn("[GreatWall:驻军] 实体已入世，加载回调异常 entity={}", identity.entity(), failure);
        } finally {
            joining = null;
        }
        if (!landed(added, mob.isRemoved(), level.getEntity(identity.entity()) == mob)) return false;
        alive.add(identity.entity());
        sites.markConsumed(slot);
        var landed = new HashSet<>(chunk.getAttachedOrElse(TerrainMarkers.LANDED_GARRISON, Set.of()));
        landed.add(identity.entity());
        chunk.setAttached(TerrainMarkers.LANDED_GARRISON, Set.copyOf(landed));
        chunk.setUnsaved(true);
        return true;
    }

    /** 轮询先排除当前无法落地的槽位，避免反复查账。异步查询返回后再核实一次。 */
    private LevelChunk spawnChunk(SpawnSlot slot) {
        var feet = slot.feet();
        if (feet.y() <= level.getMinBuildHeight() || feet.y() + 1 >= level.getMaxBuildHeight()) return null;
        var chunk = level.getChunkSource().getChunkNow(feet.x() >> 4, feet.z() >> 4);
        // 区块可读时，独立保存的实体数据可能尚未返回。
        if (chunk == null || !level.areEntitiesLoaded(chunk.getPos().toLong())) return null;
        var marker = chunk.getAttached(TerrainMarkers.PRODUCTION);
        if (marker == null || !marker.complete() || !recipe.recipeHash().equals(marker.recipe())
                || !marker.spawnSlots().contains(slot)) return null;
        return ownsFloor(feet, marker.gateRevision(), chunk.getAttached(TerrainMarkers.OWNERSHIP),
                chunk.getAttached(TerrainMarkers.TOMBSTONES)) ? chunk : null;
    }

    static boolean ownsFloor(Point3i feet, long revision, TerrainMarkers.Ownership ownership, Set<Point3i> tombstones) {
        if (ownership == null || ownership.revision() != revision) return false;
        var floor = new Point3i(feet.x(), feet.y() - 1, feet.z());
        return ownership.mask().contains(floor)
                && (tombstones == null || !tombstones.contains(floor) && !tombstones.contains(feet));
    }

    /** 碰撞形状只在查账通过后读取，复核当前楼况、玩家距离和刷怪规则。 */
    private boolean canStandAt(LevelChunk chunk, SpawnSlot slot) {
        var feet = slot.feet();
        var marker = chunk.getAttached(TerrainMarkers.PRODUCTION);
        var pos = new BlockPos(feet.x(), feet.y(), feet.z());
        var atFeet = chunk.getBlockState(pos);
        var head = chunk.getBlockState(pos.above());
        if (!atFeet.getFluidState().isEmpty() || !head.getFluidState().isEmpty()) return false;
        return WalkwayCollisionCheck.inspect(atFeet.getCollisionShape(chunk, pos),
                head.getCollisionShape(chunk, pos.above()),
                chunk.getBlockState(pos.below()).getCollisionShape(chunk, pos.below())).valid()
                && allowedAt(feet, marker.realizedStates().getOrDefault(slot.site(), DecayState.RUIN));
    }

    public void loaded(Entity entity) {
        if (closed || entity == joining || !(entity instanceof Mob) || entity.level() != level) return;
        var owned = entity.getAttached(TerrainMarkers.OWNED_MOB);
        if (owned == null || !ownsSite(owned.site()) || !owned.entity().equals(entity.getUUID())
                || !DeterministicHash.entityUuid(owned.site(), owned.ordinal()).equals(entity.getUUID())) return;
        if (alive.add(owned.entity()) && owned.sequence() == 0L) {
            // 重开时实体可能已移动，此时无需读取原区块也能补记原槽位。
            ledger.recover(new GarrisonLedger.Slot(owned.site(), owned.ordinal(),
                    EntityType.getKey(entity.getType()).toString(), owned.entity(), null));
        }
    }

    /** 已入世的驻军可能已离开本区块，甚至已在写账前被击杀。 */
    void recoverLanded(LevelChunk chunk, TerrainMarkers.Marker marker) {
        var landed = chunk.getAttached(TerrainMarkers.LANDED_GARRISON);
        if (landed == null) return;
        for (var slot : marker.spawnSlots()) {
            if (!ownsSite(slot.site())) continue;
            var identity = GarrisonLedger.Slot.of(slot);
            if (!landed.contains(identity.entity())) continue;
            sites.markConsumed(slot);
            ledger.recover(identity);
        }
    }

    /** 持久回执只更新仍在场的实体和区块。已卸载的副本下次加载时会按同键补记。 */
    private void confirmed(GarrisonLedger.Slot slot, long sequence) {
        var mob = level.getEntity(slot.entity());
        if (mob != null && alive.contains(slot.entity())) {
            mob.setAttached(TerrainMarkers.OWNED_MOB, new GameplayTypes.OwnedMob(
                    slot.site(), slot.index(), slot.entity(), sequence));
        }
        var origin = slot.origin();
        if (origin == null) return;
        var chunk = level.getChunkSource().getChunkNow(origin.x() >> 4, origin.z() >> 4);
        if (chunk == null) return;
        var landed = new HashSet<>(chunk.getAttachedOrElse(TerrainMarkers.LANDED_GARRISON, Set.of()));
        if (!landed.remove(slot.entity())) return;
        if (landed.isEmpty()) chunk.removeAttached(TerrainMarkers.LANDED_GARRISON);
        else chunk.setAttached(TerrainMarkers.LANDED_GARRISON, Set.copyOf(landed));
        chunk.setUnsaved(true);
    }

    private boolean ownsSite(SiteId site) {
        return recipe.wallId().equals(site.wallId())
                && (site.kind() == SiteKind.ENEMY_TOWER || site.kind() == SiteKind.FORT
                || WallRecipeRules.hasLandmarks(recipe.config().templateVersion())
                && site.kind().building());
    }

    public void unloaded(Entity entity) {
        if (entity.level() == level) alive.remove(entity.getUUID());
    }

    public int liveOwned() { return alive.size(); }

    @Override public void close() {
        closed = true;
        ledger.close();
        alive.clear();
    }
}
