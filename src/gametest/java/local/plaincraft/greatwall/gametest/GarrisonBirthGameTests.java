package local.plaincraft.greatwall.gametest;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import local.plaincraft.greatwall.gameplay.GameplayTypes;
import local.plaincraft.greatwall.gameplay.GarrisonController;
import local.plaincraft.greatwall.gameplay.SiteRuntimeIndex;
import local.plaincraft.greatwall.generation.TerrainMarkers;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.DurableLog;
import local.plaincraft.greatwall.persistence.HistoryTypes;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.monster.Pillager;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

/** 使用真实服务端和受控磁盘回执，覆盖调度、出生、关闭及重载的整条驻军链路。 */
public final class GarrisonBirthGameTests implements FabricGameTest {
    private static final String HASH = "a".repeat(64);

    @GameTest(template = EMPTY_STRUCTURE, batch = "garrison-rule", timeoutTicks = 200)
    public void tickUsesTheLiveRuleAndReturnsFromIoToTheServerOwner(GameTestHelper helper) {
        var fixture = new Fixture(helper);
        fixture.spawning(false);
        for (int i = 0; i < 20; i++) fixture.controller.tick();
        helper.assertTrue(fixture.log.lookups == 0, "关闭刷怪时正式 tick 不应消费驻军槽位");
        fixture.spawning(true);
        for (int i = 0; i < 20; i++) fixture.controller.tick();
        completeReceipt(helper, fixture, () -> {}, () -> {
            helper.assertTrue(fixture.level.getEntity(fixture.entityId()) instanceof Pillager,
                    "正常规则必须经正式 tick、磁盘回执和服务端回调生成驻军");
            helper.assertTrue(fixture.controller.liveOwned() == 1
                            && fixture.controller.loadedAndReserved() == 1,
                    "出生后仅保留一个活体配额，不能泄漏预留");
            helper.assertTrue(fixture.log.results == 1 && fixture.log.resultsOnOwner,
                    "出生结果必须在服务端线程记录");
        });
    }

    @GameTest(template = EMPTY_STRUCTURE, batch = "garrison-close-lookup", timeoutTicks = 200)
    public void closingBeforeLookupCompletesPreventsTheAppend(GameTestHelper helper) {
        var fixture = new Fixture(helper);
        fixture.log.deferredLookup = new CompletableFuture<>();
        var result = fixture.controller.reserve(fixture.request()).toCompletableFuture();
        fixture.controller.close();
        var returned = CompletableFuture.runAsync(() -> fixture.log.deferredLookup.complete(Optional.empty()))
                .thenRunAsync(() -> {}, fixture.level.getServer());
        helper.succeedWhen(() -> {
            helper.assertTrue(returned.isDone(), "等待晚到查询经过服务端回调");
            try {
                returned.join();
                helper.assertTrue(result.isDone() && result.join().isEmpty(),
                        "关闭后查询不能重新授予许可");
                helper.assertTrue(fixture.log.appends == 0 && fixture.controller.loadedAndReserved() == 0,
                        "关闭后不得新增持久写入或配额");
            } finally { fixture.close(); }
        });
    }

    @GameTest(template = EMPTY_STRUCTURE, batch = "garrison-close-receipt", timeoutTicks = 200)
    public void closingBeforeAnIoReceiptPreventsLateBirthAndResultWrites(GameTestHelper helper) {
        var fixture = new Fixture(helper);
        var result = fixture.controller.reserve(fixture.request()).toCompletableFuture();
        completeReceipt(helper, fixture, fixture.controller::close, () -> {
            helper.assertTrue(result.isDone() && result.join().isEmpty(), "关闭结束未完成请求");
            helper.assertTrue(fixture.level.getEntity(fixture.entityId()) == null,
                    "已消费槽位的晚到回执不能在关闭后出生");
            helper.assertTrue(fixture.log.appends == 1 && fixture.log.results == 0,
                    "仅允许已经在途的消费记录完成，不追加出生结果");
            helper.assertTrue(fixture.controller.loadedAndReserved() == 0, "关闭后的配额保持为空");
        });
    }

    @GameTest(template = EMPTY_STRUCTURE, batch = "garrison-blocked", timeoutTicks = 200)
    public void aBlockedColumnAfterTheAppendRefusesBirthWithoutRefundingTheSlot(GameTestHelper helper) {
        var fixture = new Fixture(helper);
        var result = fixture.controller.reserve(fixture.request()).toCompletableFuture();
        completeReceipt(helper, fixture, () -> fixture.chunk.setBlockState(
                fixture.feet, Blocks.STONE.defaultBlockState(), false), () -> {
            helper.assertTrue(result.isDone() && result.join().isEmpty(), "现场堵住后返回拒绝");
            helper.assertTrue(fixture.level.getEntity(fixture.entityId()) == null, "不能把驻军生成进墙内");
            helper.assertTrue(fixture.log.results == 1 && fixture.log.refused == 1,
                    "永久槽位保留消费，并记录现场拒绝");
            helper.assertTrue(fixture.controller.loadedAndReserved() == 0, "拒绝释放预留");
        });
    }

    @GameTest(template = EMPTY_STRUCTURE, batch = "garrison-rule-change", timeoutTicks = 200)
    public void disablingSpawningWhileTheReceiptIsPendingRefusesBirth(GameTestHelper helper) {
        var fixture = new Fixture(helper);
        var result = fixture.controller.reserve(fixture.request()).toCompletableFuture();
        completeReceipt(helper, fixture, () -> fixture.spawning(false), () -> {
            helper.assertTrue(result.isDone() && result.join().isEmpty(), "回执后重新读取刷怪规则");
            helper.assertTrue(fixture.level.getEntity(fixture.entityId()) == null && fixture.log.refused == 1,
                    "规则失效后不出生，已消费槽位按拒绝结算");
            helper.assertTrue(fixture.controller.loadedAndReserved() == 0, "规则拒绝释放预留");
        });
    }

    @GameTest(template = EMPTY_STRUCTURE, batch = "garrison-reload", timeoutTicks = 200)
    public void ownedAttachmentsRestoreOnReloadAndOverflowPreservesExistingMobs(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var first = fixture.addOwned(0);
            fixture.controller.loaded(first);
            helper.assertTrue(fixture.controller.liveOwned() == 1, "重复加载不能重复计数");
            fixture.controller.unloaded(first);
            helper.assertTrue(fixture.controller.liveOwned() == 0, "卸载移出已加载配额");
            fixture.controller.loaded(first);
            helper.assertTrue(fixture.controller.liveOwned() == 1, "重新加载从持久附件恢复");
            for (int i = 1; i <= GarrisonController.MAX_LIVE_AND_RESERVED; i++) fixture.addOwned(i);
            fixture.controller.close();
            fixture.controller = new GarrisonController(fixture.session, fixture.level,
                    fixture.recipe, fixture.log, fixture.sites);
            int expected = GarrisonController.MAX_LIVE_AND_RESERVED + 1;
            helper.assertTrue(fixture.controller.liveOwned() == expected, "玩法重装补记已经加载的所有驻军");
            helper.assertTrue(fixture.controller.reserve(fixture.request()).toCompletableFuture().join().isEmpty()
                            && fixture.log.lookups == 0,
                    "恢复存量超过上限时暂停新增");
            for (var mob : fixture.added) helper.assertTrue(!mob.isRemoved(), "不能为恢复配额删除原有驻军");

            var foreign = EntityType.PILLAGER.create(fixture.level);
            helper.assertTrue(foreign != null, "测试实体可创建");
            foreign.setAttached(TerrainMarkers.OWNED_MOB, new GameplayTypes.OwnedMob(
                    fixture.site, 0, UUID.randomUUID(), 1));
            fixture.controller.loaded(foreign);
            helper.assertTrue(fixture.controller.liveOwned() == expected, "附件与实体身份不符不能占用配额");
            foreign.discard();
        }
        helper.succeed();
    }

    /** 完成磁盘回执的线程刻意不是服务端，随后排一个服务端屏障等出生回调真正结束。 */
    private static void completeReceipt(GameTestHelper helper, Fixture fixture, Runnable before, Runnable verify) {
        var returned = new AtomicReference<CompletableFuture<Void>>();
        helper.onEachTick(() -> {
            if (returned.get() == null && !fixture.log.receipts.isEmpty()) {
                before.run();
                returned.set(fixture.log.completeReceipt().thenRunAsync(() -> {}, fixture.level.getServer()));
            }
        });
        helper.succeedWhen(() -> {
            var completed = returned.get();
            helper.assertTrue(completed != null && completed.isDone(), "等待持久回执及服务端出生结算");
            try {
                completed.join();
                verify.run();
            } finally { fixture.close(); }
        });
    }

    private static final class Fixture implements AutoCloseable {
        final ServerLevel level;
        final LevelChunk chunk;
        final BlockPos feet;
        final UUID session = UUID.randomUUID();
        final SiteId site;
        final WorldRecipe recipe;
        final SiteRuntimeIndex sites;
        final TestLog log;
        final ServerPlayer player;
        final List<Entity> added = new ArrayList<>();
        final TerrainMarkers.Marker previousMarker;
        final TerrainMarkers.Ownership previousOwnership;
        final Set<Point3i> previousTombstones;
        final List<BlockState> previousBlocks;
        final boolean previousSpawning;
        final long previousTime;
        final Difficulty previousDifficulty;
        GarrisonController controller;
        boolean closed;

        Fixture(GameTestHelper helper) {
            level = helper.getLevel();
            feet = helper.absolutePos(new BlockPos(1, 2, 1));
            chunk = level.getChunkSource().getChunkNow(feet.getX() >> 4, feet.getZ() >> 4);
            helper.assertTrue(chunk != null, "测试施工区块已加载");
            previousMarker = chunk.getAttached(TerrainMarkers.PRODUCTION);
            previousOwnership = chunk.getAttached(TerrainMarkers.OWNERSHIP);
            previousTombstones = chunk.getAttached(TerrainMarkers.TOMBSTONES);
            previousBlocks = List.of(chunk.getBlockState(feet.below()), chunk.getBlockState(feet),
                    chunk.getBlockState(feet.above()));
            previousSpawning = level.getGameRules().getBoolean(GameRules.RULE_DOMOBSPAWNING);
            previousTime = level.getDayTime();
            previousDifficulty = level.getDifficulty();
            level.getServer().setDifficulty(Difficulty.NORMAL, true);
            level.setDayTime(18_000);
            spawning(true);
            site = new SiteId("garrison-" + session, SiteKind.ENEMY_TOWER, 0);
            recipe = new WorldRecipe(session, site.wallId(), 0, level.dimension().location().toString(),
                    point(), new Axis(point(), 1 << 30, 0), new DimensionBounds(-64, 320, 29_999_000),
                    new GenerationConfig(1, 1, 2048, 4, 150000, 256, 512, 8,
                            64L << 20, 64L << 20, 32L << 20, HASH), HASH, HASH, HASH, HASH);
            chunk.removeAttached(TerrainMarkers.OWNERSHIP);
            chunk.setBlockState(feet.below(), Blocks.STONE_BRICKS.defaultBlockState(), false);
            chunk.setBlockState(feet, Blocks.AIR.defaultBlockState(), false);
            chunk.setBlockState(feet.above(), Blocks.AIR.defaultBlockState(), false);
            chunk.removeAttached(TerrainMarkers.TOMBSTONES);
            var slot = new SpawnSlot(site, 0, point(), "minecraft:pillager");
            var marker = new TerrainMarkers.Marker(recipe.recipeHash(), HASH, HASH, 1, true,
                    List.of(point()), List.of(), List.of(slot), Map.of(site, DecayState.INTACT));
            chunk.setAttached(TerrainMarkers.PRODUCTION, marker);
            chunk.setAttached(TerrainMarkers.OWNERSHIP, new TerrainMarkers.Ownership(1,
                    Set.of(new Point3i(feet.getX(), feet.getY() - 1, feet.getZ()), point(),
                            new Point3i(feet.getX(), feet.getY() + 1, feet.getZ())), Set.of()));
            sites = new SiteRuntimeIndex(recipe);
            sites.loaded(chunk, marker);
            log = new TestLog(level);
            controller = new GarrisonController(session, level, recipe, log, sites);
            player = helper.makeMockServerPlayerInLevel();
            player.setNoGravity(true);
            player.moveTo(feet.getX() + 32.5, feet.getY() + .5, feet.getZ() + .5, 0, 0);
        }

        Point3i point() { return new Point3i(feet.getX(), feet.getY(), feet.getZ()); }
        UUID entityId() { return DeterministicHash.entityUuid(site, 0); }
        void spawning(boolean enabled) {
            level.getGameRules().getRule(GameRules.RULE_DOMOBSPAWNING).set(enabled, level.getServer());
        }
        GameplayTypes.SpawnRequest request() {
            return new GameplayTypes.SpawnRequest(site, 0, 0, point(), "minecraft:pillager",
                    1, GameplayTypes.GarrisonState.INTACT, 0, session);
        }
        Entity addOwned(int ordinal) {
            var mob = EntityType.PILLAGER.create(level);
            if (mob == null) throw new AssertionError("测试驻军可创建");
            var id = DeterministicHash.entityUuid(site, ordinal);
            mob.setUUID(id);
            mob.moveTo(feet.getX() + .5, feet.getY(), feet.getZ() + .5, 0, 0);
            mob.setNoAi(true);
            mob.setAttached(TerrainMarkers.OWNED_MOB, new GameplayTypes.OwnedMob(site, ordinal, id, ordinal + 1));
            if (!level.addFreshEntity(mob)) throw new AssertionError("测试驻军加入失败");
            added.add(mob);
            controller.loaded(mob);
            return mob;
        }
        @Override public void close() {
            if (closed) return;
            closed = true;
            controller.close();
            sites.close();
            var born = level.getEntity(entityId());
            if (born != null) born.discard();
            for (var mob : added) mob.discard();
            level.getServer().getPlayerList().remove(player);
            chunk.removeAttached(TerrainMarkers.OWNERSHIP);
            chunk.setBlockState(feet.below(), previousBlocks.get(0), false);
            chunk.setBlockState(feet, previousBlocks.get(1), false);
            chunk.setBlockState(feet.above(), previousBlocks.get(2), false);
            if (previousMarker == null) chunk.removeAttached(TerrainMarkers.PRODUCTION);
            else chunk.setAttached(TerrainMarkers.PRODUCTION, previousMarker);
            if (previousOwnership == null) chunk.removeAttached(TerrainMarkers.OWNERSHIP);
            else chunk.setAttached(TerrainMarkers.OWNERSHIP, previousOwnership);
            if (previousTombstones == null) chunk.removeAttached(TerrainMarkers.TOMBSTONES);
            else chunk.setAttached(TerrainMarkers.TOMBSTONES, previousTombstones);
            spawning(previousSpawning);
            level.setDayTime(previousTime);
            level.getServer().setDifficulty(previousDifficulty, true);
        }
    }

    private static final class TestLog implements DurableLog {
        private record Pending(Entry entry, long sequence, CompletableFuture<Receipt> receipt) {}
        final ServerLevel level;
        final ArrayDeque<Pending> receipts = new ArrayDeque<>();
        final Map<String, Record> committed = new ConcurrentHashMap<>();
        CompletableFuture<Optional<Record>> deferredLookup;
        int lookups;
        int appends;
        int results;
        int refused;
        boolean resultsOnOwner = true;

        TestLog(ServerLevel level) { this.level = level; }
        @Override public CompletionStage<Receipt> append(Entry entry) {
            long sequence = ++appends;
            if (entry.type().equals(HistoryTypes.Kind.SLOT_CONSUMED.name())) {
                var receipt = new CompletableFuture<Receipt>();
                receipts.addLast(new Pending(entry, sequence, receipt));
                return receipt;
            }
            results++;
            resultsOnOwner &= level.getServer().isSameThread();
            if ("REFUSED".equals(entry.fields().get("result"))) refused++;
            return CompletableFuture.completedFuture(new Receipt(sequence, entry.eventKey(), HASH));
        }
        CompletableFuture<Void> completeReceipt() {
            var pending = receipts.removeFirst();
            return CompletableFuture.runAsync(() -> {
                committed.put(pending.entry().eventKey(),
                        new Record(pending.sequence(), pending.entry(), HASH));
                pending.receipt().complete(new Receipt(pending.sequence(), pending.entry().eventKey(), HASH));
            });
        }
        @Override public CompletionStage<Optional<Record>> lookup(String type, String eventKey) {
            lookups++;
            return deferredLookup != null ? deferredLookup
                    : CompletableFuture.completedFuture(Optional.ofNullable(committed.get(eventKey)));
        }
        @Override public CompletionStage<HistoryTypes.BlobRef> storeBlob(String kind, byte[] bytes) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException());
        }
        @Override public CompletionStage<byte[]> loadBlob(HistoryTypes.BlobRef ref) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException());
        }
        @Override public CompletionStage<Void> flush() { return CompletableFuture.completedFuture(null); }
        @Override public List<Record> replay(String type, long after, int limit) { return List.of(); }
        @Override public void close() {}
    }
}
