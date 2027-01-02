package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.OptionalInt;
import java.util.List;
import java.util.Map;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import org.junit.jupiter.api.Test;

/** 验证表面探测可直接消费规划列视图，保持原有探测行为。 */
class PlanningColumnViewTest {
    private static final DimensionBounds BOUNDS = new DimensionBounds(-64, 7000, 29_000_000);

    private static ColumnSample dry(int ground) {
        return AnalyticTerrainOracle.dry(ground);
    }
    private static ColumnSample wet(int waterTop, int bed) {
        return AnalyticTerrainOracle.water(waterTop, bed);
    }

    @Test void publishedColumnHashesKeepThePreviousPropertyAndSupportEncoding() {
        var state = new BlockSpec("minecraft:oak_stairs", Map.of("waterlogged", "true", "facing", "south"));
        var layer = new SupportLayer(state, false);
        var shelf = new ColumnSample(62, OptionalInt.of(65), OptionalInt.of(62), "minecraft:river",
                Quality.REFERENCE, false, List.of(layer, layer, layer));
        for (var sample : List.of(dry(60), wet(73, 59), shelf,
                new ColumnSample(80, OptionalInt.empty(), OptionalInt.empty(), "minecraft:plains", Quality.COARSE, true))) {
            var legacy = "-12:45:" + sample.groundTopY() + ":" + sample.waterTopY() + ":" + sample.bedTopY()
                    + ":" + sample.quality() + ":" + sample.upperCensored() + ":" + sample.foundationSupport().stream()
                    .map(s -> s.state().id() + new java.util.TreeMap<>(s.state().properties()) + ":" + s.solidSupport()).toList();
            var expected = local.plaincraft.greatwall.geometry.DeterministicHash.sha256(
                    legacy.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(expected, new PlanningColumnView(-12, 45, sample).hash());
        }
    }

    @Test void dryColumnProbesAsSupported() {
        var view = new PlanningColumnView(1000, 0, dry(60));
        var result = new SurfaceProbe().probe(view, 90, BOUNDS);
        assertEquals(ProbeKind.SUPPORTED, result.kind());
        assertEquals(60, result.groundTopY());
    }

    @Test void waterColumnProbesAsWater() {
        var view = new PlanningColumnView(1000, 0, wet(66, 60));
        var result = new SurfaceProbe().probe(view, 90, BOUNDS);
        assertEquals(ProbeKind.WATER, result.kind());
        assertEquals(66, result.waterTopY().getAsInt());
    }

    @Test void solidSupportAndReplaceableAreConsistent() {
        var view = new PlanningColumnView(1000, 0, dry(60));
        assertTrue(view.solidSupport(59), "below ground is solid");
        assertFalse(view.solidSupport(60), "at ground is not solid support");
        assertTrue(view.airOrReplaceablePlant(60), "at ground is replaceable air");
        assertFalse(view.water(60), "dry column has no water");
    }

    @Test void waterColumnReportsWaterInWaterColumn() {
        var view = new PlanningColumnView(1000, 0, wet(66, 60));
        assertTrue(view.water(63), "inside water column");
        assertFalse(view.water(66), "at water surface is air");
        assertTrue(view.solidSupport(59), "below bed is solid");
    }

    @Test void aThinNaturalShelfCannotBecomeThreeInventedStoneLayers() {
        var stone = new SupportLayer(new BlockSpec("minecraft:stone", Map.of()), true);
        var air = new SupportLayer(new BlockSpec("minecraft:air", Map.of()), false);
        var sample = new ColumnSample(60, OptionalInt.of(61), OptionalInt.of(60), "minecraft:river",
                Quality.REFERENCE, false, List.of(stone, air, stone));
        var view = new PlanningColumnView(1000, 0, sample);
        assertEquals("minecraft:air{}", view.state(58));
        assertFalse(view.solidSupport(58));
        assertFalse(view.solidSupport(56), "未采到的更深层不能按高度继续合成承重石头");
        assertEquals(ProbeKind.NO_SUPPORT, new SurfaceProbe().probe(view, 80, BOUNDS).kind());
        assertNotEquals(new PlanningColumnView(1000, 0, wet(61, 60)).hash(), view.hash());
    }

    @Test void heightOnlyReferenceRemainsAnExplicitSupportGap() {
        var sample = new ColumnSample(60, OptionalInt.of(61), OptionalInt.of(60),
                "minecraft:river", Quality.REFERENCE, false);
        var view = new PlanningColumnView(1000, 0, sample);
        assertFalse(view.solidSupport(59));
        assertEquals(ProbeKind.NO_SUPPORT, new SurfaceProbe().probe(view, 80, BOUNDS).kind());
    }

    @Test void censoredAndCoarseHeightsCannotReuseSupportAtTheirSentinelHeight() {
        for (var quality : Quality.values()) for (boolean upper : new boolean[] {false, true}) {
            if (quality == Quality.REFERENCE && !upper) continue;
            var sample = new ColumnSample(60, OptionalInt.empty(), OptionalInt.empty(), "minecraft:plains",
                    quality, upper, AnalyticTerrainOracle.stoneSupport());
            var view = new PlanningColumnView(1000, 0, sample);
            assertFalse(view.solidSupport(59), quality + " upper=" + upper);
            assertEquals(ProbeKind.NO_SUPPORT, new SurfaceProbe().probe(view, 80, BOUNDS).kind());
        }
    }
}
