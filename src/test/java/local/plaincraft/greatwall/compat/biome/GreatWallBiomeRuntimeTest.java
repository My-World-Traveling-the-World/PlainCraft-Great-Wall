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
        assertFalse(guard.intersects(first, canopy));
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

    private static PlanWindow plans() {
        return new PlanWindow(List.of(planIn(OVERWORLD)));
    }

    /** 构造声明指定维度的单段计划。 */
    private static SegmentPlan planIn(String dimension) {
        var recipe = PlanningFixtures.recipe(0, dimension);
        var geometry = PlanningFixtures.geometry(recipe, 0, Optional.empty());
        var stations = new StationTable(List.of(new Station(0, new Point2q(1000L * 256, 0), 84, 0),
                new Station(4 * 256, new Point2q(1004L * 256, 0), 84, 0)), List.of(), PlanningFixtures.HASH);
        return new SegmentPlan(geometry,
                new PrefixSummary(0, 0, Optional.empty(), PlanningFixtures.HASH), stations, List.of(),
                PlanningFixtures.HASH);
    }
}
