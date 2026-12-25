package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.OptionalInt;
import local.plaincraft.greatwall.model.WallTypes.*;
import org.junit.jupiter.api.Test;

class FineHeightIndexTest {
    @Test void capturedSupportReplacesHeightOnlyEvidenceAndNaturalGapsWinInBothOrders() {
        var unknown = column(1, 2, 64);
        var captured = new WallFinePlanner.FineColumn(1, 2, 0,
                local.plaincraft.greatwall.terrain.AnalyticTerrainOracle.dry(64));
        var layers = new java.util.ArrayList<>(captured.sample().foundationSupport());
        layers.set(1, new SupportLayer(new BlockSpec("minecraft:cave_air", java.util.Map.of()), false));
        var gap = new WallFinePlanner.FineColumn(1, 2, 0, new ColumnSample(64, OptionalInt.empty(),
                OptionalInt.empty(), "minecraft:plains", Quality.REFERENCE, false, layers));
        for (var order : List.of(List.of(unknown, captured), List.of(captured, unknown)))
            assertEquals(captured.sample(), FineHeightIndex.of(order, true).at(1, 2));
        for (var order : List.of(List.of(captured, gap), List.of(gap, captured)))
            assertEquals(gap.sample(), FineHeightIndex.of(order, true).at(1, 2));
        assertEquals(captured.sample(), FineHeightIndex.of(List.of(unknown), true)
                .withSupplemental(List.of(captured)).at(1, 2));
    }

    private static WallFinePlanner.FineColumn column(int x, int z, int ground) {
        return new WallFinePlanner.FineColumn(x, z, 0,
                new ColumnSample(ground, OptionalInt.empty(), OptionalInt.empty(), "minecraft:plains", Quality.REFERENCE, false));
    }

    @Test void lookupByCoordinate() {
        var index = FineHeightIndex.of(List.of(
                column(1000, 0, 70),
                column(1001, 0, 72),
                column(1000, 1, 71)));
        assertEquals(3, index.size());
        assertEquals(70, index.at(1000, 0).groundTopY());
        assertEquals(72, index.at(1001, 0).groundTopY());
        assertEquals(71, index.at(1000, 1).groundTopY());
    }

    @Test void missingCoordinateReturnsNull() {
        var index = FineHeightIndex.of(List.of(column(1000, 0, 70)));
        assertNull(index.at(999, 0));
        assertFalse(index.contains(999, 0));
        assertTrue(index.contains(1000, 0));
    }

    @Test void negativeCoordinatesAreDistinct() {
        var index = FineHeightIndex.of(List.of(
                column(-1000, -500, 60),
                column(1000, 500, 80)));
        assertEquals(60, index.at(-1000, -500).groundTopY());
        assertEquals(80, index.at(1000, 500).groundTopY());
    }

    private static WallFinePlanner.FineColumn sample(int x, int z, int lateral, int ground, int waterTop,
            Quality quality) {
        return new WallFinePlanner.FineColumn(x, z, lateral, new ColumnSample(ground,
                waterTop == Integer.MIN_VALUE ? OptionalInt.empty() : OptionalInt.of(waterTop),
                waterTop == Integer.MIN_VALUE ? OptionalInt.empty() : OptionalInt.of(waterTop - 4),
                "minecraft:plains", quality, false));
    }

    private static int lateralAt(FineHeightIndex index, int x, int z) {
        return index.columns().stream()
                .filter(column -> column.x() == x && column.z() == z)
                .findFirst().orElseThrow().lateral();
    }

    @Test void overlappingCrossSectionsResolveTheSameWayInEitherArrivalOrder() {
        // 同坐标分别提供实测高度 70 和邻列回填高度 72，核对冲突裁决与输入顺序无关。
        var probed = sample(1000, 0, 0, 70, Integer.MIN_VALUE, Quality.REFERENCE);
        var filled = sample(1000, 0, 3, 72, Integer.MIN_VALUE, Quality.REFERENCE);
        var forward = FineHeightIndex.of(List.of(probed, filled));
        var reverse = FineHeightIndex.of(List.of(filled, probed));
        assertEquals(1, forward.size());
        assertEquals(72, forward.at(1000, 0).groundTopY());
        assertEquals(72, reverse.at(1000, 0).groundTopY());
        assertEquals(forward.at(1000, 0), reverse.at(1000, 0));
    }

    @Test void conflictKeepsTheWaterReportOverAFilledNeighbour() {
        // 水体实测证据应优先于更高的干地回填值。
        var wetProbe = sample(1000, 0, 0, 70, 66, Quality.REFERENCE);
        var dryFill = sample(1000, 0, 4, 75, Integer.MIN_VALUE, Quality.REFERENCE);
        for (var order : List.of(List.of(wetProbe, dryFill), List.of(dryFill, wetProbe))) {
            var index = FineHeightIndex.of(order);
            assertEquals(OptionalInt.of(66), index.at(1000, 0).waterTopY());
            assertEquals(62, index.at(1000, 0).bedTopY().orElseThrow());
            assertEquals(70, index.at(1000, 0).groundTopY());
        }
    }

    @Test void conflictFallsBackToQualityThenLateral() {
        var coarse = sample(1000, 0, 0, 70, Integer.MIN_VALUE, Quality.COARSE);
        var reference = sample(1000, 0, 5, 70, Integer.MIN_VALUE, Quality.REFERENCE);
        assertEquals(Quality.REFERENCE, FineHeightIndex.of(List.of(coarse, reference)).at(1000, 0).quality());
        assertEquals(Quality.REFERENCE, FineHeightIndex.of(List.of(reference, coarse)).at(1000, 0).quality());
        // 相同采样内容按较小横向偏移绝对值裁决。
        var far = sample(1001, 0, 5, 70, Integer.MIN_VALUE, Quality.REFERENCE);
        var near = sample(1001, 0, -2, 70, Integer.MIN_VALUE, Quality.REFERENCE);
        assertEquals(-2, lateralAt(FineHeightIndex.of(List.of(far, near)), 1001, 0));
        assertEquals(-2, lateralAt(FineHeightIndex.of(List.of(near, far)), 1001, 0));
    }

    @Test void reorderedOverlapsProduceTheSameIndexColumnForColumn() {
        var columns = new java.util.ArrayList<WallFinePlanner.FineColumn>();
        for (int x = 0; x < 40; x++) {
            columns.add(sample(x, 0, 0, 64 + x, Integer.MIN_VALUE, Quality.REFERENCE));
            columns.add(sample(x, 0, 1, 64 + x + (x % 3), Integer.MIN_VALUE, Quality.COARSE));
            columns.add(sample(x, 0, -1, 64 + x - (x % 2), x % 5 == 0 ? 62 : Integer.MIN_VALUE, Quality.REFERENCE));
        }
        var reversed = new java.util.ArrayList<>(columns);
        java.util.Collections.reverse(reversed);
        var first = FineHeightIndex.of(columns);
        var second = FineHeightIndex.of(reversed);
        assertEquals(first.size(), second.size());
        for (int x = 0; x < 40; x++) {
            assertEquals(first.at(x, 0), second.at(x, 0), "column x=" + x);
        }
    }

    /** 遍历此样本集中的地形字段，核对比较并列时采样内容相同。路线截面身份不在该样本集的变更范围内。 */
    @Test void tiedConflictCandidatesHaveTheSameSampleAcrossTheGeneratedTerrainFields() {
        var qualities = Quality.values();
        var columns = new java.util.ArrayList<WallFinePlanner.FineColumn>();
        for (int ground = 60; ground <= 62; ground++) {
            for (int water : new int[] { Integer.MIN_VALUE, 58, 59 }) {
                for (int quality = 0; quality < qualities.length; quality++) {
                    for (int lateral = -2; lateral <= 2; lateral++) {
                        for (String biome : new String[] { "minecraft:plains", "minecraft:river" }) {
                            for (boolean censored : new boolean[] { false, true }) {
                                // 同坐标候选之间比较冲突优先级。
                                columns.add(new WallFinePlanner.FineColumn(1_000, 0, lateral,
                                        new ColumnSample(ground,
                                                water == Integer.MIN_VALUE ? OptionalInt.empty() : OptionalInt.of(water),
                                                water == Integer.MIN_VALUE ? OptionalInt.empty() : OptionalInt.of(water - 4),
                                                biome, qualities[quality], censored)));
                            }
                        }
                    }
                }
            }
        }
        int ties = 0;
        for (var a : columns) {
            for (var b : columns) {
                boolean orderedOneWay = FineHeightIndex.prefers(a, b) || FineHeightIndex.prefers(b, a);
                if (orderedOneWay) continue;
                ties++;
                assertEquals(a.sample(), b.sample(),
                        "并列但内容不同 ⇒ 比较器漏了字段，确定性会随 lane 完成顺序漂移: " + a + " vs " + b);
            }
        }
        assertTrue(ties > 0, "样本集里连一个并列都没有，说明这条测试没有覆盖到比较器");
    }

    @Test void collapsingRepeatedColumnsUpFrontMergesToTheIdenticalIndexInTheIdenticalOrder() {
        // 以首次出现位置保序，只有严格更优时替换，结果应与原始重复流直接建索引一致。
        var raw = new java.util.ArrayList<WallFinePlanner.FineColumn>();
        for (int x = 0; x < 40; x++) {
            raw.add(sample(x, 0, 0, 64 + x, Integer.MIN_VALUE, Quality.REFERENCE));
            raw.add(sample(x, 0, 1, 64 + x + (x % 3), Integer.MIN_VALUE, Quality.COARSE));
            raw.add(sample(x, 0, 0, 64 + x, Integer.MIN_VALUE, Quality.REFERENCE));
            raw.add(sample(x, 0, -1, 64 + x - (x % 2), x % 5 == 0 ? 62 : Integer.MIN_VALUE, Quality.REFERENCE));
            raw.add(sample(x, 0, 2, 64 + x + 4, Integer.MIN_VALUE, Quality.COARSE));
        }
        var collapsed = new java.util.ArrayList<WallFinePlanner.FineColumn>();
        var position = new java.util.HashMap<Long, Integer>();
        for (var column : raw) {
            long key = ((long) column.x() << 32) ^ (column.z() & 0xffffffffL);
            Integer previous = position.get(key);
            if (previous == null) {
                position.put(key, collapsed.size());
                collapsed.add(column);
            } else if (FineHeightIndex.prefers(column, collapsed.get(previous))) {
                collapsed.set(previous, column);
            }
        }
        assertTrue(collapsed.size() < raw.size(), "the fixture has to contain repeats");
        var merged = FineHeightIndex.of(raw);
        var folded = FineHeightIndex.of(collapsed);
        assertEquals(merged.size(), folded.size());
        assertEquals(new java.util.ArrayList<>(merged.columns()), new java.util.ArrayList<>(folded.columns()),
                "折叠后的插入顺序必须与 merge 看到的一致");
        for (int x = 0; x < 40; x++) {
            assertEquals(merged.at(x, 0), folded.at(x, 0), "column x=" + x);
        }
    }
}
