package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RemoteFineSampleStageTest {
    private static final String H = PlanningFixtures.HASH;
    @TempDir Path directory;

    @Test void remoteFootprintIsExactAndColdReopenUsesThePersistedColumns() throws Exception {
        ImportedProductionPlanTest.bootstrap();
        var recipe = recipe();
        var plan = plan(recipe, true);
        var reads = new ConcurrentHashMap<String, AtomicInteger>();
        var file = directory.resolve("segment-2.bin");
        FineHeightIndex cold;
        try (var io = Executors.newSingleThreadExecutor(); var scheduler = new PlannerScheduler(recipe,
                () -> new AnalyticTerrainOracle((x, z) -> {
                    reads.computeIfAbsent(x + "," + z, ignored -> new AtomicInteger()).incrementAndGet();
                    return AnalyticTerrainOracle.dry(64 + Math.floorMod(x + z, 3));
                }, true), new SegmentCacheStore(directory.resolve("cold"), recipe), io)) {
            cold = scheduler.prepareRemoteSamples(plan, file).get(10, TimeUnit.SECONDS);
            assertTrue(cold.exact());
            Set<String> expected = new HashSet<>();
            // 独立按逐格墙带和楼体附件求并集，不能让采样器自己的目标表替自己作证。
            for (int x = 4096 - 8; x <= 4108 + 8; x++)
                for (int z = -8; z <= 8; z++) expected.add(x + "," + z);
            for (var attachment : ImportedSamplingFootprint.attachments(plan)) {
                var box = attachment.bounds();
                for (int x = box.minX(); x < box.maxXExclusive(); x++)
                    for (int z = box.minZ(); z < box.maxZExclusive(); z++) expected.add(x + "," + z);
            }
            assertTrue(expected.size() > 29 * 17, "楼体附件必须超出普通墙宽");
            assertEquals(expected, reads.keySet());
            assertEquals(expected.size(), cold.size());
            assertTrue(reads.values().stream().allMatch(count -> count.get() == 1));
            assertTrue(cold.columns().stream().allMatch(c -> c.sample().quality() == Quality.REFERENCE));
            assertTrue(Files.isRegularFile(file));
        }
        byte[] saved = Files.readAllBytes(file);
        try (var io = Executors.newSingleThreadExecutor(); var scheduler = new PlannerScheduler(recipe,
                () -> new AnalyticTerrainOracle((x, z) -> fail("重开后不应重新走已持久化的列"), true),
                new SegmentCacheStore(directory.resolve("warm"), recipe), io)) {
            var warm = scheduler.prepareRemoteSamples(plan, file).get(10, TimeUnit.SECONDS);
            assertEquals(cold.size(), warm.size());
            for (var column : cold.columns()) assertEquals(column.sample(), warm.at(column.x(), column.z()));
            assertArrayEquals(saved, Files.readAllBytes(file), "全命中不重写文件");
        }
    }

    @Test void failedWriteFailsPreparationAndTheSameSegmentCanRetry() throws Exception {
        var recipe = recipe();
        var file = directory.resolve("blocked.bin");
        var blocker = Files.createDirectory(file);
        try (var io = Executors.newSingleThreadExecutor(); var scheduler = new PlannerScheduler(recipe,
                () -> new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(64), true),
                new SegmentCacheStore(directory.resolve("retry"), recipe), io)) {
            assertThrows(ExecutionException.class,
                    () -> scheduler.prepareRemoteSamples(plan(recipe, false), file).get(10, TimeUnit.SECONDS));
            assertTrue(Files.isDirectory(file));
            Files.delete(blocker);
            assertTrue(scheduler.prepareRemoteSamples(plan(recipe, false), file).get(10, TimeUnit.SECONDS).size() > 0);
            assertTrue(Files.isRegularFile(file));
        }
    }

    @Test void closeCancelsUnfinishedRemoteSamplingAndDoesNotWriteAPartialCache() throws Exception {
        var recipe = recipe();
        var entered = new CountDownLatch(1);
        var file = directory.resolve("close.bin");
        try (var io = Executors.newSingleThreadExecutor(); var scheduler = new PlannerScheduler(recipe,
                () -> new NaturalTerrainOracle() {
                    private final ColumnCursor cursor = () -> false;
                    public ColumnCursor begin(int x, int z, SampleKind kind) { entered.countDown(); return cursor; }
                    public WorkState advance(ColumnCursor column, int limit) { return WorkState.MORE; }
                    public ColumnSample finish(ColumnCursor column) { throw new AssertionError("列尚未采完"); }
                    public String fingerprint() { return recipe.terrainHash(); }
                    public void close() {}
                }, new SegmentCacheStore(directory.resolve("close"), recipe), io)) {
            var future = scheduler.prepareRemoteSamples(plan(recipe, false), file);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            scheduler.close();
            assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
            scheduler.drain().get(5, TimeUnit.SECONDS);
            assertFalse(Files.exists(file));
        }
    }

    @Test void cancellingTheReturnedRemoteFutureAbandonsItsActualColumns() throws Exception {
        var recipe = recipe();
        var entered = new CountDownLatch(1);
        var abandoned = new CountDownLatch(1);
        var file = directory.resolve("cancel.bin");
        try (var io = Executors.newSingleThreadExecutor(); var scheduler = new PlannerScheduler(recipe,
                () -> new NaturalTerrainOracle() {
                    public ColumnCursor begin(int x, int z, SampleKind kind) { entered.countDown(); return () -> false; }
                    public WorkState advance(ColumnCursor cursor, int limit) { return WorkState.MORE; }
                    public ColumnSample finish(ColumnCursor cursor) { throw new AssertionError("未完成列"); }
                    public void abandon(ColumnCursor cursor) { abandoned.countDown(); }
                    public String fingerprint() { return recipe.terrainHash(); }
                    public void close() {}
                }, new SegmentCacheStore(directory.resolve("cancel"), recipe), io)) {
            var future = scheduler.prepareRemoteSamples(plan(recipe, false), file);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(future.cancel(false));
            assertTrue(abandoned.await(2, TimeUnit.SECONDS), "外层取消必须传到实际补采游标");
            assertFalse(Files.exists(file));
            assertFalse(scheduler.closed());
        }
    }

    private static WorldRecipe recipe() {
        var original = AdaptiveSiteSearchTest.recipe();
        String hash = DeterministicHash.sha256(CanonicalCodec.recipe(original));
        return new WorldRecipe(original.instance(), original.wallId(), original.seed(), original.dimension(),
                original.frozenSpawn(), original.axis(), original.bounds(), original.config(), original.terrainHash(),
                original.paletteHash(), original.templatesHash(), hash);
    }

    private static SegmentPlan plan(WorldRecipe recipe, boolean building) {
        long base = 4096L * 256;
        var points = List.of(new Point2q(base + 128, 128), new Point2q(base + 12L * 256 + 128, 128));
        var geometry = new SegmentGeometry(new SegmentKey(recipe.recipeHash(), recipe.dimension(), 2), points,
                List.of(0L, 12L * 256), List.of(), Optional.empty(), new Boundary(2, points.getFirst(), 84, H),
                new Boundary(3, points.getLast(), 84, H), 0, 0, H);
        var stations = new StationTable(List.of(new Station(base, points.getFirst(), 84, 0),
                new Station(base + 12L * 256, points.getLast(), 84, 0)), List.of(), H);
        var sites = building ? List.of(new SiteScheduler(recipe).at(new SiteId(recipe.wallId(), SiteKind.ENEMY_TOWER, 1),
                base + 6L * 256, geometry, 6L * 256)) : List.<SiteRecord>of();
        return new SegmentPlan(geometry, new PrefixSummary(2, base, Optional.empty(), H), stations, sites, H);
    }
}
