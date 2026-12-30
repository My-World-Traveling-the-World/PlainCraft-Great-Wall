package local.plaincraft.greatwall.terrain;

import java.util.*;
import java.util.function.BiFunction;
import local.plaincraft.greatwall.geometry.ArcLength;
import local.plaincraft.greatwall.model.WallTypes.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.junit.jupiter.api.Assertions.*;

/** 相同水宽分别用河流和原始海洋群系验证，不能只把旧阈值整体放大。 */
class ContinuousWallHydrologyTest {
    @Test void parallelTraceKeepsCrossSeamClassificationAndChargesEvenWhenDeliveredInReverse() {
        var routes = new RouteNeighborhood(route(1), Optional.of(route(0)), Optional.of(route(2)));
        var classifier = new HydrologyClassifier(512);
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> x >= 1810 && x < 2430
                ? new ColumnSample(30, OptionalInt.of(63), OptionalInt.of(30), "minecraft:ocean", Quality.REFERENCE, false)
                : AnalyticTerrainOracle.dry(74);
        var coordinates = new LinkedHashMap<List<Integer>, ColumnSample>();
        var parallel = classifier.prepareRouteSpan(routes, 24000);
        parallel.visitTrace((x, z) -> coordinates.put(List.of(x, z), terrain.apply(x, z)));
        assertFalse(coordinates.isEmpty());
        coordinates.reversed().forEach((key, sample) -> parallel.provide(key.get(0), key.get(1), sample));
        try (var baseline = new AnalyticTerrainOracle(terrain, true);
             var unexpected = new AnalyticTerrainOracle((x, z) -> fail("批采命中后重复查询 " + x + "," + z), true)) {
            var sequential = classifier.begin(routes, baseline, 24000, true);
            parallel.bind(unexpected);
            while (!sequential.done()) classifier.advance(sequential, 256);
            while (!parallel.done()) classifier.advance(parallel, 47);
            assertFalse(classifier.finish(sequential).isEmpty());
            assertEquals(classifier.finish(sequential), classifier.finish(parallel));
            assertEquals(sequential.logicalColumns(), parallel.logicalColumns());
        }
    }

    @Test void forcedCompletionReturnsTheOpenColumnWithoutMoreSampling() {
        var routes = new RouteNeighborhood(route(0), Optional.empty(), Optional.of(route(1)));
        var oracle = new NaturalTerrainOracle() {
            ColumnCursor active;
            int abandoned;
            @Override public ColumnCursor begin(int x, int z, SampleKind kind) {
                assertNull(active);
                return active = () -> false;
            }
            @Override public WorkState advance(ColumnCursor cursor, int limit) {
                throw new AssertionError("强制结案不得继续探测");
            }
            @Override public ColumnSample finish(ColumnCursor cursor) {
                throw new AssertionError("未完成列必须归还");
            }
            @Override public void abandon(ColumnCursor cursor) {
                assertSame(active, cursor); active = null; abandoned++;
            }
            @Override public String fingerprint() { return "fixture"; }
            @Override public void close() { }
        };
        var classifier = new HydrologyClassifier(512);
        var cursor = classifier.begin(routes, oracle, 24000, true);
        classifier.advance(cursor, 1);
        assertNotNull(oracle.active);
        assertThrows(local.plaincraft.greatwall.model.WallFailure.class, () -> classifier.forceComplete(cursor));
        assertNull(oracle.active);
        assertEquals(1, oracle.abandoned);
        assertNotNull(oracle.begin(0, 0, SampleKind.REFERENCE));
    }

    @Test void riverConnectedToAnOceanKeepsItsOwnWallAndBudgetCannotPretendToBeAnOcean() {
        var routes = new RouteNeighborhood(route(0), Optional.empty(), Optional.of(route(1)));
        try (var oracle = new AnalyticTerrainOracle((x,z) -> x >= 100 && x < 1200
                ? new ColumnSample(30, OptionalInt.of(63), OptionalInt.of(30),
                        x < 600 ? "minecraft:river" : "minecraft:ocean", Quality.REFERENCE, false)
                : AnalyticTerrainOracle.dry(64), true)) {
            var classifier = new HydrologyClassifier(512);
            var cursor = classifier.begin(routes, oracle, 24000, true);
            while (!cursor.done()) classifier.advance(cursor, 256);
            var water = classifier.finish(cursor);
            assertEquals(2, water.size());
            assertEquals(WaterClass.NARROW, water.getFirst().classification());
            assertEquals(600L * 256, water.getFirst().crossing().toQ8());
            assertEquals(WaterClass.WIDE, water.getLast().classification());
            var unfinished = classifier.begin(routes, oracle, 24000, true);
            assertThrows(local.plaincraft.greatwall.model.WallFailure.class, () -> classifier.forceComplete(unfinished));
        }
    }
    @Test void riversAndLakesRemainContinuousBeyondTheOldFiftyBlockLimit() {
        assertEquals(WaterClass.NARROW, classify(0, 600, "minecraft:river", 512).classification());
        assertEquals(WaterClass.NARROW, classify(0, 600, "example:lake", 512).classification());
        assertEquals(WaterClass.NARROW, classify(0, 600, "oceanmod:lake", 512).classification());
        assertEquals(WaterClass.NARROW, classify(0, 600, "pack:seasonal_lake", 512).classification());
        assertEquals(WaterClass.WIDE, classify(0, 600, "pack:deep_sea", 512).classification());
    }
    @Test void oceanThresholdIncludesEqualityAndReadsTheConfiguredValue() {
        assertEquals(WaterClass.NARROW, classify(0, 511, "minecraft:ocean", 512).classification());
        assertEquals(WaterClass.WIDE, classify(0, 512, "minecraft:ocean", 512).classification());
        assertEquals(WaterClass.NARROW, classify(0, 512, "minecraft:ocean", 1024).classification());
    }

    @ParameterizedTest
    @CsvSource({"512,511,NARROW", "512,512,NARROW", "512,513,WIDE", "64,64,NARROW",
            "64,65,WIDE", "2048,2048,NARROW", "2048,2049,WIDE"})
    void crossingLimitIncludesTheLastAllowedBlockOnEitherSideOfASeam(int limit, int width, WaterClass expected) {
        var classifier = HydrologyClassifier.withOceanCrossingLimit(limit, 0);
        var ocean = ocean();
        // 一侧只有一格水，另一侧必须取到完整上限才能分清上限和上限加一。
        for (int start : List.of(2049 - width, 2047)) {
            BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> x >= start && x < start + width
                    ? ocean : AnalyticTerrainOracle.dry(64);
            for (int segment = 0; segment <= 1; segment++) {
                var water = classify(classifier, segment, terrain, segment == 0 ? 1 : 256);
                assertEquals(1, water.size());
                var crossing = water.getFirst();
                assertEquals(expected, crossing.classification());
                assertEquals(width * 256L, crossing.crossingSpanQ8());
                assertEquals(start * 256L, crossing.crossing().fromQ8() + segment * 2048L * 256);
            }
        }
    }

    @Test void finiteRouteStopsMeasuringAtItsLastPointInBothWindows() {
        var classifier = HydrologyClassifier.withOceanCrossingLimit(512, 2312);
        var ocean = ocean();
        for (int segment = 0; segment <= 1; segment++) {
            var water = classify(classifier, segment, (x, z) -> {
                assertTrue(x <= 2312, "末段插值余量不应计入海面");
                return x >= 1800 ? ocean : AnalyticTerrainOracle.dry(64);
            }, 256);
            assertEquals(1, water.size());
            assertEquals(WaterClass.NARROW, water.getFirst().classification());
            assertEquals(512 * 256L, water.getFirst().crossingSpanQ8());
        }
    }

    @Test void anExtraQ8UnitOnADiagonalAlreadyExceedsTheLimit() {
        var classifier = HydrologyClassifier.withOceanCrossingLimit(512, 0);
        var line = route(0);
        var points = new ArrayList<>(line.points());
        // 这条边的长度按 Q8 取整为 257，沿 X 看仍是 512 格水面。
        for (int i = 300; i < points.size(); i++) {
            var point = points.get(i);
            points.set(i, new Point2q(point.xQ8(), point.zQ8() + 23));
        }
        var end = new Boundary(1, points.getLast(), 84, line.hash());
        var bent = new RouteShape(line.key(), points, ArcLength.accumulate(points), line.start(), end, 0, 0, 0, line.hash());
        var routes = new RouteNeighborhood(bent, Optional.empty(), Optional.empty());
        var sea = ocean();
        try (var oracle = new AnalyticTerrainOracle((x, z) -> x >= 100 && x < 612
                ? sea : AnalyticTerrainOracle.dry(64), true)) {
            var cursor = classifier.begin(routes, oracle, 24000, true);
            while (!cursor.done()) classifier.advance(cursor, 256);
            var water = classifier.finish(cursor).getFirst();
            assertEquals(512 * 256L + 1, water.crossingSpanQ8());
            assertEquals(WaterClass.WIDE, water.classification());
        }
    }

    @Test void shortInlandWaterAtBothOceanEdgesKeepsItsOwnCrossing() {
        var sea = ocean();
        var river = AnalyticTerrainOracle.water(63, 30);
        var lake = new ColumnSample(30, OptionalInt.of(63), OptionalInt.of(30), "example:lake",
                Quality.REFERENCE, false, AnalyticTerrainOracle.stoneSupport());
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> {
            if (x < 80 || x >= 630) return AnalyticTerrainOracle.dry(64);
            if (x < 100) return river;
            return x < 613 ? sea : lake;
        };
        var legacy = classify(0, terrain, 64);
        assertEquals(1, legacy.stream().map(WaterEvidence::inputHash).distinct().count());
        var water = classify(HydrologyClassifier.withOceanCrossingLimit(512, 0), 0, terrain, 64);
        assertEquals(List.of(WaterClass.NARROW, WaterClass.WIDE, WaterClass.NARROW),
                water.stream().map(WaterEvidence::classification).toList());
        assertEquals(new ArcInterval(112L * 256, 601L * 256), SeaShore.gap(water.get(1), water));
    }

    @Test void missingBedSplitsTheSeaBeforeMeasuringAndLongInlandWaterStillCrosses() {
        var classifier = HydrologyClassifier.withOceanCrossingLimit(512, 0);
        var ocean = ocean();
        var missing = new ColumnSample(30, OptionalInt.of(63), OptionalInt.empty(),
                "minecraft:ocean", Quality.REFERENCE, false);
        var river = AnalyticTerrainOracle.water(63, 30);
        var water = classify(classifier, 0, (x, z) -> {
            if (x < 100 || x >= 1800) return AnalyticTerrainOracle.dry(64);
            if (x == 612) return missing;
            return x < 1126 ? ocean : river;
        }, 64);
        assertEquals(List.of(WaterClass.NARROW, WaterClass.SUPPORT_GAP, WaterClass.WIDE, WaterClass.NARROW),
                water.stream().map(WaterEvidence::classification).toList());
        assertEquals(List.of(512L, 1L, 513L, 674L),
                water.stream().map(w -> w.crossingSpanQ8() / 256).toList());
    }

    private static ColumnSample ocean() {
        return new ColumnSample(30, OptionalInt.of(63), OptionalInt.of(30), "minecraft:ocean",
                Quality.REFERENCE, false, AnalyticTerrainOracle.stoneSupport());
    }

    @Test void aSeaAcrossTheSegmentSeamHasTheSameDecisionOnBothSides() {
        var a = classify(0, 600, "minecraft:ocean", 512);
        var b = classify(1, 600, "minecraft:ocean", 512);
        assertEquals(WaterClass.WIDE, a.classification());
        assertEquals(a.classification(), b.classification());
        assertEquals(a.crossing().fromQ8(), b.crossing().fromQ8() + 2048L * 256);
        assertEquals(a.crossing().toQ8(), b.crossing().toQ8() + 2048L * 256);
    }
    @Test void incompleteRiverEvidenceOnlyGapsTheUncertifiedColumn() {
        var river = AnalyticTerrainOracle.water(63, 30);
        var incomplete = List.of(
                new ColumnSample(30, OptionalInt.of(63), OptionalInt.of(30), "minecraft:river", Quality.CENSORED, false),
                new ColumnSample(30, OptionalInt.of(63), OptionalInt.of(30), "minecraft:river", Quality.REFERENCE, true),
                new ColumnSample(30, OptionalInt.of(63), OptionalInt.empty(), "minecraft:river", Quality.REFERENCE, false),
                new ColumnSample(63, OptionalInt.of(63), OptionalInt.of(63), "minecraft:river", Quality.REFERENCE, false));
        for (var sample : incomplete) {
            BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> x == 850 ? sample
                    : x >= 100 && x < 1600 ? river : AnalyticTerrainOracle.dry(64);
            var water = classify(0, terrain, 256);
            assertEquals(List.of(WaterClass.NARROW, WaterClass.SUPPORT_GAP, WaterClass.NARROW),
                    water.stream().map(WaterEvidence::classification).toList());
            assertEquals(List.of(new ArcInterval(100L * 256, 850L * 256),
                            new ArcInterval(850L * 256, 851L * 256), new ArcInterval(851L * 256, 1600L * 256)),
                    water.stream().map(WaterEvidence::crossing).toList());
            assertEquals(water, classify(0, terrain, 1));
        }
    }
    @Test void incompleteOceanEvidenceKeepsCertifiedSeaSpansOnBothSides() {
        var ocean = new ColumnSample(30, OptionalInt.of(63), OptionalInt.of(30),
                "minecraft:ocean", Quality.REFERENCE, false);
        var incomplete = new ColumnSample(30, OptionalInt.of(63), OptionalInt.empty(),
                "minecraft:ocean", Quality.REFERENCE, false);
        var water = classify(0, (x, z) -> x == 850 ? incomplete
                : x >= 100 && x < 1600 ? ocean : AnalyticTerrainOracle.dry(64), 256);
        assertEquals(List.of(WaterClass.WIDE, WaterClass.SUPPORT_GAP, WaterClass.WIDE),
                water.stream().map(WaterEvidence::classification).toList());
        assertEquals(new ArcInterval(850L * 256, 851L * 256), water.get(1).crossing());
    }
    @Test void incompleteRiverColumnsAcrossTheSeamHaveTheSameLocalGapOnBothSides() {
        var incomplete = new ColumnSample(30, OptionalInt.of(63), OptionalInt.empty(),
                "minecraft:river", Quality.REFERENCE, false);
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> x >= 2047 && x < 2049 ? incomplete
                : x >= 1800 && x < 2400 ? AnalyticTerrainOracle.water(63, 30) : AnalyticTerrainOracle.dry(64);
        var left = classify(0, terrain, 256);
        var right = classify(1, terrain, 256);
        assertEquals(List.of(WaterClass.NARROW, WaterClass.SUPPORT_GAP),
                left.stream().map(WaterEvidence::classification).toList());
        assertEquals(List.of(WaterClass.SUPPORT_GAP, WaterClass.NARROW),
                right.stream().map(WaterEvidence::classification).toList());
        assertEquals(left.getLast().crossing().fromQ8(), right.getFirst().crossing().fromQ8() + 2048L * 256);
        assertEquals(left.getLast().crossing().toQ8(), right.getFirst().crossing().toQ8() + 2048L * 256);
        assertEquals(512, left.getLast().crossingSpanQ8());
    }
    private static List<WaterEvidence> classify(int segment,
            BiFunction<Integer, Integer, ColumnSample> terrain, int slice) {
        return classify(new HydrologyClassifier(512), segment, terrain, slice);
    }
    private static List<WaterEvidence> classify(HydrologyClassifier classifier, int segment,
            BiFunction<Integer, Integer, ColumnSample> terrain, int slice) {
        var routes = new RouteNeighborhood(route(segment), segment == 0 ? Optional.empty() : Optional.of(route(segment - 1)),
                Optional.of(route(segment + 1)));
        try (var oracle = new AnalyticTerrainOracle(terrain, true)) {
            var cursor = classifier.begin(routes, oracle, 24000, true);
            while (!cursor.done()) classifier.advance(cursor, slice);
            return classifier.finish(cursor);
        }
    }
    private static WaterEvidence classify(int segment, int width, String biome, int threshold) {
        var routes = new RouteNeighborhood(route(segment), segment == 0 ? Optional.empty() : Optional.of(route(segment - 1)),
                Optional.of(route(segment + 1)));
        int begin = width == 600 ? 1800 : 100;
        try (var oracle = new AnalyticTerrainOracle((x,z) -> x >= begin && x < begin + width
                ? new ColumnSample(30, OptionalInt.of(63), OptionalInt.of(30), biome, Quality.REFERENCE, false)
                : AnalyticTerrainOracle.dry(64), true)) {
            var classifier = new HydrologyClassifier(threshold);
            var cursor = classifier.begin(routes, oracle, 24000, true);
            while (!cursor.done()) classifier.advance(cursor, 256);
            var waters = classifier.finish(cursor);
            assertEquals(1, waters.size());
            return waters.getFirst();
        }
    }
    private static RouteShape route(int segment) {
        var points = new ArrayList<Point2q>();
        for (int i = 0; i <= 2048; i++) points.add(new Point2q((segment * 2048L + i) * 256 + 128, 128));
        String hash = "0".repeat(64);
        return new RouteShape(new SegmentKey(hash, "minecraft:overworld", segment), points, ArcLength.accumulate(points),
                new Boundary(segment, points.getFirst(), 84, hash), new Boundary(segment + 1, points.getLast(), 84, hash), 0, 0, 0, hash);
    }
}
