package local.plaincraft.greatwall.gametest;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import local.plaincraft.greatwall.gameplay.BeaconLedger;
import local.plaincraft.greatwall.gameplay.GameplayTypes;
import local.plaincraft.greatwall.gameplay.GarrisonController;
import local.plaincraft.greatwall.gameplay.IgnitionService;
import local.plaincraft.greatwall.gameplay.LoadedSiteChunks;
import local.plaincraft.greatwall.gameplay.SiteRuntimeIndex;
import local.plaincraft.greatwall.generation.TerrainMarkers;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.DurableLog;
import local.plaincraft.greatwall.persistence.HistoryTypes;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** 用真实营火、玩家和区块归属核对火把自定义点火，保持外层冒险权限检查顺序。 */
public final class IgnitionGameTests implements FabricGameTest {
    private static final String HASH = "a".repeat(64);

    @GameTest(template = EMPTY_STRUCTURE, batch = "beacon-cold-recovery")
    public void loadingBeforeAssemblyCreditsAnAlreadyLitPitOnceAcrossReopens(GameTestHelper helper) {
        try (var fixture = new Fixture(helper, helper.getLevel())) {
            fixture.ignition.useTorchAfterPermission(fixture.context()).orElseThrow();
            helper.assertTrue(fixture.lit() && fixture.ledger.progress().credited() == 0, "模拟点燃后、记账前中断");
            var early = new LoadedSiteChunks();
            early.beforeActivation(fixture.chunk);
            early.beforeActivation(fixture.chunk);
            fixture.reopen(helper, early, true, 1);
            early.beforeActivation(fixture.chunk);
            fixture.reopen(helper, early, true, 1);
            helper.assertTrue(fixture.log.sequence == 1, "同一台跨重开只写一条点火记录");
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, batch = "beacon-early-unload")
    public void unloadingBeforeAssemblyDropsThePendingChunkAndRejectsReplacement(GameTestHelper helper) {
        try (var fixture = new Fixture(helper, helper.getLevel())) {
            fixture.ignition.useTorchAfterPermission(fixture.context()).orElseThrow();
            var early = new LoadedSiteChunks();
            early.beforeActivation(fixture.chunk);
            early.unloaded(fixture.chunk, null);
            fixture.reopen(helper, early, false, 0);
            var lit = fixture.chunk.getBlockState(fixture.pos);
            fixture.chunk.setBlockState(fixture.pos, Blocks.AIR.defaultBlockState(), false);
            fixture.chunk.setBlockState(fixture.pos, lit, false);
            early.beforeActivation(fixture.chunk);
            fixture.reopen(helper, early, true, 0);
            helper.assertTrue(fixture.log.sequence == 0, "已替换营火即便点燃也不参与补记");
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, batch = "beacon-torch-ignition")
    public void torchLightsTheOwnedBeaconAndCreditsOnlyAfterTheAcceptedInteraction(GameTestHelper helper) {
        try (var fixture = new Fixture(helper, helper.getLevel())) {
            var token = fixture.ignition.beforeUse(fixture.player, fixture.level,
                    fixture.player.getMainHandItem(), InteractionHand.MAIN_HAND, fixture.hit()).orElseThrow();
            var result = fixture.ignition.useTorchAfterPermission(fixture.context()).orElseThrow();
            helper.assertTrue(result.consumesAction() && fixture.lit(), "合法烽火营火可用火把点燃");
            helper.assertTrue(fixture.player.getMainHandItem().getCount() == 2, "自定义点火不消耗火把");
            helper.assertTrue(fixture.ledger.progress().credited() == 0, "点燃前后的观察仍由外层交互结算");
            fixture.ignition.afterUse(token, fixture.player, InteractionResult.SUCCESS);
            helper.assertTrue(fixture.ledger.progress().credited() == 1, "接受的点火只记一台");
            helper.assertTrue(fixture.ignition.useTorchAfterPermission(fixture.context()).isEmpty(),
                    "已点燃营火不再次触发");
            helper.assertTrue(fixture.ledger.progress().credited() == 1, "重复交互不重复累计");
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, batch = "beacon-torch-replacement")
    public void replacingTheCampfireRevokesBothTorchIgnitionAndBeaconCredit(GameTestHelper helper) {
        try (var fixture = new Fixture(helper, helper.getLevel())) {
            var unlit = fixture.chunk.getBlockState(fixture.pos);
            fixture.chunk.setBlockState(fixture.pos, Blocks.AIR.defaultBlockState(), false);
            fixture.chunk.setBlockState(fixture.pos, unlit, false);
            helper.assertTrue(fixture.chunk.getAttached(TerrainMarkers.TOMBSTONES).contains(fixture.point()),
                    "真实方块替换写入玩家修改墓碑");
            helper.assertTrue(fixture.ignition.useTorchAfterPermission(fixture.context()).isEmpty(),
                    "热索引中的旧烽火身份不能重新接管玩家营火");
            helper.assertFalse(fixture.lit(), "玩家替换的营火保持未点燃");
            helper.assertTrue(fixture.ledger.progress().credited() == 0, "替换的营火不计分");
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, batch = "beacon-torch-dimension")
    public void overworldBeaconCoordinatesDoNotIgniteACampfireInTheNether(GameTestHelper helper) {
        var nether = helper.getLevel().getServer().getLevel(Level.NETHER);
        helper.assertTrue(nether != null, "测试服务端有下界");
        try (var fixture = new Fixture(helper, nether)) {
            helper.assertTrue(fixture.sites.firepit(fixture.point()).isPresent(),
                    "主世界索引在同一三维坐标确有烽火身份");
            helper.assertTrue(fixture.ignition.useTorchAfterPermission(fixture.context()).isEmpty(),
                    "不同维度的同坐标营火不能使用主世界烽火身份");
            helper.assertFalse(fixture.lit(), "下界营火保持未点燃");
            helper.assertTrue(fixture.ledger.progress().credited() == 0, "跨维度交互不记进度");
        }
        helper.succeed();
    }

    private static final class Fixture implements AutoCloseable {
        final ServerLevel level;
        final BlockPos pos;
        final LevelChunk chunk;
        final ServerPlayer player;
        final WorldRecipe recipe;
        final ImmediateLog log = new ImmediateLog();
        final SiteRuntimeIndex sites;
        final BeaconLedger ledger;
        final IgnitionService ignition;
        final TerrainMarkers.Marker previousMarker;
        final TerrainMarkers.Ownership previousOwnership;
        final Set<Point3i> previousTombstones;
        final BlockState previousBlock;

        Fixture(GameTestHelper helper, ServerLevel targetLevel) {
            level = targetLevel;
            var testPos = helper.absolutePos(new BlockPos(1, 2, 1));
            // 测试结构位于主世界负高度，下界没有对应区段，夹具须先取目标维度的合法高度。
            pos = new BlockPos(testPos.getX(), Math.clamp(testPos.getY(),
                    level.getMinBuildHeight() + 2, level.getMaxBuildHeight() - 2), testPos.getZ());
            chunk = level.getChunk(pos.getX() >> 4, pos.getZ() >> 4);
            previousMarker = chunk.getAttached(TerrainMarkers.PRODUCTION);
            previousOwnership = chunk.getAttached(TerrainMarkers.OWNERSHIP);
            previousTombstones = chunk.getAttached(TerrainMarkers.TOMBSTONES);
            previousBlock = chunk.getBlockState(pos);
            chunk.removeAttached(TerrainMarkers.OWNERSHIP);
            chunk.removeAttached(TerrainMarkers.TOMBSTONES);
            chunk.setBlockState(pos, Blocks.CAMPFIRE.defaultBlockState()
                    .setValue(CampfireBlock.LIT, false), false);
            var session = UUID.randomUUID();
            var site = new SiteId("torch-" + session, SiteKind.BEACON, 1);
            recipe = new WorldRecipe(session, site.wallId(), 0, Level.OVERWORLD.location().toString(),
                    point(), new Axis(point(), 1 << 30, 0), new DimensionBounds(-64, 320, 29_999_000),
                    new GenerationConfig(1, 1, 2048, 4, 150000, 256, 512,
                            64L << 20, 64L << 20, 32L << 20, HASH), HASH, HASH, HASH, HASH);
            var intent = new BlockEntityIntent(point(), "minecraft:campfire", site, 0, Map.of());
            var marker = new TerrainMarkers.Marker(HASH, HASH, HASH, 1, true,
                    List.of(), List.of(intent), List.of(), Map.of(site, DecayState.INTACT));
            chunk.setAttached(TerrainMarkers.PRODUCTION, marker);
            chunk.setAttached(TerrainMarkers.OWNERSHIP,
                    new TerrainMarkers.Ownership(1, Set.of(point()), Set.of(point())));
            sites = new SiteRuntimeIndex(recipe);
            sites.loaded(chunk, marker);
            ledger = new BeaconLedger(session, site.wallId(), log, Runnable::run,
                    new GameplayTypes.BeaconProgress(0, 0, 10, false, true));
            ignition = new IgnitionService(session, sites, ledger);
            player = helper.makeMockServerPlayerInLevel();
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.TORCH, 2));
        }

        Point3i point() { return new Point3i(pos.getX(), pos.getY(), pos.getZ()); }
        BlockHitResult hit() { return new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false); }
        UseOnContext context() {
            return new UseOnContext(level, player, InteractionHand.MAIN_HAND, player.getMainHandItem(), hit()) {};
        }
        boolean lit() { return chunk.getBlockState(pos).getValue(CampfireBlock.LIT); }

        void reopen(GameTestHelper helper, LoadedSiteChunks early, boolean indexed, long expectedCount) {
            var session = UUID.randomUUID();
            try (var restored = new SiteRuntimeIndex(recipe);
                    var beacons = new BeaconLedger(session, recipe.wallId(), log, Runnable::run,
                            new GameplayTypes.BeaconProgress(log.sequence, 0, 10, false, true));
                    var garrison = new GarrisonController(session, level, recipe, log, restored)) {
                var ignition = new IgnitionService(session, restored, beacons);
                early.activate(level, restored, ignition, garrison);
                helper.assertTrue(restored.firepit(point()).isPresent() == indexed, "装配时仅恢复仍在场的区块");
                helper.assertTrue(beacons.creditedCount().orElseThrow() == expectedCount, "按台号恢复累计进度");
                if (expectedCount > 0) {
                    helper.assertTrue(beacons.isCredited(1).orElseThrow(), "指定台与累计进度一致");
                    LoadedSiteChunks.loaded(chunk, restored, ignition, garrison);
                    helper.assertTrue(beacons.creditedCount().orElseThrow() == expectedCount, "重复完工通知幂等");
                }
            }
        }

        @Override public void close() {
            ledger.close();
            sites.close();
            level.getServer().getPlayerList().remove(player);
            chunk.removeAttached(TerrainMarkers.OWNERSHIP);
            chunk.setBlockState(pos, previousBlock, false);
            if (previousMarker == null) chunk.removeAttached(TerrainMarkers.PRODUCTION);
            else chunk.setAttached(TerrainMarkers.PRODUCTION, previousMarker);
            if (previousOwnership == null) chunk.removeAttached(TerrainMarkers.OWNERSHIP);
            else chunk.setAttached(TerrainMarkers.OWNERSHIP, previousOwnership);
            if (previousTombstones == null) chunk.removeAttached(TerrainMarkers.TOMBSTONES);
            else chunk.setAttached(TerrainMarkers.TOMBSTONES, previousTombstones);
        }
    }

    /** 交互用例只控制持久回执，真实日志的重开与重试由HistoryJournalTest覆盖。 */
    private static final class ImmediateLog implements DurableLog {
        private long sequence;
        private final Map<String, Record> events = new java.util.HashMap<>();
        @Override public java.util.concurrent.CompletionStage<Receipt> append(Entry entry) {
            events.put(entry.eventKey(), new Record(++sequence, entry, HASH));
            return java.util.concurrent.CompletableFuture.completedFuture(
                    new Receipt(sequence, entry.eventKey(), HASH));
        }
        @Override public java.util.concurrent.CompletionStage<java.util.Optional<Record>> lookup(
                String type, String eventKey) {
            return java.util.concurrent.CompletableFuture.completedFuture(java.util.Optional.ofNullable(events.get(eventKey)));
        }
        @Override public java.util.concurrent.CompletionStage<HistoryTypes.BlobRef> storeBlob(String kind, byte[] bytes) {
            return java.util.concurrent.CompletableFuture.failedFuture(new UnsupportedOperationException());
        }
        @Override public java.util.concurrent.CompletionStage<byte[]> loadBlob(HistoryTypes.BlobRef ref) {
            return java.util.concurrent.CompletableFuture.failedFuture(new UnsupportedOperationException());
        }
        @Override public java.util.concurrent.CompletionStage<Void> flush() {
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }
        @Override public List<Record> replay(String type, long after, int limit) { return List.of(); }
        @Override public void close() {}
    }
}
