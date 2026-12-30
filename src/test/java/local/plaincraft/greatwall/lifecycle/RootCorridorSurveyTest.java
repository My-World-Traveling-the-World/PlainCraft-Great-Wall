package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.OptionalInt;
import java.util.function.IntPredicate;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.planning.AnchorField;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** 与正式地形一致，粗采看见平原群系，只有实采能读到湖面。 */
class RootCorridorSurveyTest {
    private static final DimensionBounds WORLD = new DimensionBounds(-64, 320, 30_000_000);
    private static final Point3i SPAWN = new Point3i(0, 64, 0);
    private static final List<ChunkKey> EARLY = List.of(new ChunkKey("minecraft:overworld", 0, 0));

    @Test void sparseReferenceReadsCoverExactlyOneDirectionAndNeverReplaceDenseTowerReads() {
        var window = RootAxisWindow.of(0, 8192);
        var direct = select(window, (x, z) -> false, MacroRiverWater.NONE);
        var root = new RootSearch(SPAWN, WORLD, EARLY, (o, c) -> true, false, SanctuaryAvoidance.none(),
                true, window, MacroRiverWater.NONE);
        try (var main = new Plains((x, z) -> false); var spare = new Plains((x, z) -> false)) {
            while (root.pendingFootprintReads().isEmpty()) assertEquals(WorkState.MORE, root.advance(main, 1));
            var pending = root.pendingFootprintReads();
            assertEquals(216, pending.size());
            for (var key : pending.subList(0, 64)) {
                assertTrue(root.claimPrefetch(key));
                assertTrue(root.prefetch(key, spare));
            }
            assertEquals(152, root.pendingFootprintReads().size());
            while (root.advance(main, 64) != WorkState.DONE) {}
            assertEquals(direct.axis(), root.finish().axis());
            assertEquals(direct.columns(), root.finish().columns());
            assertEquals(64, spare.sparse);
            assertEquals(152, main.sparse);
            assertEquals(64, root.prefetchHitCount());
            assertTrue(main.reference - main.sparse > 8400, "端楼占地继续密集采样");
        }
    }

    @Test void seamSamplesDoNotOutweighASteepHillButGentleDryLandStillWins() {
        IntPredicate seam = x -> Math.abs(x - 2048) <= 8;
        assertFalse(prefersCrossing(0, 40, seam, "pack:lake"), "旧配方仍按三个湿站计价");
        assertTrue(prefersCrossing(512, 40, seam, "pack:lake"));
        assertTrue(prefersCrossing(512, 40, seam, "minecraft:ocean"));
        assertFalse(prefersCrossing(512, 4, seam, "pack:lake"));
    }

    @Test void onlyAnUninterruptedSeaLongerThanTheConfiguredLimitAddsTheWideSeaPenalty() {
        IntPredicate continuous = x -> x >= 512 && x < 1024;
        IntPredicate separated = x -> x >= 512 && x < 768 || x >= 1024 && x < 1280;
        assertTrue(prefersCrossing(512, 40, continuous, "minecraft:deep_ocean"));
        assertFalse(prefersCrossing(511, 40, continuous, "minecraft:deep_ocean"));
        assertTrue(prefersCrossing(256, 40, separated, "minecraft:deep_ocean"));
        assertTrue(prefersCrossing(256, 40, continuous, "pack:lake"));
    }

    private static boolean prefersCrossing(int limit, int rise, IntPredicate wet, String biome) {
        var dryAxis = new RootEndpointSite(new Axis(SPAWN, 1 << 30, 0), 0, 0, 0, 0, 0);
        var wetAxis = new RootEndpointSite(new Axis(new Point3i(0, 64, 512), 1 << 30, 0), 0, 0, 1, 0, 0);
        var trials = new java.util.ArrayList<>(List.of(dryAxis, wetAxis));
        var survey = new RootCorridorSurvey(trials, RootAxisWindow.of(0, 4096), SPAWN, WORLD, MacroRiverWater.NONE, limit);
        var water = new ColumnSample(-40, OptionalInt.of(64), OptionalInt.of(-40), biome, Quality.REFERENCE, false);
        while (!survey.done()) {
            var key = survey.next();
            boolean raised = key.z() < 256 && key.x() == 512;
            var sample = key.z() >= 256 && wet.test(key.x()) ? water : AnalyticTerrainOracle.dry(raised ? 64 + rise : 64);
            survey.accept(key, sample);
        }
        assertEquals(2 * 36 * 3, survey.examined(), "两个方向各查 33 个等距截面和 3 个接缝补点");
        return trials.getFirst() == wetAxis;
    }

    @Test void shortWaterCrossingBeatsAnOtherwiseDryAxisWithAHighMountainOnOneWing() {
        var mountain = new RootEndpointSite(new Axis(SPAWN, 1 << 30, 0), 0, 0, 0, 0, 0);
        var plain = new RootEndpointSite(new Axis(new Point3i(0, 64, 512), 1 << 30, 0), 0, 0, 1, 0, 0);
        var trials = new java.util.ArrayList<>(List.of(mountain, plain));
        var survey = new RootCorridorSurvey(trials, RootAxisWindow.of(0, 8192), SPAWN, WORLD, MacroRiverWater.NONE);
        while (!survey.done()) {
            var key = survey.next();
            var sample = key.z() == 512 && key.x() == 512 ? AnalyticTerrainOracle.water(63, 60)
                    : AnalyticTerrainOracle.dry(key.z() == 16 && key.x() == 512 ? 260 : 64);
            assertEquals(survey.accept(key, sample), survey.done(), "第一条干轴有高填风险，必须继续比较平原");
        }
        assertSame(plain, trials.getFirst());
    }

    @ParameterizedTest
    @CsvSource({"0,8192,0", "0,2040,0", "0,6144,16", "8193,8193,0", "8193,2056,-16", "8193,129,0"})
    void referenceWaterChangesThePreferredDirection(long length, int along, int across) {
        var window = RootAxisWindow.of(length, 8192);
        var dry = select(window, (x, z) -> false, MacroRiverWater.NONE);
        var point = at(dry, length, along, across);
        var river = select(window, (x, z) -> x == point.x() && z == point.z(), MacroRiverWater.NONE);
        assertNotEquals(dry.axis(), river.axis());
        assertNotEquals(point, at(river, length, along, across));
    }

    @Test void plannedWaterInTheOriginalPlainsCountsOnlyInsideTheFrozenScope() {
        var window = RootAxisWindow.of(0, 8192);
        var dry = select(window, (x, z) -> false, MacroRiverWater.NONE);
        var point = at(dry, 0, 2040, 0);
        var river = new MacroRiverWater(4096, "河道", (x, z) -> {
            assertTrue((long) x * x + (long) z * z <= 4096L * 4096);
            return x == point.x() && z == point.z();
        });
        assertNotEquals(dry.axis(), select(window, (x, z) -> false, river).axis());
    }

    @Test void rejectedDryEntranceResumesTheSurveyBeforeTryingAWetRunnerUp() {
        var window = RootAxisWindow.of(0, 8192);
        var preferred = select(window, (x, z) -> false, MacroRiverWater.NONE);
        var next = select(window, (x, z) -> false, MacroRiverWater.NONE, true);
        assertNotEquals(preferred.axis(), next.axis());
        var far = at(next, 0, 8192, 0);
        var selected = select(window, (x, z) -> x == far.x() && z == far.z(), MacroRiverWater.NONE, true);
        assertNotEquals(preferred.axis(), selected.axis());
        assertNotEquals(next.axis(), selected.axis());
    }

    private static RootSearch.ColumnKey at(RootSearch.Selection choice, long length, int along, int across) {
        var start = WallRecipeRules.centerFiniteAxis(choice.axis(), length, WallRecipeRules.INTACT);
        var p = AnchorField.onAxis(start, along * 256L, across * 256L);
        return new RootSearch.ColumnKey(FixedMath.floorBlock(p.xQ8()), FixedMath.floorBlock(p.zQ8()), false);
    }

    private static RootSearch.Selection select(RootAxisWindow window, MacroRiverWater.Column water, MacroRiverWater rivers) {
        return select(window, water, rivers, false);
    }

    private static RootSearch.Selection select(RootAxisWindow window, MacroRiverWater.Column water,
                                               MacroRiverWater rivers, boolean rejectFirst) {
        var root = new RootSearch(SPAWN, WORLD, EARLY, (o, c) -> true, rejectFirst, SanctuaryAvoidance.none(),
                true, window, rivers);
        try (var oracle = new Plains(water)) {
            int votes = 0;
            while (root.advance(oracle, 64) != WorkState.DONE) {
                if (!root.needsStructureScreen()) continue;
                var trial = root.pendingStructureCandidates().getFirst();
                boolean reject = votes++ == 0;
                var reasons = new java.util.ArrayList<>(java.util.Collections.nCopies(5, "NOT_INSPECTED"));
                reasons.set(trial.endpointAxis(), reject ? "STRUCTURE_CONFLICT:test" : "CLEAR");
                root.acceptStructureVotes(List.of(new RootStructureScreen.Vote(trial.radiusIndex(), trial.angleIndex(),
                        reject ? List.of() : List.of(trial.endpointAxis()), reasons)));
            }
            assertEquals(rejectFirst ? 2 : 0, votes);
            var chosen = root.finish();
            int padColumns = Math.max(votes, 1) * 93 * 91;
            assertTrue(oracle.reference <= padColumns + 8 * 77 * 3, "实际端楼加最多八条候选走廊");
            assertEquals(oracle.coarse + oracle.reference, chosen.columns());
            return chosen;
        }
    }

    private static final class Plains implements NaturalTerrainOracle {
        private record Ready(ColumnSample sample) implements ColumnCursor {
            @Override public boolean done() { return true; }
        }
        private final MacroRiverWater.Column water;
        private int coarse, reference, sparse;
        Plains(MacroRiverWater.Column water) { this.water = water; }

        @Override public ColumnCursor beginRoute(int x, int z) {
            sparse++;
            return begin(x, z, SampleKind.REFERENCE);
        }

        @Override public ColumnCursor begin(int x, int z, SampleKind kind) {
            if (kind == SampleKind.COARSE) {
                coarse++;
                return new Ready(new ColumnSample(64, OptionalInt.empty(), OptionalInt.empty(),
                        "minecraft:plains", Quality.COARSE, false));
            }
            reference++;
            return new Ready(water.wet(x, z)
                    ? new ColumnSample(52, OptionalInt.of(63), OptionalInt.of(52),
                            "minecraft:plains", Quality.REFERENCE, false)
                    : AnalyticTerrainOracle.dry(64));
        }
        @Override public WorkState advance(ColumnCursor cursor, int limit) { return WorkState.DONE; }
        @Override public ColumnSample finish(ColumnCursor cursor) { return ((Ready) cursor).sample(); }
        @Override public String fingerprint() { return "a".repeat(64); }
        @Override public void close() {}
    }
}
