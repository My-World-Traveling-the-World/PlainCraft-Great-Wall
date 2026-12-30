package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.OptionalInt;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.Quality;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import org.junit.jupiter.api.Test;

class ReferenceColumnMemoTest {
    @Test void cancelledSupplementRetriesTheSurveyAndOnlyPublishesOnce() {
        try (var memo = new ReferenceColumnMemo(8);
             var oracle = new AnalyticTerrainOracle((x, z) -> fail("已有选线实测值"), false)) {
            var target = new WallFinePlanner.Target(0, 0, 0, 0, 0, 0);
            var water = AnalyticTerrainOracle.water(65, 53);
            memo.rememberSurvey(0L, water);
            var first = new SupplementalColumnCursor(java.util.List.of(target, target), memo);
            assertFalse(first.advance(oracle, 1));
            assertEquals(1, first.probed().size());
            first.abandon(oracle);
            assertTrue(memo.isEmpty());
            var retry = new SupplementalColumnCursor(java.util.List.of(target, target), memo);
            assertTrue(retry.advance(oracle, 2));
            assertEquals(2, retry.result().size());
            assertEquals(1, retry.probed().size());
            assertSame(water, retry.probed().getFirst().sample());
            assertEquals(0, oracle.begun());
        }
    }

    @Test void preliminarySurveysEvictIndependentlyAndReleaseOnHandoff() {
        var memo = new ReferenceColumnMemo(2);
        var actual = AnalyticTerrainOracle.dry(74);
        memo.putIfAbsent(1L, actual);
        memo.rememberSurvey(2L, actual);
        memo.rememberSurvey(3L, actual);
        memo.rememberSurvey(4L, actual);
        memo.rememberSurvey(5L, new ColumnSample(90, OptionalInt.empty(), OptionalInt.empty(),
                "minecraft:plains", Quality.COARSE, false));
        memo.rememberSurvey(6L, new ColumnSample(80, OptionalInt.empty(), OptionalInt.empty(),
                "minecraft:plains", Quality.REFERENCE, true));
        assertNull(memo.surveyed(2L));
        assertNull(memo.surveyed(5L));
        assertNull(memo.surveyed(6L));
        assertSame(actual, memo.surveyed(3L));
        assertNull(memo.get(3L));
        assertEquals(1, memo.size());
        memo.finishSurvey();
        memo.rememberSurvey(4L, actual);
        assertNull(memo.surveyed(4L));
        assertSame(actual, memo.get(1L));
    }

    @Test void boundedCompletedColumnsKeepTheOriginalEvidenceAndExcludeIncompleteSamples() {
        var memo = new ReferenceColumnMemo(2);
        var original = AnalyticTerrainOracle.water(75, 70);
        memo.putIfAbsent(1L, original);
        memo.putIfAbsent(2L, AnalyticTerrainOracle.dry(80));
        memo.putIfAbsent(3L, new ColumnSample(90, OptionalInt.empty(), OptionalInt.empty(),
                "minecraft:plains", Quality.COARSE, false));
        memo.putIfAbsent(4L, new ColumnSample(100, OptionalInt.empty(), OptionalInt.empty(),
                "minecraft:plains", Quality.REFERENCE, true));
        assertEquals(2, memo.size());
        assertSame(original, memo.get(1L));
        assertSame(original, memo.putIfAbsent(1L, AnalyticTerrainOracle.dry(81)));
        memo.putIfAbsent(5L, AnalyticTerrainOracle.dry(82));
        assertEquals(2, memo.size());
        assertNull(memo.get(1L));
        assertNotNull(memo.get(2L));
        assertNotNull(memo.get(5L));
        memo.clear();
        assertTrue(memo.isEmpty());
    }

    @Test void closingReleasesEvidenceAndRejectsLateCompletedColumns() {
        var memo = new ReferenceColumnMemo(2);
        memo.putIfAbsent(1L, AnalyticTerrainOracle.dry(70));
        memo.close();
        assertTrue(memo.isEmpty());
        memo.putIfAbsent(2L, AnalyticTerrainOracle.dry(80));
        assertTrue(memo.isEmpty(), "关闭后到达的原生采样结果不能重新持有世界证据");
        memo.close();
    }
}
