package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.OptionalInt;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;
import org.junit.jupiter.api.Test;

/** 验证选址失败汇总包含阶段与拒因计数。 */
final class RootSearchFailureDiagnosticsTest {

    private static final DimensionBounds BOUNDS = new DimensionBounds(-64, 320, 30_000_000);

    @Test
    void theFailureMessageCarriesTheCountsNeededToReadIt() {
        var domain = new SpawnDomain();
        domain.authorize(new ChunkKey("minecraft:overworld", -63, -63), 11);
        // 此夹具的所有基座均不满足支撑要求。
        var search = new RootSearch(new Point3i(-1000, 64, -1000), BOUNDS,
                domain.snapshot(), (o, c) -> false);
        var oracle = new DryFixture();

        WallFailure failure = assertThrows(WallFailure.class, () -> {
            while (search.advance(oracle, 64) != WorkState.DONE) { }
        });
        String message = failure.getMessage();

        assertTrue(message.contains("phase="), message);
        assertTrue(message.contains("ranked="), message);
        assertTrue(message.contains("coarseRejected="), message);
        assertTrue(message.contains("pads={"), message);
        // 拒绝统计应包含支撑失败。
        assertTrue(!message.contains("support=0"),
                "a pad was refused for support but the tally says zero: " + message);
    }

    /** 平坦干燥夹具，仅由地基判据决定准入。 */
    private static final class DryFixture implements NaturalTerrainOracle {
        private static final class Cursor implements ColumnCursor {
            private boolean done;
            public boolean done() { return done; }
        }

        @Override public ColumnCursor begin(int x, int z, SampleKind kind) {
            return new Cursor();
        }

        @Override public WorkState advance(ColumnCursor cursor, int limit) {
            ((Cursor) cursor).done = true;
            return WorkState.DONE;
        }

        @Override public ColumnSample finish(ColumnCursor cursor) {
            return new ColumnSample(64, OptionalInt.empty(), OptionalInt.empty(),
                    "minecraft:plains", Quality.REFERENCE, false);
        }

        @Override public String fingerprint() { return "0".repeat(64); }

        @Override public void close() { }
    }

    @Test
    void aRingWithNoAdmissibleCandidateStillYieldsTheBestOfWhatItMeasured() {
        var domain = new SpawnDomain();
        domain.authorize(new ChunkKey("minecraft:overworld", -63, -63), 11);
        var search = new RootSearch(new Point3i(-1000, 64, -1000), BOUNDS,
                domain.snapshot(), (o, c) -> true);
        // 每八格地形抬升 120 格，确保环上各窗口均超过起伏上限。
        var oracle = new SteepFixture();

        while (search.advance(oracle, 64) != WorkState.DONE) { }
        var selection = search.finish();

        assertTrue(selection.axis().origin().y() > 0, "the fallback must still produce a site");
    }

    /** 陡地备选也必须经过保护判定，起点高度取自入围候选自己的中心。 */
    @Test void steepFallbackStillRequestsAndHonorsStructureVotes() {
        var domain = new SpawnDomain();
        domain.authorize(new ChunkKey("minecraft:overworld", -63, -63), 11);
        var search = new RootSearch(new Point3i(-1000, 64, -1000), BOUNDS,
                domain.snapshot(), (o, c) -> true, true);
        var oracle = new SteepFixture();
        // 提供会进入生产结构投票的非空候选。
        while (!search.needsStructureScreen()) {
            org.junit.jupiter.api.Assertions.assertNotEquals(WorkState.DONE, search.advance(oracle, 256));
        }
        var pending = search.pendingStructureCandidates();
        assertTrue(!pending.isEmpty());
        for (var c : pending) {
            org.junit.jupiter.api.Assertions.assertEquals(64 + Math.floorMod(c.origin().x() / 8, 2) * 120, c.origin().y());
        }
        var denied = pending.stream().map(c -> new RootStructureScreen.Vote(c.radiusIndex(), c.angleIndex(),
                java.util.List.of(), java.util.Collections.nCopies(5, "STRUCTURE_CONFLICT"))).toList();
        org.junit.jupiter.api.Assertions.assertEquals(FailureCode.ROOT_NOT_FOUND,
                assertThrows(WallFailure.class, () -> search.acceptStructureVotes(denied)).code());
    }

    /** 大起伏保持干燥且有承重，便于只改变结构投票条件。 */
    private static final class SteepFixture implements NaturalTerrainOracle {
        private static final class Cursor implements ColumnCursor {
            private boolean done; private int x;
            public boolean done() { return done; }
        }

        @Override public ColumnCursor begin(int x, int z, SampleKind kind) {
            var cursor = new Cursor(); cursor.x = x; return cursor;
        }

        @Override public WorkState advance(ColumnCursor cursor, int limit) {
            ((Cursor) cursor).done = true;
            return WorkState.DONE;
        }

        @Override public ColumnSample finish(ColumnCursor cursor) {
            int height = 64 + Math.floorMod(((Cursor) cursor).x / 8, 2) * 120;
            return new ColumnSample(height, OptionalInt.empty(), OptionalInt.empty(),
                    "minecraft:plains", Quality.REFERENCE, false);
        }

        @Override public String fingerprint() { return "0".repeat(64); }

        @Override public void close() { }
    }
}
