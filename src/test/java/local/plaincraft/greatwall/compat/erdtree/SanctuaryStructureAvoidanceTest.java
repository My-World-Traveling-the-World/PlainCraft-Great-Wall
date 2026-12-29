package local.plaincraft.greatwall.compat.erdtree;

import static org.junit.jupiter.api.Assertions.*;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.Bounds;
import local.plaincraft.greatwall.model.WallTypes.FailureCode;
import net.minecraft.server.level.ServerLevel;
import org.junit.jupiter.api.Test;

class SanctuaryStructureAvoidanceTest {
    private static final String TREE = "plaincraft_erdtree_sanctuary";
    private static final String CITY = "ac_nailong_1";

    @Test void loadedProvidersUseIndependentPersistedCirclesIncludingNegativeBoundaryColumns() {
        int[] city = {-12288, 5120, 1024};
        var providers = Map.<String, Function<ServerLevel, int[]>>of(
                TREE + ":bounds_v1", level -> new int[]{16384, -5120, 2600},
                CITY + ":bounds_v1", level -> city);
        for (var installed : java.util.List.of(Set.<String>of(), Set.of(TREE), Set.of(CITY), Set.of(TREE, CITY))) {
            var areas = SanctuaryAvoidance.freeze(null, installed::contains, key -> {
                assertTrue(installed.contains(key.split(":")[0]));
                return providers.get(key);
            });
            assertEquals(installed.size(), areas.circles().size());
            assertEquals(installed.contains(CITY), areas.contains(-12288 + 647, 5120));
            assertEquals(installed.contains(CITY), areas.contains(-12288 + 1024, 5120));
            assertFalse(areas.contains(-12288 + 1025, 5120));
            assertEquals(installed.contains(TREE), areas.contains(16384 - 2600, -5120));
            assertFalse(areas.contains(16384 - 2601, -5120));
            assertFalse(areas.contains(0, 0));
            assertFalse(areas.intersects(-11264, 5121, -11248, 5137));
            assertEquals(installed.contains(CITY), areas.intersects(-11264, 5120, -11248, 5136));
            assertEquals(installed.contains(CITY), areas.intersects(new Bounds(-13376, -60, 5119, -13311, 320, 5121)));
        }
        var first = SanctuaryAvoidance.freeze(null, CITY::equals, providers::get);
        city[0] = 12288;
        var second = SanctuaryAvoidance.freeze(null, CITY::equals, providers::get);
        assertTrue(first.contains(-12288, 5120));
        assertFalse(second.contains(-12288, 5120));
        assertTrue(second.contains(12288, 5120));
    }

    @Test void inactiveWorldDoesNotInventAnOriginAndMalformedProvidersFailExplicitly() {
        Function<ServerLevel, int[]> inactive = level -> null;
        assertFalse(SanctuaryAvoidance.freeze(null, id -> true, key -> inactive).active());
        assertFalse(SanctuaryAvoidance.freeze(null, CITY::equals, key -> inactive).contains(-544, -880));
        var mixed = SanctuaryAvoidance.freeze(null, id -> true, key -> key.startsWith(CITY) ? inactive
                : (Function<ServerLevel, int[]>) level -> new int[]{18000, 100, 2600});
        assertTrue(mixed.contains(18000, 100));
        assertFalse(mixed.contains(0, 0));
        for (int[] bad : new int[][]{{1, 2}, {1, 2, 0}, {1, 2, -1}}) {
            Function<ServerLevel, int[]> provider = level -> bad;
            var failure = assertThrows(WallFailure.class, () ->
                    SanctuaryAvoidance.freeze(null, CITY::equals, key -> provider));
            assertEquals(FailureCode.UNSUPPORTED_ADAPTER, failure.code());
            assertTrue(failure.getMessage().contains(CITY));
        }
    }

    @Test void snapshotAddsOnlyChunksWhoseCentresAreInsideEachIndependentCircle() {
        int[] city = {0, 0, 1024, 16};
        var providers = Map.<String, Function<ServerLevel, int[]>>of(
                CITY + ":bounds_v1", level -> city,
                TREE + ":bounds_v1", level -> new int[]{8192, -4096, 2600, 16});
        var snapshots = SanctuaryAvoidance.freeze(null, id -> true, providers::get);
        city[3] = 0;
        var mixed = SanctuaryAvoidance.freeze(null, id -> true, providers::get);
        // 圣名城块心 (-536,-872) 在圆内，西北角 (-544,-880) 在圆外。
        for (int x = -544; x < -528; x++)
            for (int z = -880; z < -864; z++) assertTrue(snapshots.contains(x, z));
        assertTrue(snapshots.intersects(-560, -880, -543, -879));
        assertFalse(snapshots.intersects(-560, -880, -544, -879));
        assertFalse(snapshots.contains(-545, -880));
        assertFalse(mixed.contains(-544, -880));
        assertFalse(mixed.intersects(-544, -880, -540, -876));
        assertTrue(snapshots.contains(1024, 0), "未注入区块中仍逐列保护圆周");
        assertFalse(snapshots.contains(1025, 0));
        assertTrue(mixed.contains(8192 - 1392, -4096 - 2208));
        assertFalse(mixed.contains(8192 - 1393, -4096 - 2208));
        assertFalse(new SanctuaryAvoidance(8192, -4096, 2600).contains(8192 - 1392, -4096 - 2208));
    }

    @Test void buildingsWhoseCentresLieOutsideTheSanctuaryStillRemainWhole() {
        var area = new SanctuaryAvoidance(0, 0, 2600);
        assertTrue(area.intersects(new Bounds(2599, 0, -3, 2630, 80, 3)));
        assertTrue(area.intersects(new Bounds(-2630, 0, -3, -2598, 80, 3)));
        assertFalse(area.intersects(new Bounds(2601, 0, 0, 2630, 80, 3)));
        assertFalse(SanctuaryAvoidance.none().intersects(new Bounds(0, 0, 0, 4, 80, 4)));
    }

    @Test void circleDoesNotExcludeTheWholeEnclosingSquare() {
        assertFalse(new SanctuaryAvoidance(0, 0, 2600)
                .intersects(new Bounds(2500, 0, 2500, 2510, 10, 2510)));
    }

    @Test void wholeChunkAndCanopyScreenMatchAnExhaustiveColumnScanAlongBothPerimeters() {
        // 跨过区块坐标零点，覆盖非整块对齐的圆心、快照角和闭圆相切。
        for (boolean injected : new boolean[]{false, true}) {
            var areas = new SanctuaryAvoidance(java.util.List.of(
                    new SanctuaryAvoidance.Circle(-2603, 9, 2600, injected),
                    new SanctuaryAvoidance.Circle(1029, -7, 1024, injected)));
            for (int z = -160; z <= 160; z += 16) {
                for (int x = -32; x <= 16; x += 16) {
                    checkBox(areas, x, z, 16, 16);
                    checkBox(areas, x + 9, z - 5, 15, 21);
                    checkBox(areas, x + 3, z + 5, 27, 9);
                }
            }
        }
    }

    private static void checkBox(SanctuaryAvoidance areas, int x, int z, int width, int depth) {
        boolean touched = false;
        for (int i = x; i < x + width; i++)
            for (int j = z; j < z + depth; j++) touched |= areas.contains(i, j);
        assertEquals(touched, areas.intersects(x, z, x + width, z + depth));
    }
}
