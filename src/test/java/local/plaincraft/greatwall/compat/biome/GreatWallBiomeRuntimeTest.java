package local.plaincraft.greatwall.compat.biome;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import local.plaincraft.greatwall.generation.CorridorIndex;
import local.plaincraft.greatwall.generation.VegetationGuard;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.planning.PlanningFixtures;
import org.junit.jupiter.api.Test;

/** 验证主世界限制、身份缺失处理、发布掩码查询和关闭行为。身份绑定的注册表对象由对应入口验证。 */
final class GreatWallBiomeRuntimeTest {
    private static final String OVERWORLD = "minecraft:overworld";
    private static final UUID SESSION = UUID.fromString("00000000-0000-0000-0000-0000000000bb");
    private static final Executor DIRECT = Runnable::run;

    private static GreatWallBiomeRuntime runtime(String dimension) {
        return new GreatWallBiomeRuntime(SESSION, dimension, PlanningFixtures.HASH, 1L, DIRECT);
    }

    @Test void onlyTheOverworldMayOwnAnIdentity() {
        assertNotNull(runtime(OVERWORLD));
        // 构造阶段拒绝其他维度，保持掩码的主世界归属。
        assertThrows(IllegalArgumentException.class, () -> runtime("minecraft:the_nether"));
        assertThrows(IllegalArgumentException.class, () -> runtime("minecraft:the_end"));
        assertThrows(IllegalArgumentException.class, () -> runtime("some_mod:custom"));
    }

    @Test void unboundIdentityFailsClosedInsteadOfReturningNoBiome() {
        var runtime = runtime(OVERWORLD);
        assertFalse(runtime.identityBound());
        // 身份缺失时应明确失败，避免被解释为当前位置没有长城。
        assertThrows(WallFailure.class, runtime::requireIdentity);
    }

    @Test void missingMaskFailsClosedRatherThanLookingLikeNoCorridor() {
        var runtime = runtime(OVERWORLD);
        var owner = new ChunkKey(OVERWORLD, 3, 7);
        assertTrue(runtime.find(owner).isEmpty(), "an unpublished owner has no mask");
        assertThrows(WallFailure.class, () -> runtime.require(owner));
    }

    @Test void foreignDimensionNeverResolvesAMask() {
        var runtime = runtime(OVERWORLD);
        // 相同坐标在其他维度查询时不能读取主世界掩码。
        assertTrue(runtime.find(new ChunkKey("minecraft:the_nether", 3, 7)).isEmpty());
        assertEquals(0, runtime.leases());
    }

    @Test void publishingTwiceForOneOwnerIsAProtocolError() {
        var runtime = runtime(OVERWORLD);
        var owner = new ChunkKey(OVERWORLD, 0, 0);
        runtime.publish(owner, plans(), 1);
        assertEquals(1, runtime.leases());
        assertThrows(WallFailure.class, () -> runtime.publish(owner, plans(), 1),
                "a second lease for the same owner must not silently replace the first");
    }

    @Test void preparedCorridorIsSharedWhileEachOwnerKeepsItsOwnMaskAndLease() {
        var runtime = runtime(OVERWORLD);
        var guard = new VegetationGuard();
        var first = new ChunkKey(OVERWORLD, 62, 0);
        var second = new ChunkKey(OVERWORLD, 63, 0);
        var corridor = CorridorIndex.prepareStartupWindow(plans(), OVERWORLD);
        var a = runtime.publishPrepared(first, corridor, 1);
        var b = runtime.publishPrepared(second, corridor, 1);
        guard.publishPrepared(first, corridor);
        guard.publishPrepared(second, corridor);
        assertSame(corridor.boxes(), a.hardBoxes());
        assertSame(a.hardBoxes(), b.hardBoxes());
        assertNotEquals(a.domain(), b.domain());
        // 释放一个区块不能扯掉另一区块使用的完整保护范围。
        guard.release(first);
        runtime.release(first);
        var canopy = new Bounds(1000, 0, 50, 1001, 8, 66);
        assertTrue(guard.intersects(first, canopy), "相邻归属仍持有同一走廊时继续保护树冠");
        assertTrue(guard.intersects(second, canopy));
        assertSame(b, runtime.require(second));
        assertTrue(b.touchesHard(canopy));
    }

    @Test void refreshedRemoteSeamReplacesTheMaskWithoutLeakingALease() {
        var runtime = runtime(OVERWORLD);
        var owner = new ChunkKey(OVERWORLD, 62, 0);
        var firstCorridor = CorridorIndex.prepareStartupWindow(plans(), OVERWORLD);
        var secondCorridor = CorridorIndex.prepareStartupWindow(plans(), OVERWORLD);
        var first = runtime.refreshPrepared(owner, firstCorridor, 1);
        var second = runtime.refreshPrepared(owner, secondCorridor, 1);

        assertNotSame(first, second);
        assertSame(secondCorridor.boxes(), second.hardBoxes());
        assertSame(second, runtime.require(owner));
        assertEquals(1, runtime.leases());
        assertThrows(IllegalArgumentException.class, () -> runtime.refreshPrepared(
                new ChunkKey("minecraft:the_nether", 62, 0), secondCorridor, 1));
        runtime.closeAsync().join();
        assertEquals(0, runtime.leases());
        assertThrows(WallFailure.class, () -> runtime.refreshPrepared(owner, secondCorridor, 1));
    }

    @Test void adjacentOwnersCompileOnlyNewTilesAndMatchIndependentMasks() {
        var runtime = runtime(OVERWORLD);
        var corridor = CorridorIndex.prepareStartupWindow(plans(), OVERWORLD);
        for (int ownerX = 61; ownerX <= 62; ownerX++) {
            var owner = new ChunkKey(OVERWORLD, ownerX, 0);
            var shared = runtime.publishPrepared(owner, corridor, 1);
            var independent = RouteBiomeMask.compilePrepared(shared.key(), corridor, 1, ownerX * 16, 0);
            var domain = shared.domain();
            for (int x = domain.minX(); x < domain.maxXExclusive(); x++) {
                for (int z = domain.minZ(); z < domain.maxZExclusive(); z++) {
                    assertEquals(independent.hardAt(x, z), shared.hardAt(x, z));
                    assertEquals(independent.biomeAt(x, z), shared.biomeAt(x, z));
                    assertEquals(independent.lowAt(x, z), shared.lowAt(x, z));
                    assertEquals(independent.edgeAt(x, z), shared.edgeAt(x, z));
                }
            }
        }
        assertEquals(12L, runtime.diagnostics().get("mask-tiles-compiled"));
        assertEquals(6L, runtime.diagnostics().get("mask-tiles-reused"));
    }

    @Test void movingPublicationKeepsBoundedTilesWithoutInvalidatingPublishedMasks() {
        var runtime = runtime(OVERWORLD);
        var corridor = CorridorIndex.prepareStartupWindow(plans(), OVERWORLD);
        var firstOwner = new ChunkKey(OVERWORLD, 62, 0);
        var first = runtime.publishPrepared(firstOwner, corridor, 1);
        boolean before = first.hardAt(1000, 0);
        for (int x = 63; x < 162; x++) runtime.publishPrepared(new ChunkKey(OVERWORLD, x, 0), corridor, 1);
        assertEquals(306L, runtime.diagnostics().get("mask-tiles-compiled"));
        assertEquals(594L, runtime.diagnostics().get("mask-tiles-reused"));
        assertEquals(256, runtime.diagnostics().get("mask-tiles-retained"));
        assertEquals(before, first.hardAt(1000, 0), "淘汰复用缓存不能修改已发布的只读位图");
        assertSame(first, runtime.require(firstOwner));
        runtime.closeAsync().join();
        assertEquals(0, runtime.diagnostics().get("mask-tiles-retained"));
    }

    @Test void newCorridorVersionCannotReuseOldTileContents() {
        var runtime = runtime(OVERWORLD);
        var owner = new ChunkKey(OVERWORLD, 62, 0);
        var firstCorridor = CorridorIndex.prepareStartupWindow(plans(), OVERWORLD);
        var changed = new PlanWindow(List.of(planIn(OVERWORLD, 1300)));
        var nextCorridor = CorridorIndex.prepareStartupWindow(changed, OVERWORLD);
        var oldMask = runtime.refreshPrepared(owner, firstCorridor, 1);
        var newMask = runtime.refreshPrepared(owner, nextCorridor, 1);
        assertTrue(oldMask.hardAt(1000, 0));
        assertFalse(newMask.hardAt(1000, 0));
        assertEquals(18L, runtime.diagnostics().get("mask-tiles-compiled"));
        assertEquals(0L, runtime.diagnostics().get("mask-tiles-reused"));
        assertEquals(1, runtime.leases());
    }

    @Test void corruptOwnerKeyStillFailsClosed() {
        var runtime = runtime(OVERWORLD);
        // 主世界区块尚未发布时应明确报告缺失。
        assertTrue(runtime.find(new ChunkKey(OVERWORLD, 99, 99)).isEmpty());
        assertThrows(WallFailure.class, () -> runtime.require(new ChunkKey(OVERWORLD, 99, 99)));
    }

    @Test void planWindowFromAnotherDimensionIsRejected() {
        var runtime = runtime(OVERWORLD);
        var owner = new ChunkKey(OVERWORLD, 0, 0);
        // 构造走廊范围时拒绝维度不一致的计划。
        var foreign = new PlanWindow(List.of(planIn("minecraft:the_nether")));
        assertThrows(IllegalArgumentException.class, () -> runtime.publish(owner, foreign, 1));
        assertEquals(0, runtime.leases(), "a rejected window must not leave a lease behind");
    }

    @Test void releaseAndCloseAreIdempotentAndDrain() throws Exception {
        var runtime = runtime(OVERWORLD);
        var owner = new ChunkKey(OVERWORLD, 0, 0);
        runtime.publish(owner, plans(), 1);
        runtime.release(owner);
        assertEquals(0, runtime.leases());

        runtime.closeAsync().get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertTrue(runtime.closed());
        assertEquals(0, runtime.leases());
        // 重复关闭应保持安全。
        runtime.closeAsync().get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertTrue(runtime.closed());
        assertThrows(WallFailure.class, () -> runtime.publish(owner, plans(), 1));
    }

    @Test void biomeHaloWithoutAWallPlanStillResolvesItsPaintedQuart() {
        var runtime = runtime(OVERWORLD);
        var owner = new ChunkKey(OVERWORLD, 62, 0);
        var halo = new ChunkKey(OVERWORLD, 62, 7);
        var corridor = CorridorIndex.prepareStartupWindow(plans(), OVERWORLD);
        runtime.publishPrepared(owner, corridor, 1);
        var expected = RouteBiomeMask.compilePrepared(
                new RouteBiomeMask.MaskKey(SESSION, OVERWORLD, PlanningFixtures.HASH, 1, 62, 7),
                corridor, 0, 992, 112);
        assertTrue(expected.paintQuart(1000, 112), "反例必须位于群系外圈");
        var actual = runtime.find(halo).orElseThrow();
        assertTrue(actual.paintQuart(1000, 112));
        assertSame(actual, runtime.find(halo).orElseThrow(), "重复装饰查询应复用掩码");
        assertEquals(1, runtime.leases(), "外圈查询不能领取墙体施工租约");
        assertTrue(runtime.find(new ChunkKey(OVERWORLD, 200, 200)).isEmpty());
    }

    @Test void emptyOwnerMaskCannotHideAnotherPublishedCorridor() {
        var runtime = runtime(OVERWORLD);
        var halo = new ChunkKey(OVERWORLD, 62, 7);
        runtime.publishPrepared(halo,
                CorridorIndex.prepareStartupWindow(new PlanWindow(List.of()), OVERWORLD), 0);
        var wall = new ChunkKey(OVERWORLD, 62, 0);
        runtime.publishPrepared(wall, CorridorIndex.prepareStartupWindow(plans(), OVERWORLD), 1);
        assertTrue(runtime.require(halo).paintQuart(1000, 112));
        runtime.release(wall);
        assertFalse(runtime.require(halo).paintQuart(1000, 112), "最后引用释放后不保留旧外圈");
    }

    @Test void sharedHaloSurvivesOneReleaseButTracksReplacementAndLastRelease() {
        var runtime = runtime(OVERWORLD);
        var first = new ChunkKey(OVERWORLD, 62, 0);
        var second = new ChunkKey(OVERWORLD, 63, 0);
        var halo = new ChunkKey(OVERWORLD, 62, 7);
        var corridor = CorridorIndex.prepareStartupWindow(plans(), OVERWORLD);
        runtime.publishPrepared(first, corridor, 1);
        runtime.publishPrepared(second, corridor, 1);
        assertTrue(runtime.require(halo).paintQuart(1000, 112));
        runtime.release(first);
        assertTrue(runtime.require(halo).paintQuart(1000, 112));
        var replacement = CorridorIndex.prepareStartupWindow(
                new PlanWindow(List.of(planIn(OVERWORLD, 1300))), OVERWORLD);
        runtime.refreshPrepared(second, replacement, 1);
        assertTrue(runtime.find(halo).isEmpty(), "远段换版后不能命中旧走廊缓存");
        runtime.release(second);
        assertTrue(runtime.find(new ChunkKey(OVERWORLD, 81, 7)).isEmpty());
    }

    @Test void foreignReleaseCannotRemoveAnOverworldLease() {
        var runtime = runtime(OVERWORLD);
        var owner = new ChunkKey(OVERWORLD, 62, 0);
        var mask = runtime.publish(owner, plans(), 1);
        runtime.release(new ChunkKey("minecraft:the_nether", 62, 0));
        assertEquals(1, runtime.leases());
        assertSame(mask, runtime.require(owner));
    }

    @Test void haloCacheStaysBoundedAndDrainsWhenTheRuntimeCloses() {
        var runtime = runtime(OVERWORLD);
        runtime.publish(new ChunkKey(OVERWORLD, 62, 0), plans(), 1);
        int found = 0;
        for (int x = 54; x <= 72; x++) for (int z = -9; z <= 8; z++) {
            if (runtime.find(new ChunkKey(OVERWORLD, x, z)).isPresent()) found++;
        }
        assertTrue(found > 256, "反例须超过缓存容量");
        assertEquals(256, runtime.diagnostics().get("query-masks-retained"));
        assertEquals(1, runtime.leases());
        runtime.closeAsync().join();
        assertEquals(0, runtime.diagnostics().get("query-masks-retained"));
        assertEquals(0, runtime.diagnostics().get("published-corridors"));
        assertTrue(runtime.find(new ChunkKey(OVERWORLD, 62, 7)).isEmpty());
    }

    private static PlanWindow plans() {
        return new PlanWindow(List.of(planIn(OVERWORLD)));
    }

    /** 构造声明指定维度的单段计划。 */
    private static SegmentPlan planIn(String dimension) {
        return planIn(dimension, 1000);
    }

    private static SegmentPlan planIn(String dimension, int x) {
        var recipe = PlanningFixtures.recipe(0, dimension);
        var geometry = PlanningFixtures.geometry(recipe, 0, Optional.empty());
        var stations = new StationTable(List.of(new Station(0, new Point2q((long) x * 256, 0), 84, 0),
                new Station(4 * 256, new Point2q((long) (x + 4) * 256, 0), 84, 0)), List.of(), PlanningFixtures.HASH);
        return new SegmentPlan(geometry,
                new PrefixSummary(0, 0, Optional.empty(), PlanningFixtures.HASH), stations, List.of(),
                PlanningFixtures.HASH);
    }
}
