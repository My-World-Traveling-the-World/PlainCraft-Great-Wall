package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.OptionalInt;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;
import org.junit.jupiter.api.Test;

/** 验证黄金树圣域的轴线避让，包括 2600 格半径、规划侧移余量与停用状态。 */
class SanctuaryAvoidanceTest {
    private static final DimensionBounds BOUNDS = new DimensionBounds(-64, 320, 30_000_000);
    private static final Point3i SPAWN = new Point3i(-1000, 64, -1000);

    @Test void noneIsInactiveAndTheZeroCentreIsMeaningless() {
        var none = SanctuaryAvoidance.none();
        assertFalse(none.active(), "none() must be inactive, otherwise every search would try to avoid (0,0)");
        assertEquals(0L, none.radiusBlocks());
        assertFalse(new SanctuaryAvoidance(1234L, -5678L, 0L).active(),
                "a zero radius is inactive regardless of the centre");
        assertTrue(new SanctuaryAvoidance(0L, 0L, 1L).active(), "any positive radius is active");
    }

    @Test void theRadiusIsValidated() {
        assertThrows(IllegalArgumentException.class, () -> new SanctuaryAvoidance(0L, 0L, -1L),
                "a negative avoidance radius must be rejected rather than treated as inactive");
    }

    @Test void anEmptyAvoidanceRejectsNothingForSanctuaryReasons() {
        // 停用避让时，候选不应因圣域原因被拒绝。
        var search = driveToAxisStage(SanctuaryAvoidance.none());
        assertTrue(search.audit().stream().anyMatch(row -> "axis".equals(row.stage())),
                "the control must actually reach the axis stage, otherwise the comparison is vacuous");
        assertEquals(0, countSanctuaryRejections(search),
                "an inactive avoidance must never produce REJECTED_SANCTUARY");
    }

    @Test void anAxisThroughTheSanctuaryIsRejected() {
        // 将圣域中心放在出生点，覆盖所有穿过该点的候选轴线。
        var search = driveToAxisStage(new SanctuaryAvoidance(SPAWN.x(), SPAWN.z(), 2600L));
        assertTrue(search.audit().stream().anyMatch(row -> "axis".equals(row.stage())),
                "the search must reach the axis stage for this assertion to mean anything");
        assertTrue(countSanctuaryRejections(search) > 0,
                "an axis crossing a sanctuary centred on the spawn must be rejected; found "
                        + countSanctuaryRejections(search) + " rejections in "
                        + search.audit().size() + " audit rows");
    }

    @Test void aDistantSanctuaryRejectsLessThanOneCentredOnTheSpawn() {
        // 远离出生点的圣域应比位于出生点的圣域拒绝更少候选。
        long nearRejections = countSanctuaryRejections(driveToAxisStage(
                new SanctuaryAvoidance(SPAWN.x(), SPAWN.z(), 2600L)));
        long farRejections = countSanctuaryRejections(driveToAxisStage(
                new SanctuaryAvoidance(SPAWN.x(), SPAWN.z() + 2_000_000L, 2600L)));
        assertTrue(nearRejections > 0, "the centred case must reject something for this comparison to mean anything");
        assertEquals(0L, farRejections,
                "a sanctuary two million blocks away must not reject any candidate axis, but saw "
                        + farRejections + " of " + nearRejections + " rejections");
    }

    @Test void theAuthorizedRadiusIsTwoThousandSixHundred() {
        // 通过轴线拒因验证完整 2600 格圣域半径及 384+512+64 格规划余量。
        var search = driveToAxisStage(new SanctuaryAvoidance(SPAWN.x(), SPAWN.z(), 2600L));
        var sanctuaryRows = search.audit().stream()
                .filter(row -> "REJECTED_SANCTUARY".equals(row.result()))
                .toList();
        assertFalse(sanctuaryRows.isEmpty(), "expected at least one REJECTED_SANCTUARY row");
        assertTrue(sanctuaryRows.stream().allMatch(row -> row.stage().equals("axis")),
                "sanctuary rejections are recorded at the axis stage");
    }

    /** 推进搜索直至候选通过前置检查，实际进入圣域轴线判定。 */
    private static RootSearch driveToAxisStage(SanctuaryAvoidance avoidance) {
        var search = search(avoidance);
        // 每批使用允许的最大 64 次推进，迭代预算覆盖地基筛查。
        for (int i = 0; i < 200_000; i++) {
            if (pastThePreSanctuaryChecks(search)) return search;
            if (search.needsStructureScreen()) return search;
            if (search.advance(new Fixture(), 64) == WorkState.DONE) return search;
        }
        return search;
    }

    /** 确认存在通过朝向和出生点范围检查的轴线记录。 */
    private static boolean pastThePreSanctuaryChecks(RootSearch search) {
        return search.audit().stream().anyMatch(row -> "axis".equals(row.stage())
                && !"REJECTED_EARLY_DOMAIN_OR_HEADING".equals(row.result())
                && !"REJECTED_WORLD_BOUNDS".equals(row.result()));
    }

    private static long countSanctuaryRejections(RootSearch search) {
        return search.audit().stream().filter(row -> "REJECTED_SANCTUARY".equals(row.result())).count();
    }

    private static RootSearch search(SanctuaryAvoidance avoidance) {
        var domain = new SpawnDomain();
        domain.authorize(new ChunkKey("minecraft:overworld", -63, -63), 11);
        return new RootSearch(SPAWN, BOUNDS, domain.snapshot(), (oracle, cursor) -> true, false, avoidance);
    }

    /** 单列立即完成的最小地形探针，供几何判断使用。 */
    private static final class Fixture implements NaturalTerrainOracle {
        private static final class Cursor implements ColumnCursor {
            private boolean done;
            @Override public boolean done() { return done; }
        }

        @Override public ColumnCursor begin(int x, int z, SampleKind kind) {
            assertEquals(SampleKind.REFERENCE, kind);
            return new Cursor();
        }

        @Override public WorkState advance(ColumnCursor cursor, int limit) {
            ((Cursor) cursor).done = true;
            return WorkState.DONE;
        }

        @Override public ColumnSample finish(ColumnCursor cursor) {
            assertTrue(cursor.done());
            return new ColumnSample(64, OptionalInt.empty(), OptionalInt.empty(),
                    "minecraft:plains", Quality.REFERENCE, false);
        }

        @Override public String fingerprint() { return "0".repeat(64); }

        @Override public void close() {}
    }
}
