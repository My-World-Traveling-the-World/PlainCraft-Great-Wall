package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;
import local.plaincraft.greatwall.terrain.OracleLane;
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

    @Test void stationAndRemoteRequestsShareCompletedColumnsAndStillPersistAnAllMemoFootprint() throws Exception {
        var recipe = recipe();
        var plan = plan(recipe, false, 64);
        var requests = new ConcurrentHashMap<Long, AtomicInteger>();
        var backendCalls = new AtomicInteger();
        var lanes = new ArrayList<OracleLane>();
        for (int lane = 0; lane < 2; lane++) {
            lanes.add(new OracleLane(recipe.instance(), lane, recipe.terrainHash(), () -> new NaturalTerrainOracle() {
                private final AnalyticTerrainOracle delegate = new AnalyticTerrainOracle((x, z) -> {
                    backendCalls.incrementAndGet();
                    return AnalyticTerrainOracle.dry(64);
                }, true);
                public ColumnCursor begin(int x, int z, SampleKind kind) {
                    assertEquals(SampleKind.REFERENCE, kind);
                    requests.computeIfAbsent(FineSampleCache.pack(x, z), ignored -> new AtomicInteger())
                            .incrementAndGet();
                    return delegate.begin(x, z, kind);
                }
                public WorkState advance(ColumnCursor cursor, int limit) { return delegate.advance(cursor, limit); }
                public ColumnSample finish(ColumnCursor cursor) { return delegate.finish(cursor); }
                public String fingerprint() { return recipe.terrainHash(); }
                public void close() { delegate.close(); }
            }));
        }
        var firstFile = directory.resolve("remote-first.bin");
        var memoFile = directory.resolve("remote-memo.bin");
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, lanes,
                     new SegmentCacheStore(directory.resolve("shared"), recipe), io)) {
            var points = new HeightContractPlanner(recipe).samplePoints(plan.geometry(), plan.prefix(), List.of());
            var targets = ContractColumnSamples.missing(points, java.util.Map.of());
            var stationColumns = scheduler.requireSupplementalColumns(targets, Priority.BACKGROUND)
                    .get(10, TimeUnit.SECONDS);
            assertEquals(15, stationColumns.size());
            assertEquals(15, backendCalls.get());
            var terrain = scheduler.prepareRemoteSamples(plan, firstFile).get(10, TimeUnit.SECONDS);
            int totalRequests = requests.values().stream().mapToInt(AtomicInteger::get).sum();
            assertEquals(1377, terrain.size());
            assertEquals(1377, requests.size());
            assertEquals(1377, totalRequests, "接口重查与真实后端计算分别核对");
            assertEquals(1377, backendCalls.get());
            assertTrue(requests.values().stream().allMatch(count -> count.get() == 1));
            for (var column : stationColumns)
                assertSame(column.sample(), terrain.at(column.x(), column.z()));
            var memoTerrain = scheduler.prepareRemoteSamples(plan, memoFile).get(10, TimeUnit.SECONDS);
            assertEquals(terrain.size(), memoTerrain.size());
            assertEquals(1377, requests.values().stream().mapToInt(AtomicInteger::get).sum());
            assertTrue(Files.isRegularFile(memoFile), "全由会话备忘录命中也必须产生本段完整持久缓存");
            System.out.printf("COLUMN_REUSE stationTargets=%d uniqueColumns=%d interfaceRequests=%d backendCalls=%d%n",
                    stationColumns.size(), terrain.size(), totalRequests, backendCalls.get());
        } finally {
            for (var lane : lanes) { lane.close(); lane.drain().get(5, TimeUnit.SECONDS); }
        }
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe,
                     () -> new AnalyticTerrainOracle((x, z) -> fail("重开全备忘录落盘文件应直接命中"), true),
                     new SegmentCacheStore(directory.resolve("memo-reopen"), recipe), io)) {
            assertEquals(1377, scheduler.prepareRemoteSamples(plan, memoFile).get(10, TimeUnit.SECONDS).size());
        }
    }

    @Test void failedOptionalWriteRetainsCompleteTerrainAndTheSameSegmentCanRebuildItsCache() throws Exception {
        var recipe = recipe();
        var file = directory.resolve("blocked.bin");
        var blocker = Files.createDirectory(file);
        var occupant = Files.writeString(blocker.resolve("occupied"), "保留目标");
        var reads = new AtomicInteger();
        try (var io = Executors.newSingleThreadExecutor(); var scheduler = new PlannerScheduler(recipe,
                () -> new AnalyticTerrainOracle((x, z) -> {
                    reads.incrementAndGet();
                    return AnalyticTerrainOracle.dry(64);
                }, true),
                new SegmentCacheStore(directory.resolve("retry"), recipe), io)) {
            var terrain = scheduler.prepareRemoteSamples(plan(recipe, false), file).get(10, TimeUnit.SECONDS);
            assertTrue(terrain.exact());
            assertTrue(terrain.size() > 0);
            assertEquals(terrain.size(), reads.get());
            assertTrue(terrain.columns().stream().allMatch(c -> c.sample().quality() == Quality.REFERENCE));
            assertFalse(scheduler.closed(), "可重建缓存失败不能结束拥有完整精采证据的规划器");
            assertTrue(Files.isDirectory(file));
            assertEquals("保留目标", Files.readString(occupant));
            try (var files = Files.list(directory)) {
                assertFalse(files.anyMatch(path -> path.getFileName().toString().endsWith(".tmp")));
            }
            Files.delete(occupant);
            Files.delete(blocker);
            var retried = scheduler.prepareRemoteSamples(plan(recipe, false), file).get(10, TimeUnit.SECONDS);
            assertEquals(terrain.size(), retried.size(), "缓存失败后仍能交回完整内存证据");
            for (var column : terrain.columns()) {
                assertEquals(column.sample(), retried.at(column.x(), column.z()));
            }
            assertEquals(terrain.size(), reads.get(), "同会话重试应复用已完成列");
            assertTrue(Files.isRegularFile(file));
        }
    }

    @Test void rejectedOptionalWriteReturnsTerrainWhileRequiredFinalWritesStillFail() throws Exception {
        var recipe = recipe();
        var file = directory.resolve("rejected.bin");
        var submissions = new AtomicInteger();
        var rejected = new RejectedExecutionException("远段缓存执行器拒绝写入");
        try (var io = Executors.newSingleThreadExecutor(); var scheduler = new PlannerScheduler(recipe,
                () -> new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(64), true),
                new SegmentCacheStore(directory.resolve("rejected"), recipe), action -> {
                    if (submissions.incrementAndGet() > 1) throw rejected;
                    io.execute(action);
                })) {
            var terrain = scheduler.prepareRemoteSamples(plan(recipe, false), file).get(10, TimeUnit.SECONDS);
            assertTrue(terrain.exact());
            assertTrue(terrain.size() > 0);
            assertFalse(Files.exists(file), "被拒的可选写入没有产生缓存文件");
            assertFalse(scheduler.closed());
            assertEquals(2, submissions.get(), "首次读缓存成功，精采完成后的第二次提交才被拒绝");

            var failure = assertThrows(ExecutionException.class,
                    () -> scheduler.freezeStartupPlans(List.of()).get(10, TimeUnit.SECONDS));
            var required = assertInstanceOf(WallFailure.class, failure.getCause());
            assertEquals(FailureCode.IO_FAILED, required.code());
            assertSame(rejected, required.getCause(), "必需计划写入仍保留磁盘拒绝原因");
        }
    }

    @Test void rejectedOptionalReadProbesCompleteTerrainWithoutReadingTheFileOnThePump() throws Exception {
        var recipe = recipe();
        var file = directory.resolve("rejected-read.bin");
        String identity = recipe.recipeHash() + '|' + recipe.terrainHash() + '|' + recipe.dimension();
        FineSampleCache.load(file, identity).store(List.of(
                new FineSampleCache.Entry(4096, 0, AnalyticTerrainOracle.dry(12))));
        byte[] saved = Files.readAllBytes(file);
        var submissions = new AtomicInteger();
        var reads = new AtomicInteger();
        var rejected = new RejectedExecutionException("远段缓存执行器拒绝读取");
        try (var scheduler = new PlannerScheduler(recipe,
                () -> new AnalyticTerrainOracle((x, z) -> {
                    reads.incrementAndGet();
                    return AnalyticTerrainOracle.dry(64);
                }, true), new SegmentCacheStore(directory.resolve("rejected-read"), recipe), action -> {
                    submissions.incrementAndGet();
                    throw rejected;
                })) {
            var future = scheduler.prepareRemoteSamples(plan(recipe, false), file);
            var terrain = future.get(10, TimeUnit.SECONDS);
            assertTrue(terrain.exact());
            assertEquals(493, terrain.size());
            assertEquals(terrain.size(), reads.get(), "没有可用文件缓存时完整重采实际占地");
            assertEquals(64, terrain.at(4096, 0).groundTopY(), "读提交被拒后不能转到推进器同步读文件");
            assertTrue(terrain.columns().stream().allMatch(c -> c.sample().quality() == Quality.REFERENCE));
            assertArrayEquals(saved, Files.readAllBytes(file));
            assertEquals(1, submissions.get(), "禁用持久缓存后不再提交无效写入");
            assertFalse(scheduler.closed());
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
            scheduler.referenceColumns().putIfAbsent(1L, AnalyticTerrainOracle.dry(64));
            assertTrue(scheduler.referenceColumns().isEmpty(), "调度器关闭须同时封口会话备忘录");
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
        return plan(recipe, building, 12);
    }

    private static SegmentPlan plan(WorldRecipe recipe, boolean building, int length) {
        long base = 4096L * 256;
        var points = List.of(new Point2q(base + 128, 128), new Point2q(base + length * 256L + 128, 128));
        var geometry = new SegmentGeometry(new SegmentKey(recipe.recipeHash(), recipe.dimension(), 2), points,
                List.of(0L, length * 256L), List.of(), Optional.empty(), new Boundary(2, points.getFirst(), 84, H),
                new Boundary(3, points.getLast(), 84, H), 0, 0, H);
        var stations = new StationTable(List.of(new Station(base, points.getFirst(), 84, 0),
                new Station(base + length * 256L, points.getLast(), 84, 0)), List.of(), H);
        var sites = building ? List.of(new SiteScheduler(recipe).at(new SiteId(recipe.wallId(), SiteKind.ENEMY_TOWER, 1),
                base + 6L * 256, geometry, 6L * 256)) : List.<SiteRecord>of();
        return new SegmentPlan(geometry, new PrefixSummary(2, base, Optional.empty(), H), stations, sites, H);
    }
}
