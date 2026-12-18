package local.plaincraft.greatwall.gametest;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import local.plaincraft.greatwall.gameplay.SiteRuntimeIndex;
import local.plaincraft.greatwall.gameplay.WallSpawnerGuard;
import local.plaincraft.greatwall.generation.TerrainMarkers;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.SpawnerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

/** 使用真实刷怪笼实体，覆盖普通笼、不同楼层、跨维度及替换后的归属撤销。 */
public final class WallSpawnerGuardGameTests implements FabricGameTest {
    private static final String HASH = "a".repeat(64);

    @GameTest(template = EMPTY_STRUCTURE, batch = "wall-cage-identity")
    public void nearbyGarrisonSlotsNeverClaimAnOrdinaryCage(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            fixture.install(false);
            helper.assertFalse(fixture.guard.tickOwned(fixture.block().getSpawner(),
                    helper.getLevel(), fixture.pos), "附近驻军点不能停用普通刷怪笼");
            fixture.install(true);
            helper.assertTrue(fixture.guard.tickOwned(fixture.block().getSpawner(),
                    helper.getLevel(), fixture.pos), "精确归属及实体都匹配才接管");
            fixture.chunk.setBlockState(fixture.pos.above(4), Blocks.SPAWNER.defaultBlockState(), false);
            var upper = (SpawnerBlockEntity) fixture.chunk.getBlockEntity(fixture.pos.above(4));
            helper.assertTrue(upper != null, "上层真实刷怪笼已创建");
            helper.assertFalse(fixture.guard.tickOwned(upper.getSpawner(),
                    helper.getLevel(), fixture.pos.above(4)), "同列不同高程的普通笼继续运行");
            var detached = new SpawnerBlockEntity(fixture.pos, Blocks.SPAWNER.defaultBlockState());
            helper.assertFalse(fixture.guard.tickOwned(detached.getSpawner(),
                    helper.getLevel(), fixture.pos), "同坐标的其他刷怪源不能冒用方块实体身份");
            var nether = helper.getLevel().getServer().getLevel(Level.NETHER);
            helper.assertTrue(nether != null, "测试服务端有下界");
            helper.assertFalse(fixture.guard.tickOwned(fixture.block().getSpawner(), nether, fixture.pos),
                    "主世界施工记录不能停用下界刷怪笼");
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, batch = "wall-cage-replacement")
    public void replacedOrIncompleteCagesLoseTheirWallOwnership(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            fixture.install(true);
            var original = fixture.block().getSpawner();
            helper.assertTrue(fixture.guard.tickOwned(original, helper.getLevel(), fixture.pos),
                    "替换前的实际归属有效");
            fixture.chunk.setBlockState(fixture.pos, Blocks.AIR.defaultBlockState(), false);
            fixture.chunk.setBlockState(fixture.pos, Blocks.SPAWNER.defaultBlockState(), false);
            helper.assertFalse(fixture.guard.tickOwned(fixture.block().getSpawner(),
                    helper.getLevel(), fixture.pos), "玩家重放同种笼仍由墓碑撤销归属");
            fixture.install(true);
            var marker = fixture.chunk.getAttached(TerrainMarkers.PRODUCTION);
            fixture.chunk.setAttached(TerrainMarkers.PRODUCTION, new TerrainMarkers.Marker(marker.recipe(),
                    marker.coverageHash(), marker.planHash(), marker.gateRevision(), false,
                    marker.walkwayFeet(), marker.gameplay(), marker.spawnSlots(), marker.realizedStates()));
            helper.assertFalse(fixture.guard.tickOwned(fixture.block().getSpawner(),
                    helper.getLevel(), fixture.pos), "历史热索引不能代替当前完整施工标记");
        }
        helper.succeed();
    }

    private static final class Fixture implements AutoCloseable {
        final BlockPos pos;
        final LevelChunk chunk;
        final SiteId site = new SiteId("spawner-fixture", SiteKind.ENEMY_TOWER, 1);
        final SiteRuntimeIndex index;
        final WallSpawnerGuard guard;
        final TerrainMarkers.Marker previousMarker;
        final TerrainMarkers.Ownership previousOwnership;
        final Set<Point3i> previousTombstones;
        final BlockState previousBlock;
        final BlockState previousUpper;

        Fixture(GameTestHelper helper) {
            pos = helper.absolutePos(new BlockPos(1, 2, 1));
            chunk = helper.getLevel().getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            helper.assertTrue(chunk != null, "测试只访问已有完整区块");
            previousMarker = chunk.getAttached(TerrainMarkers.PRODUCTION);
            previousOwnership = chunk.getAttached(TerrainMarkers.OWNERSHIP);
            previousTombstones = chunk.getAttached(TerrainMarkers.TOMBSTONES);
            previousBlock = chunk.getBlockState(pos);
            previousUpper = chunk.getBlockState(pos.above(4));
            var point = point();
            var recipe = new WorldRecipe(UUID.randomUUID(), site.wallId(), 0,
                    helper.getLevel().dimension().location().toString(), point, new Axis(point, 1 << 30, 0),
                    new DimensionBounds(-64, 320, 29_999_000),
                    new GenerationConfig(1, 1, 2048, 4, 150000, 256, 512, 8,
                            64L << 20, 64L << 20, 32L << 20, HASH), HASH, HASH, HASH, HASH);
            index = new SiteRuntimeIndex(recipe);
            guard = new WallSpawnerGuard(index);
        }

        Point3i point() { return new Point3i(pos.getX(), pos.getY(), pos.getZ()); }

        void install(boolean certified) {
            chunk.removeAttached(TerrainMarkers.OWNERSHIP);
            chunk.removeAttached(TerrainMarkers.TOMBSTONES);
            chunk.setBlockState(pos, Blocks.SPAWNER.defaultBlockState(), false);
            var intent = new BlockEntityIntent(point(), "minecraft:mob_spawner", site, 0, Map.of());
            var slot = new SpawnSlot(site, 0, point(), "minecraft:pillager");
            var marker = new TerrainMarkers.Marker(HASH, HASH, HASH, 7, true, List.of(),
                    certified ? List.of(intent) : List.of(), List.of(slot), Map.of(site, DecayState.INTACT));
            chunk.setAttached(TerrainMarkers.PRODUCTION, marker);
            chunk.setAttached(TerrainMarkers.OWNERSHIP, new TerrainMarkers.Ownership(7, Set.of(point()), Set.of()));
            index.unloaded(new ChunkKey(chunk.getLevel().dimension().location().toString(), chunk.getPos().x, chunk.getPos().z));
            index.loaded(chunk, marker);
        }

        SpawnerBlockEntity block() { return (SpawnerBlockEntity) chunk.getBlockEntity(pos); }

        @Override public void close() {
            index.close();
            chunk.removeAttached(TerrainMarkers.OWNERSHIP);
            chunk.setBlockState(pos, previousBlock, false);
            chunk.setBlockState(pos.above(4), previousUpper, false);
            if (previousMarker == null) chunk.removeAttached(TerrainMarkers.PRODUCTION);
            else chunk.setAttached(TerrainMarkers.PRODUCTION, previousMarker);
            if (previousOwnership == null) chunk.removeAttached(TerrainMarkers.OWNERSHIP);
            else chunk.setAttached(TerrainMarkers.OWNERSHIP, previousOwnership);
            if (previousTombstones == null) chunk.removeAttached(TerrainMarkers.TOMBSTONES);
            else chunk.setAttached(TerrainMarkers.TOMBSTONES, previousTombstones);
        }
    }
}
