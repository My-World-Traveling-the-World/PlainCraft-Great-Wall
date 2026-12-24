package local.plaincraft.greatwall.planning;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.OracleLane;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ContractColumnSamplesTest {
    @TempDir Path directory;

    @Test
    void fractionalAndNegativeStationsReuseOnlyCompleteReferenceColumns() {
        var points = List.of(new Point2q(-1, -1), new Point2q(-200, -100), new Point2q(0, 0),
                new Point2q(120, 10), new Point2q(256, 0));
        var known = Map.of(new Point2q(-128, -128), AnalyticTerrainOracle.dry(71));
        var missing = ContractColumnSamples.missing(points, known);
        assertEquals(List.of(0, 1), missing.stream().map(WallFinePlanner.Target::x).toList());
        var sampled = missing.stream().map(t -> t.resolve(AnalyticTerrainOracle.dry(80 + t.x()))).toList();
        var resolved = ContractColumnSamples.resolve(points, known, sampled);
        assertEquals(List.of(71, 71, 80, 80, 81), points.stream().map(p -> resolved.get(p).groundTopY()).toList());
        assertThrows(IllegalStateException.class, () -> ContractColumnSamples.resolve(points, known, List.of()));
        var incomplete = new HashMap<>(known);
        incomplete.put(new Point2q(128, 128), new ColumnSample(64, java.util.OptionalInt.empty(),
                java.util.OptionalInt.empty(), "minecraft:plains", Quality.CENSORED, true));
        assertEquals(missing, ContractColumnSamples.missing(points, incomplete));
    }

    @Test
    void batchedStationColumnsUseMultipleExistingLanesAndKeepTheSameHeightContract() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var geometry = PlanningFixtures.geometry(recipe, 0, Optional.empty());
        var planner = new HeightContractPlanner(recipe);
        var prefix = PrefixSummaryIndex.origin();
        var points = planner.samplePoints(geometry, prefix, List.of());
        var expectedColumns = new HashMap<Point2q, ColumnSample>();
        for (var point : points) expectedColumns.put(point, terrain(
                FixedMath.floorBlock(point.xQ8()), FixedMath.floorBlock(point.zQ8())));
        var expected = planner.solve(geometry, prefix, List.of(), expectedColumns);
        var targets = ContractColumnSamples.missing(points, Map.of());
        var reads = new ConcurrentHashMap<String, AtomicInteger>();
        var threads = ConcurrentHashMap.<String>newKeySet();
        var entered = new CountDownLatch(2);
        var lanes = new ArrayList<OracleLane>();
        for (int lane = 0; lane < 4; lane++) {
            lanes.add(new OracleLane(recipe.instance(), lane, recipe.terrainHash(),
                    () -> new AnalyticTerrainOracle((x, z) -> {
                        threads.add(Thread.currentThread().getName());
                        entered.countDown();
                        try { assertTrue(entered.await(5, TimeUnit.SECONDS), "独立站表列必须可以跨通道推进"); }
                        catch (InterruptedException failure) { throw new IllegalStateException(failure); }
                        reads.computeIfAbsent(x + "," + z, ignored -> new AtomicInteger()).incrementAndGet();
                        return terrain(x, z);
                    }, true)));
        }
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, lanes,
                     new SegmentCacheStore(directory.resolve("batch"), recipe), io)) {
            var sampled = scheduler.requireSupplementalColumns(targets, Priority.PLAYER).get(15, TimeUnit.SECONDS);
            var columns = ContractColumnSamples.resolve(points, Map.of(), sampled);
            var actual = planner.solve(geometry, prefix, List.of(), columns);
            assertArrayEquals(CanonicalCodec.stations(expected), CanonicalCodec.stations(actual));
            assertEquals(targets.size(), reads.size());
            assertTrue(reads.values().stream().allMatch(n -> n.get() == 1));
            assertTrue(threads.size() >= 2);
        } finally {
            for (var lane : lanes) { lane.close(); lane.drain().get(5, TimeUnit.SECONDS); }
        }
    }

    private static ColumnSample terrain(int x, int z) {
        return AnalyticTerrainOracle.dry(64 + Math.floorMod(x / 20 + z / 20, 3));
    }
}
