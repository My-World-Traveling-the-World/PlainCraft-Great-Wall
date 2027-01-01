package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.config.GreatWallConfig;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.model.PlanLease;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.LanePolicy;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;
import local.plaincraft.greatwall.terrain.OracleLane;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PlannerSchedulerTest {
    @TempDir Path directory;

    @Test void cancellingQueuedSlicesReleasesThemWithoutAnotherTickOrNativeInitialization() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var opened = new AtomicInteger();
        try (var scheduler = new PlannerScheduler(recipe, () -> {
            opened.incrementAndGet();
            return AnalyticTerrainOracle.ridge(true);
        }, new SegmentCacheStore(directory.resolve("queued-cancel"), recipe), Runnable::run)) {
            scheduler.tick(new SliceBudget(1, System.nanoTime() - 1));
            var cached = List.of(new WallFinePlanner.Target(0, 0, 0));
            scheduler.referenceColumns().putIfAbsent(0L, AnalyticTerrainOracle.dry(64));
            var queued = scheduler.requireSupplementalColumns(List.of(
                    new WallFinePlanner.Target(1, 0, 0), new WallFinePlanner.Target(2, 0, 0)), Priority.PLAYER);
            // 命中列也要经过推进器，借此等前面的入队和取消回调各自完成。
            scheduler.requireSupplementalColumns(cached, Priority.PLAYER).get(5, TimeUnit.SECONDS);
            assertEquals(2, scheduler.progress().size());
            assertTrue(queued.cancel(false));
            scheduler.requireSupplementalColumns(cached, Priority.PLAYER).get(5, TimeUnit.SECONDS);
            assertTrue(scheduler.progress().isEmpty(), "未取得通道的切片应在取消时直接出队");
            scheduler.tick(new SliceBudget(128, System.nanoTime() + TimeUnit.SECONDS.toNanos(5)));
            scheduler.requireSupplementalColumns(cached, Priority.PLAYER).get(5, TimeUnit.SECONDS);
            scheduler.close();
            scheduler.drain().get(5, TimeUnit.SECONDS);
            assertEquals(0, opened.get());
        }
    }

    @Test void frozenColumnsAllowAContractWithoutNativeInitializationOrSamplingCredits() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var cache = new SegmentCacheStore(directory.resolve("cpu-contract/cache"), recipe);
        var first = PlanningFixtures.geometry(recipe, 0, java.util.Optional.empty());
        var neighbor = PlanningFixtures.geometry(recipe, 1, java.util.Optional.empty());
        cache.writeGeometry(first);
        cache.writeGeometry(neighbor);
        var prefix = PrefixSummaryIndex.origin();
        var next = PrefixSummaryIndex.reduce(prefix, first);
        var sites = new SiteScheduler(recipe);
        var selected = sites.schedule(new GeometryWindow(List.of(first, neighbor), List.of(prefix, next)),
                0, first.localSQ8().getLast());
        var heights = new HeightContractPlanner(recipe);
        var columns = new java.util.HashMap<Point2q, ColumnSample>();
        var opens = new AtomicInteger();
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> {
                 opens.incrementAndGet();
                 return new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(64), true);
             }, cache, io)) {
            for (var point : heights.samplePoints(first, prefix, selected)) {
                columns.put(point, AnalyticTerrainOracle.dry(64));
                scheduler.referenceColumns().putIfAbsent(local.plaincraft.greatwall.terrain.FineSampleCache.pack(
                        local.plaincraft.greatwall.geometry.FixedMath.floorBlock(point.xQ8()),
                        local.plaincraft.greatwall.geometry.FixedMath.floorBlock(point.zQ8())),
                        AnalyticTerrainOracle.dry(64));
            }
            // 运行期预算已经耗尽，输入齐全的纯计算仍应完成。
            scheduler.tick(new SliceBudget(1, System.nanoTime() - 1));
            try (var lease = scheduler.requirePlan(0, Priority.PLAYER)) {
                var plan = lease.future().get(3, TimeUnit.SECONDS);
                var expected = heights.solveWithSites(first, prefix, selected, columns);
                assertEquals(expected.stations(), plan.stations());
                assertEquals(sites.bindHeights(expected.sites(), expected.stations()), plan.sites());
                assertEquals(0, opens.get(), "高度求解不能初始化或等待原生采样通道");
            }
        }
    }

    private static WorldRecipe siteRecipe() {
        var candidate = AdaptiveSiteSearchTest.recipe();
        String hash = local.plaincraft.greatwall.geometry.DeterministicHash.sha256(CanonicalCodec.recipe(candidate));
        return new WorldRecipe(candidate.instance(), hash, candidate.seed(), candidate.dimension(),
                candidate.frozenSpawn(), candidate.axis(), candidate.bounds(), candidate.config(),
                candidate.terrainHash(), candidate.paletteHash(), candidate.templatesHash(), hash);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void oneSegmentSharesIdleLanesAndReleasesAllCursorsOnFirstError(boolean fail) throws Exception {
        var recipe = siteRecipe();
        var cache = new SegmentCacheStore(directory.resolve("sites/cache"), recipe);
        cache.writeGeometry(PlanningFixtures.geometry(recipe, 0, java.util.Optional.empty()));
        cache.writeGeometry(PlanningFixtures.geometry(recipe, 1, java.util.Optional.empty()));
        var sparse = new CountDownLatch(4);
        var exact = new CountDownLatch(4);
        var abandoned = new CountDownLatch(4);
        var attempts = new AtomicInteger();
        var lanes = new ArrayList<OracleLane>();
        for (int i = 0; i < 4; i++) {
            lanes.add(new OracleLane(recipe.instance(), i, recipe.terrainHash(), () -> new NaturalTerrainOracle() {
                final AnalyticTerrainOracle delegate = new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(64), true);
                @Override public int cellWidth() { return 4; }
                @Override public ColumnCursor beginRoute(int x, int z) {
                    meet(sparse);
                    return delegate.beginRoute(x, z);
                }
                @Override public ColumnCursor begin(int x, int z, SampleKind kind) {
                    meet(exact);
                    return delegate.begin(x, z, kind);
                }
                private void meet(CountDownLatch latch) {
                    if (latch.getCount() == 0) return;
                    latch.countDown();
                    try {
                        assertTrue(latch.await(5, TimeUnit.SECONDS), "同一段的独立列应同时交给四个通道");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                }
                @Override public WorkState advance(ColumnCursor cursor, int limit) {
                    if (!fail) return delegate.advance(cursor, limit);
                    if (attempts.getAndIncrement() == 0) throw new IllegalStateException("楼址取证中断");
                    return WorkState.MORE;
                }
                @Override public void abandon(ColumnCursor cursor) { abandoned.countDown(); }
                @Override public ColumnSample finish(ColumnCursor cursor) { return delegate.finish(cursor); }
                @Override public String fingerprint() { return delegate.fingerprint(); }
                @Override public void close() { delegate.close(); }
            }));
        }
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, lanes, cache, io);
             var lease = scheduler.requirePlan(0, Priority.PLAYER_PREFETCH)) {
            scheduler.startupPump();
            if (fail) {
                var error = assertThrows(ExecutionException.class, () -> lease.future().get(10, TimeUnit.SECONDS));
                assertEquals("楼址取证中断", error.getCause().getMessage());
                assertTrue(abandoned.await(5, TimeUnit.SECONDS), "首错和仍在途的其他列均须原通道归还");
                assertEquals("SITE_SURVEY", scheduler.failures().get("first").phase());
                return;
            }
            var plan = lease.future().get(20, TimeUnit.SECONDS);
            assertEquals(0, sparse.getCount());
            assertEquals(0, exact.getCount());
            assertTrue(plan.sites().stream().anyMatch(s -> s.globalSQ8() != 0 && s.state() == SiteState.PLANNED));
            assertTrue(scheduler.diagnostics().getOrDefault("SITE_SURVEY-batch-count", 0L) > 4);
        }
    }

    @Test void playerPromotionReachesAPlanStageEnqueuedAfterItsOriginalBackgroundRequest() throws Exception {
        var recipe = siteRecipe();
        var cache = new SegmentCacheStore(directory.resolve("priority/cache"), recipe);
        cache.writeGeometry(PlanningFixtures.geometry(recipe, 0, java.util.Optional.empty()));
        cache.writeGeometry(PlanningFixtures.geometry(recipe, 1, java.util.Optional.empty()));
        var firstColumn = new CompletableFuture<Integer>();
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> new AnalyticTerrainOracle((x, z) -> {
                 firstColumn.complete(x);
                 return AnalyticTerrainOracle.dry(64);
             }, true), cache, io)) {
            scheduler.tick(new SliceBudget(1, System.nanoTime() - 1));
            try (var backgroundRoute = scheduler.requireRoute(6, Priority.BACKGROUND);
                 var backgroundPlan = scheduler.requirePlan(0, Priority.BACKGROUND);
                 var playerPlan = scheduler.requirePlan(0, Priority.PLAYER)) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (scheduler.progress().values().stream().noneMatch(p -> p.phase().equals("SITE_SELECTION"))
                        && System.nanoTime() < deadline) Thread.sleep(5);
                assertTrue(scheduler.progress().values().stream().anyMatch(p -> p.phase().equals("SITE_SELECTION")),
                        "必须等背景计划的后续楼址阶段真正入队");
                assertFalse(firstColumn.isDone());
                // 楼址首步可以只跳过起点楼，不一定采列。只发一份预算，直接检查领取者。
                scheduler.tick(new SliceBudget(1, System.nanoTime() + TimeUnit.SECONDS.toNanos(1)));
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (scheduler.progress().values().stream().noneMatch(p ->
                        p.phase().equals("SITE_SELECTION") && p.done() == 1)
                        && System.nanoTime() < deadline) Thread.sleep(5);
                assertTrue(scheduler.progress().values().stream().anyMatch(p ->
                        p.phase().equals("SITE_SELECTION") && p.done() == 1),
                        "唯一预算须由已提权计划的后续阶段领取");
                assertTrue(scheduler.progress().values().stream().anyMatch(p ->
                        p.phase().equals("ROUTE") && p.done() == 0), "背景路线继续排队");
            }
        }
    }

    @Test void failedColumnIsReleasedAndOtherTasksContinueOnTheSameScheduler() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var failuresLeft = new AtomicInteger(1);
        var abandoned = new AtomicInteger();
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> new local.plaincraft.greatwall.terrain.NaturalTerrainOracle() {
                 final AnalyticTerrainOracle delegate = new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(64), true);
                 ColumnCursor active;
                 @Override public ColumnCursor begin(int x, int z, SampleKind kind) {
                     assertNull(active, "前一任务必须归还原生列");
                     return active = delegate.begin(x, z, kind);
                 }
                 @Override public WorkState advance(ColumnCursor cursor, int limit) {
                     if (failuresLeft.getAndUpdate(value -> Math.max(0, value - 1)) > 0)
                         throw new IllegalStateException("单列失败");
                     return delegate.advance(cursor, limit);
                 }
                 @Override public ColumnSample finish(ColumnCursor cursor) {
                     var sample = delegate.finish(cursor); active = null; return sample;
                 }
                 @Override public void abandon(ColumnCursor cursor) {
                     assertSame(active, cursor); active = null; abandoned.incrementAndGet();
                 }
                 @Override public String fingerprint() { return delegate.fingerprint(); }
                 @Override public void close() { delegate.close(); }
             }, new SegmentCacheStore(directory.resolve("isolated/cache"), recipe), io)) {
            scheduler.startupPump();
            var targets = List.of(new WallFinePlanner.Target(7, 9, 0));
            var failed = scheduler.requireSupplementalColumns(targets, Priority.PLAYER);
            assertThrows(ExecutionException.class, () -> failed.get(10, TimeUnit.SECONDS));
            assertFalse(scheduler.closed());
            assertEquals(1, abandoned.get());
            var recovered = scheduler.requireSupplementalColumns(targets, Priority.PLAYER).get(10, TimeUnit.SECONDS);
            assertEquals(1, recovered.size());
            assertEquals(64, recovered.getFirst().sample().groundTopY());
            var metrics = scheduler.diagnostics();
            assertTrue(metrics.get("SUPPLEMENTAL_COLUMNS-batch-count") >= 2L, "失败批次也须计入阶段统计");
            assertEquals(metrics.get("batch-count"), metrics.get("SUPPLEMENTAL_COLUMNS-batch-count"));
            assertTrue(metrics.get("SUPPLEMENTAL_COLUMNS-batch-nanos")
                    >= metrics.get("SUPPLEMENTAL_COLUMNS-max-batch-nanos"));
            assertTrue(metrics.get("SUPPLEMENTAL_COLUMNS-max-batch-nanos") > 0L);
        }
    }

    @Test void cachedGeometryRouteAndPlanAllWaitForTheirOwnAndNeighbourStructurePreparation() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var cache = new SegmentCacheStore(directory.resolve("structures/cache"), recipe);
        var cached = PlanningFixtures.geometry(recipe, 0, java.util.Optional.empty());
        cache.writeGeometry(cached);
        var first = new CompletableFuture<Void>();
        var neighbour = new CompletableFuture<Void>();
        var originalsRequested = new CountDownLatch(3);
        var neighbourRequested = new CountDownLatch(1);
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe,
                     () -> new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(64), true), cache, io)) {
            scheduler.prepareStructuresWith(segment -> {
                if (segment == 0) { originalsRequested.countDown(); return first; }
                neighbourRequested.countDown();
                return neighbour;
            });
            scheduler.startupPump();
            try (var geometry = scheduler.requireGeometry(0, Priority.PLAYER);
                 var route = scheduler.requireRoute(0, Priority.PLAYER);
                 var plan = scheduler.requirePlan(0, Priority.PLAYER)) {
                assertTrue(originalsRequested.await(5, TimeUnit.SECONDS));
                assertFalse(geometry.future().isDone(), "磁盘命中也要等待实扫");
                assertFalse(route.future().isDone());
                assertFalse(plan.future().isDone());
                first.complete(null);
                assertEquals(cached, geometry.future().get(10, TimeUnit.SECONDS));
                assertTrue(neighbourRequested.await(10, TimeUnit.SECONDS));
                assertFalse(plan.future().isDone(), "规划邻段不能绕过扫描门");
                neighbour.complete(null);
                assertNotNull(route.future().get(30, TimeUnit.SECONDS));
                assertNotNull(plan.future().get(30, TimeUnit.SECONDS));
            }
        }
    }

    @Test void routeFailureCanRetryTheSameSegmentAndDoesNotCancelAnotherSegment() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var attempts = new AtomicInteger();
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> new AnalyticTerrainOracle((x, z) -> {
                 if (attempts.getAndIncrement() == 0) throw new IllegalStateException("首段采样失败");
                 return AnalyticTerrainOracle.dry(64);
             }, true), new SegmentCacheStore(directory.resolve("route-retry/cache"), recipe), io)) {
            scheduler.startupPump();
            try (var first = scheduler.requireRoute(0, Priority.PLAYER)) {
                assertThrows(ExecutionException.class, () -> first.future().get(10, TimeUnit.SECONDS));
            }
            try (var retry = scheduler.requireRoute(0, Priority.PLAYER);
                 var neighbor = scheduler.requireRoute(1, Priority.PLAYER)) {
                assertNotNull(retry.future().get(30, TimeUnit.SECONDS));
                assertNotNull(neighbor.future().get(30, TimeUnit.SECONDS));
                assertFalse(scheduler.closed());
            }
        }
    }

    @Test void frozenStartupHeightsOverridePinnedRawPlanAndSurviveReopen() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var path = directory.resolve("final/cache");
        SegmentPlan frozen;
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> new AnalyticTerrainOracle(
                     (x, z) -> AnalyticTerrainOracle.dry(64), true), new SegmentCacheStore(path, recipe), io);
             var lease = scheduler.requirePlan(0, Priority.PLAYER)) {
            scheduler.startupPump();
            var raw = lease.future().get(30, TimeUnit.SECONDS);
            var stations = raw.stations().stations().stream().map(s -> new Station(
                    s.globalSQ8(), s.point(), s.walkY() + 20, s.flags())).toList();
            var unhashed = new StationTable(stations, raw.stations().breaks(), "0".repeat(64), raw.stations().biomeKeys());
            var table = new StationTable(stations, unhashed.breaks(),
                    local.plaincraft.greatwall.geometry.DeterministicHash.sha256(CanonicalCodec.stations(unhashed)), unhashed.biomeKeys());
            var plan = new SegmentPlan(raw.geometry(), raw.prefix(), table, raw.sites(), "0".repeat(64));
            frozen = new SegmentPlan(plan.geometry(), plan.prefix(), table, plan.sites(),
                    local.plaincraft.greatwall.geometry.DeterministicHash.sha256(CanonicalCodec.plan(plan)));
            scheduler.freezeStartupPlans(List.of(frozen)).get(10, TimeUnit.SECONDS);
            // 保持旧租约未释放，证明不是恰好缓存淘汰后才读到最终结果。
            try (var query = scheduler.requirePlan(0, Priority.PLAYER)) {
                assertEquals(frozen, query.future().get(5, TimeUnit.SECONDS));
                assertNotEquals(raw.stations(), query.future().join().stations());
            }
            try (var next = scheduler.requirePlan(1, Priority.PLAYER)) {
                var remote = next.future().get(30, TimeUnit.SECONDS);
                scheduler.freezeStartupPlans(List.of(remote)).get(10, TimeUnit.SECONDS);
                try (var original = scheduler.requirePlan(0, Priority.PLAYER)) {
                    assertEquals(frozen, original.future().get(5, TimeUnit.SECONDS), "远段冻结不能清掉已冻结的启动段");
                }
            }
            assertEquals(frozen, new SegmentCacheStore(path, recipe).readPlan(frozen.geometry().key()).orElseThrow());
        }
        try (var io = Executors.newSingleThreadExecutor();
             var reopened = new PlannerScheduler(recipe, () -> new AnalyticTerrainOracle(
                     (x, z) -> AnalyticTerrainOracle.dry(64), true), new SegmentCacheStore(path, recipe), io);
             var query = reopened.requirePlan(0, Priority.PLAYER)) {
            reopened.startupPump();
            assertEquals(frozen, query.future().get(30, TimeUnit.SECONDS));
        }
    }

    @Test void frozenHeightIsHiddenUntilItsDiskWriteAndFailedWriteRetainsTheOldVersion() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var paused = new java.util.concurrent.atomic.AtomicBoolean();
        var reached = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        try (var worker = Executors.newSingleThreadExecutor()) {
            Executor disk = task -> worker.execute(() -> {
                if (paused.get()) {
                    reached.countDown();
                    try { proceed.await(); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
                }
                task.run();
            });
            try (var scheduler = new PlannerScheduler(recipe,
                    () -> new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(64), true),
                    new SegmentCacheStore(directory.resolve("private/cache"), recipe), disk);
                 var pinned = scheduler.requirePlan(0, Priority.PLAYER)) {
                scheduler.startupPump();
                var raw = pinned.future().get(30, TimeUnit.SECONDS);
                var stations = raw.stations().stations().stream().map(station -> new Station(station.globalSQ8(),
                        station.point(), station.walkY() + 20, station.flags())).toList();
                var unhashed = new StationTable(stations, raw.stations().breaks(), "0".repeat(64), raw.stations().biomeKeys());
                var table = new StationTable(stations, unhashed.breaks(),
                        local.plaincraft.greatwall.geometry.DeterministicHash.sha256(CanonicalCodec.stations(unhashed)),
                        unhashed.biomeKeys());
                var invalid = new SegmentPlan(raw.geometry(), raw.prefix(), table, raw.sites(), "0".repeat(64));
                var frozen = new SegmentPlan(raw.geometry(), raw.prefix(), table, raw.sites(),
                        local.plaincraft.greatwall.geometry.DeterministicHash.sha256(CanonicalCodec.plan(invalid)));
                paused.set(true);
                var pending = scheduler.freezeStartupPlans(List.of(frozen));
                assertTrue(reached.await(5, TimeUnit.SECONDS));
                assertFalse(pending.isDone());
                try (var query = scheduler.requirePlan(0, Priority.PLAYER)) {
                    assertEquals(raw, query.future().get(5, TimeUnit.SECONDS), "写盘之前仍查询原版计划");
                }
                paused.set(false);
                proceed.countDown();
                pending.get(10, TimeUnit.SECONDS);
                try (var query = scheduler.requirePlan(0, Priority.PLAYER)) {
                    assertEquals(frozen, query.future().get(5, TimeUnit.SECONDS));
                }
                var failedWrite = scheduler.freezeStartupPlans(List.of(invalid));
                assertThrows(ExecutionException.class, () -> failedWrite.get(10, TimeUnit.SECONDS));
                try (var query = scheduler.requirePlan(0, Priority.PLAYER)) {
                    assertEquals(frozen, query.future().get(5, TimeUnit.SECONDS), "失败的冻结不能替换已持久版本");
                }
                scheduler.freezeStartupPlans(List.of(frozen)).get(10, TimeUnit.SECONDS);
            } finally {
                proceed.countDown();
            }
        }
    }

    @Test void overlappingFinalWritesRetainBothPublishedSegmentsAndTheirDiskVersions() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var path = directory.resolve("overlapping-final/cache");
        var paused = new java.util.concurrent.atomic.AtomicBoolean();
        var reached = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        try (var worker = Executors.newSingleThreadExecutor()) {
            Executor disk = task -> worker.execute(() -> {
                if (paused.get()) {
                    reached.countDown();
                    try { assertTrue(proceed.await(10, TimeUnit.SECONDS)); }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                }
                task.run();
            });
            try (var scheduler = new PlannerScheduler(recipe,
                    () -> new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(64), true),
                    new SegmentCacheStore(path, recipe), disk);
                 var first = scheduler.requirePlan(0, Priority.PLAYER);
                 var second = scheduler.requirePlan(1, Priority.PLAYER)) {
                scheduler.startupPump();
                var rawFirst = first.future().get(30, TimeUnit.SECONDS);
                var rawSecond = second.future().get(30, TimeUnit.SECONDS);
                var finalFirst = raisedPlan(rawFirst, 20);
                var finalSecond = raisedPlan(rawSecond, 30);
                paused.set(true);
                var firstWrite = scheduler.freezeStartupPlans(List.of(finalFirst));
                assertTrue(reached.await(5, TimeUnit.SECONDS));
                var secondWrite = scheduler.freezeStartupPlans(List.of(finalSecond));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (scheduler.diagnostics().getOrDefault("io-required-pending", 0L) < 2
                        && System.nanoTime() < deadline) Thread.sleep(5);
                assertEquals(2L, scheduler.diagnostics().get("io-required-pending"),
                        "第二批必须在第一批写盘被阻塞时完成登记");
                try (var queryFirst = scheduler.requirePlan(0, Priority.PLAYER);
                     var querySecond = scheduler.requirePlan(1, Priority.PLAYER)) {
                    assertEquals(rawFirst, queryFirst.future().get(5, TimeUnit.SECONDS));
                    assertEquals(rawSecond, querySecond.future().get(5, TimeUnit.SECONDS));
                }
                paused.set(false);
                proceed.countDown();
                CompletableFuture.allOf(firstWrite, secondWrite).get(10, TimeUnit.SECONDS);
                try (var queryFirst = scheduler.requirePlan(0, Priority.PLAYER);
                     var querySecond = scheduler.requirePlan(1, Priority.PLAYER)) {
                    assertEquals(finalFirst.hash(), queryFirst.future().get(5, TimeUnit.SECONDS).hash(),
                            "后批发布必须保留前批已经持久化的段");
                    assertEquals(finalSecond, querySecond.future().get(5, TimeUnit.SECONDS));
                }
                var reopened = new SegmentCacheStore(path, recipe);
                assertEquals(finalFirst, reopened.readPlan(finalFirst.geometry().key()).orElseThrow());
                assertEquals(finalSecond, reopened.readPlan(finalSecond.geometry().key()).orElseThrow());
            } finally {
                proceed.countDown();
            }
        }
    }

    private static SegmentPlan raisedPlan(SegmentPlan raw, int delta) {
        var stations = raw.stations().stations().stream().map(station -> new Station(station.globalSQ8(),
                station.point(), station.walkY() + delta, station.flags())).toList();
        var unhashed = new StationTable(stations, raw.stations().breaks(), "0".repeat(64), raw.stations().biomeKeys());
        var table = new StationTable(stations, unhashed.breaks(),
                local.plaincraft.greatwall.geometry.DeterministicHash.sha256(CanonicalCodec.stations(unhashed)),
                unhashed.biomeKeys());
        var plan = new SegmentPlan(raw.geometry(), raw.prefix(), table, raw.sites(), "0".repeat(64));
        return new SegmentPlan(plan.geometry(), plan.prefix(), plan.stations(), plan.sites(),
                local.plaincraft.greatwall.geometry.DeterministicHash.sha256(CanonicalCodec.plan(plan)));
    }

    @Test void samplingFailureIsNotReplacedByGenericClosedInParentPlan() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> new AnalyticTerrainOracle((x, z) -> {
                 throw new WallFailure(FailureCode.INVALID_RESOURCE, "sampling-sentinel-original");
             }, true), new SegmentCacheStore(directory.resolve("failure/cache"), recipe), io);
             var plan = scheduler.requirePlan(0, Priority.PLAYER)) {
            scheduler.startupPump();
            var failure = assertThrows(ExecutionException.class, () -> plan.future().get(5, TimeUnit.SECONDS));
            Throwable root = failure;
            while (root.getCause() != null) root = root.getCause();
            assertInstanceOf(WallFailure.class, root);
            assertEquals(FailureCode.INVALID_RESOURCE, ((WallFailure) root).code());
            assertTrue(root.getMessage().contains("sampling-sentinel-original"), root.toString());
            var first = scheduler.failures().get("first");
            assertNotNull(first);
            assertEquals("ROUTE", first.phase());
            assertTrue(first.originalStack().contains("sampling-sentinel-original"));
            assertThrows(UnsupportedOperationException.class, () -> scheduler.failures().clear());
        }
    }

    private static WorldRecipe hydrologyRecipe(int algorithm, int template, String parametersHash) {
        var base = PlanningFixtures.recipe(37);
        var c = base.config();
        var config = new GenerationConfig(algorithm, template, c.segmentBlocks(), c.stationBlocks(),
                c.columnBudget(), c.carrierAmplitude(), c.corridorHalfWidth(), c.segmentBytes(), c.terrainBytes(),
                c.compiledBytes(), parametersHash);
        var draft = new WorldRecipe(base.instance(), base.wallId(), base.seed(), base.dimension(), base.frozenSpawn(),
                base.axis(), base.bounds(), config, base.terrainHash(), base.paletteHash(), base.templatesHash(), base.recipeHash());
        String hash = local.plaincraft.greatwall.geometry.DeterministicHash.sha256(CanonicalCodec.recipe(draft));
        return new WorldRecipe(base.instance(), hash, base.seed(), base.dimension(), base.frozenSpawn(),
                base.axis(), base.bounds(), config, base.terrainHash(), base.paletteHash(), base.templatesHash(), hash);
    }

    @ParameterizedTest
    @CsvSource({"20,512,NARROW", "21,512,WIDE", "21,2048,NARROW"})
    void landmarkGeometryRetainsTheConfiguredOceanDecisionButCrossesTheRiver(int algorithm, int limit,
            WaterClass expectedSea) throws Exception {
        ImportedProductionPlanTest.bootstrap();
        var config = new GreatWallConfig();
        config.setOceanBreakLengthBlocks(limit);
        var settings = new GreatWallConfig.WorldSettings(config.semantic(), config.unlimitedPrewarmBlocks());
        var recipe = hydrologyRecipe(algorithm, WallRecipeRules.WORKSTATIONS, settings.parameters().landFirstDigest());
        var sea = new ColumnSample(30, OptionalInt.of(63), OptionalInt.of(30), "pack:deep_sea",
                Quality.REFERENCE, false, AnalyticTerrainOracle.stoneSupport());
        var river = AnalyticTerrainOracle.water(63, 30);
        var dry = AnalyticTerrainOracle.dry(64);
        var lanes = new ArrayList<OracleLane>();
        // 横贯走廊的两片水域相接，规划器无法从侧面绕开。
        for (int i = 0; i < 4; i++) lanes.add(new OracleLane(recipe.instance(), i, recipe.terrainHash(),
                () -> new AnalyticTerrainOracle((x, z) -> {
                    if (x < 1350 || x >= 2550) return dry;
                    return x < 1950 ? sea : river;
                }, true)));
        var cache = new SegmentCacheStore(directory.resolve("ocean-limit"), recipe);
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, lanes, cache, io, settings);
             var lease = scheduler.requireGeometry(0, Priority.PLAYER)) {
            scheduler.startupPump();
            var geometry = lease.future().get(30, TimeUnit.SECONDS);
            assertTrue(geometry.terminal().isEmpty(), "宽海只能局部收口，对岸仍要续建");
            assertEquals(List.of(expectedSea, WaterClass.NARROW),
                    geometry.water().stream().map(WaterEvidence::classification).toList());
            assertTrue(geometry.water().stream().allMatch(w -> w.channelWidthQ8() > 512L * 256));
            var window = new GeometryWindow(List.of(geometry), List.of(PrefixSummaryIndex.origin()));
            var seaRange = geometry.water().getFirst().crossing();
            var candidates = new SiteScheduler(recipe).candidates(window, 0, geometry.localSQ8().getLast());
            var gates = candidates.stream().filter(s -> s.id().kind() == SiteKind.SLUICE).toList();
            assertTrue(gates.stream().anyMatch(s -> s.globalSQ8() >= seaRange.toQ8()), "河道保留水关");
            assertEquals(expectedSea == WaterClass.NARROW,
                    gates.stream().anyMatch(s -> s.globalSQ8() < seaRange.toQ8()), "超限海段不得抢占楼位");
        }
    }

    @Test void parallelStartupHydrologyMatchesTheSequentialGeometry() throws Exception {
        var recipe = hydrologyRecipe(WallRecipeRules.LAND_FIRST_PLANNING, WallRecipeRules.INTACT, PlanningFixtures.HASH);
        // 窄河与跨段水面同时出现。四通道的取证顺序可以变化，几何、河床分类和逻辑列数必须一致。
        java.util.function.Supplier<AnalyticTerrainOracle> terrain = () -> new AnalyticTerrainOracle((x, z) ->
                x >= 1210 && x < 1230 || x >= 3010 && x < 3080
                        ? AnalyticTerrainOracle.water(63, 58) : AnalyticTerrainOracle.dry(64), true);
        var lanes = new ArrayList<OracleLane>();
        for (int i = 0; i < 4; i++) lanes.add(new OracleLane(recipe.instance(), i, recipe.terrainHash(), terrain::get));
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, lanes, new SegmentCacheStore(directory.resolve("hydro"), recipe), io)) {
            var reference = scheduler.computeGeometryNow(0, terrain.get());
            scheduler.startupPump();
            try (var lease = scheduler.requireGeometry(0, Priority.PLAYER)) {
                var actual = lease.future().get(30, TimeUnit.SECONDS);
                assertFalse(reference.water().isEmpty());
                assertEquals(reference, actual);
                assertTrue(scheduler.diagnostics().getOrDefault("supplemental-missing-columns", 0L) > 0);
            }
        }
    }

    @Test void fragmentedWaterTerminatesGeometryAndPermanentPrefixWithoutChangingSamplingFailures() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> new AnalyticTerrainOracle((x, z) ->
                     x >= 1100 && x < 1140
                             ? AnalyticTerrainOracle.water(x < 1120 ? 63 : 66, 58)
                             : AnalyticTerrainOracle.dry(64), true),
                     new SegmentCacheStore(directory.resolve("fragmented/cache"), recipe), io);
             var geometry = scheduler.requireGeometry(0, Priority.PLAYER)) {
            scheduler.startupPump();
            var actual = geometry.future().get(30, TimeUnit.SECONDS);
            var water = actual.water().stream().filter(w -> w.classification() == WaterClass.WIDE)
                    .findFirst().orElseThrow();
            var terminal = actual.terminal().orElseThrow();
            assertEquals(TerminalKind.OCEAN, terminal.kind());
            assertEquals(0, terminal.segment());
            assertEquals(water.crossing().fromQ8(), terminal.localSQ8());
            var reduced = PrefixSummaryIndex.reduce(PrefixSummaryIndex.origin(), actual);
            assertEquals(terminal, reduced.terminal().orElseThrow());
            assertThrows(IllegalArgumentException.class, () -> PrefixSummaryIndex.reduce(reduced,
                    PlanningFixtures.geometry(recipe, 1, java.util.Optional.empty())));
        }
    }

    private static ScheduledExecutorService ticks(PlannerScheduler scheduler) {
        var timer = Executors.newSingleThreadScheduledExecutor();
        timer.scheduleAtFixedRate(() -> scheduler.tick(new SliceBudget(65536, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100))), 0, 5, TimeUnit.MILLISECONDS);
        return timer;
    }

    @Test void hundredCallersShareOneCompute() throws Exception {
        var recipe = PlanningFixtures.recipe(0); var created = new AtomicInteger();
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> {
                 created.incrementAndGet(); return new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(64), false);
             }, new SegmentCacheStore(directory.resolve("cache"), recipe), io);
             var timer = ticks(scheduler)) {
            var leases = new ArrayList<PlanLease<SegmentGeometry>>();
            for (int i = 0; i < 100; i++) leases.add(scheduler.requireGeometry(0, Priority.PLAYER));
            var expected = leases.getFirst().future().get(30, TimeUnit.SECONDS);
            for (var lease : leases) { assertSame(expected, lease.future().get(5, TimeUnit.SECONDS)); lease.close(); }
            assertEquals(LanePolicy.resolve().gameplayLaneCount(), created.get(),
                    "游玩期只初始化可用通道，两个路线和水文继续复用同一批采样器");
        }
    }

    @Test void rootLanesTransferWithoutReinitializationAndSchedulerOwnsDrain() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var created = new AtomicInteger();
        var lanes = List.of(
                new OracleLane(recipe.instance(), 0, recipe.terrainHash(), () -> {
                    created.incrementAndGet(); return new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(64), true);
                }),
                new OracleLane(recipe.instance(), 1, recipe.terrainHash(), () -> {
                    created.incrementAndGet(); return new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(64), true);
                }));
        try (var io = Executors.newSingleThreadExecutor()) {
            var identity = lanes.getFirst().submit(oracle -> System.identityHashCode(oracle)).get(5, TimeUnit.SECONDS);
            var scheduler = new PlannerScheduler(recipe, lanes, new SegmentCacheStore(directory.resolve("cache"), recipe), io);
            try {
                scheduler.startupPump();
                try (var route = scheduler.requireRoute(0, Priority.PLAYER)) {
                    assertEquals(0, route.future().get(30, TimeUnit.SECONDS).key().index());
                }
                assertEquals(identity, lanes.getFirst().submit(System::identityHashCode).get(5, TimeUnit.SECONDS));
                assertEquals(2, created.get());
                assertEquals(1L, lanes.getFirst().diagnostics().get("factory-calls"));
            } finally {
                scheduler.close(); scheduler.drain().get(10, TimeUnit.SECONDS);
            }
            for (var lane : lanes) {
                assertEquals(1L, lane.diagnostics().get("oracle-closes"));
                assertTrue(lane.drain().isDone());
            }
        } finally { lanes.forEach(OracleLane::close); }
    }

    @Test void foreignOrClosedBootstrapLanesCannotBeTransferred() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var factory = (java.util.function.Supplier<local.plaincraft.greatwall.terrain.NaturalTerrainOracle>)
                () -> new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(64), true);
        var foreign = new OracleLane(java.util.UUID.randomUUID(), 0, recipe.terrainHash(), factory);
        var second = new OracleLane(recipe.instance(), 1, recipe.terrainHash(), factory);
        var first = new OracleLane(recipe.instance(), 0, recipe.terrainHash(), factory);
        try (var io = Executors.newSingleThreadExecutor()) {
            var store = new SegmentCacheStore(directory.resolve("cache"), recipe);
            assertThrows(WallFailure.class, () -> new PlannerScheduler(recipe, List.of(foreign, second), store, io));
            first.close();
            assertThrows(WallFailure.class, () -> new PlannerScheduler(recipe, List.of(first, second), store, io));
            assertEquals(0L, foreign.diagnostics().getOrDefault("factory-calls", 0L));
        } finally {
            for (var lane : List.of(first, second, foreign)) { lane.close(); lane.drain().get(5, TimeUnit.SECONDS); }
        }
    }

    @Test void heldNativeInitializationDoesNotStopStartupPumpOrNeedTicks() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        int lanes = LanePolicy.resolve().startupLaneCount();
        // 按需初始化阶段只阻塞首个通道，核对原生初始化阻塞时推进器仍可工作。
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var created = new AtomicInteger();
        try (var io = Executors.newSingleThreadExecutor()) {
            var scheduler = new PlannerScheduler(recipe, () -> {
                created.incrementAndGet(); entered.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("init not released"); }
                catch (InterruptedException failure) { throw new IllegalStateException(failure); }
                return new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(64), true);
            }, new SegmentCacheStore(directory.resolve("cache"), recipe), io);
            try {
                scheduler.startupPump();
                // 首个推进任务异步执行，等待其发布实际就绪状态。
                long ready = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!scheduler.diagnostics().containsKey("startup-ready") && System.nanoTime() < ready) {
                    Thread.sleep(2);
                }
                assertTrue(scheduler.diagnostics().containsKey("startup-ready"),
                        "demand-only startup is ready without waiting for any bulk prewarm");
                // 提交会触发通道初始化的工作。
                var held = scheduler.requireRoute(0, Priority.PLAYER);
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS), "a lane must begin initializing");
                    assertFalse(scheduler.lanesIdle(), "构造采样器期间仍有工作");
                    long iterations = scheduler.diagnostics().getOrDefault("startup-pump-iterations", 0L);
                    long timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (scheduler.diagnostics().getOrDefault("startup-pump-iterations", 0L) <= iterations + 5
                            && System.nanoTime() < timeout) Thread.sleep(2);
                    assertTrue(scheduler.diagnostics().get("startup-pump-iterations") > iterations + 5,
                            "the pump must keep running while a native initialization is blocked");
                    assertFalse(scheduler.diagnostics().containsKey("tick-enqueued"),
                            "progress must not require a server tick");
                    assertFalse(held.future().isDone(), "no work can complete before its lane is ready");
                    release.countDown();
                    assertEquals(0, held.future().get(30, TimeUnit.SECONDS).key().index());
                } finally { held.close(); }
                assertTrue(created.get() >= 1 && created.get() <= lanes,
                        "lanes remain bounded by the resolved policy: " + created.get() + " of " + lanes);
            } finally {
                release.countDown(); scheduler.close(); scheduler.drain().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test void fineWatchdogRecognizesIdleLanesOnlyAfterAWindowWithoutBatches() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var sampling = new CountDownLatch(2);
        var release = new CompletableFuture<Void>();
        var lanes = new ArrayList<OracleLane>();
        for (int index = 0; index < 2; index++) {
            lanes.add(new OracleLane(recipe.instance(), index, recipe.terrainHash(),
                    () -> new AnalyticTerrainOracle((x, z) -> {
                        sampling.countDown();
                        release.join();
                        return AnalyticTerrainOracle.dry(64);
                    }, true)));
        }
        try (var scheduler = new PlannerScheduler(recipe, lanes,
                new SegmentCacheStore(directory.resolve("watchdog"), recipe), Runnable::run)) {
            long before = scheduler.completedBatches();
            var columns = scheduler.requireSupplementalColumns(List.of(
                    new WallFinePlanner.Target(1, 0, 0), new WallFinePlanner.Target(2, 0, 0)), Priority.PLAYER);
            try {
                assertTrue(sampling.await(5, TimeUnit.SECONDS));
                assertFalse(scheduler.lanesIdle(), "在途批次仍占用通道");
            } finally {
                release.complete(null);
            }
            assertEquals(2, columns.get(5, TimeUnit.SECONDS).size());
            assertTrue(scheduler.lanesIdle(), "两个采样器都已初始化并交回批次");
            assertFalse(scheduler.idleForFineSample(before), "本窗口仍有批次进展");
            assertTrue(scheduler.idleForFineSample(scheduler.completedBatches()), "空闲窗口可计入停滞检测");
            for (var lane : lanes) assertEquals(1L, lane.diagnostics().get("factory-calls"));
        }
    }

    @Test void nativeFactoryFailureTerminatesSchedulerDependenciesAndDrains() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        try (var io = Executors.newSingleThreadExecutor()) {
            var scheduler = new PlannerScheduler(recipe, () -> { throw new IllegalStateException("init failure"); },
                    new SegmentCacheStore(directory.resolve("cache"), recipe), io);
            try (var route = scheduler.requireRoute(0, Priority.PLAYER);
                 var geometry = scheduler.requireGeometry(0, Priority.PLAYER)) {
                scheduler.startupPump();
                assertThrows(ExecutionException.class, () -> route.future().get(5, TimeUnit.SECONDS));
                assertThrows(ExecutionException.class, () -> geometry.future().get(5, TimeUnit.SECONDS));
                scheduler.drain().get(5, TimeUnit.SECONDS);
                assertTrue(scheduler.diagnostics().containsKey("closed"));
            } finally { scheduler.close(); }
        }
    }

    @Test void cancelOneLeaseKeepsOthers() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> AnalyticTerrainOracle.ridge(true), new SegmentCacheStore(directory.resolve("cache"), recipe), io);
             var timer = ticks(scheduler)) {
            var cancelled = scheduler.requireGeometry(0, Priority.PLAYER);
            var retained = scheduler.requireGeometry(0, Priority.PLAYER);
            cancelled.close();
            assertEquals(0, retained.future().get(30, TimeUnit.SECONDS).key().index());
            assertTrue(cancelled.future().isCancelled()); retained.close();
        }
    }

    @Test void closeTerminatesAllFutures() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        try (var io = Executors.newSingleThreadExecutor()) {
            var scheduler = new PlannerScheduler(recipe, () -> AnalyticTerrainOracle.ridge(false), new SegmentCacheStore(directory.resolve("cache"), recipe), io);
            var leases = List.of(scheduler.requireRoute(0, Priority.PLAYER), scheduler.requireGeometry(0, Priority.PLAYER),
                    scheduler.requirePlan(1, Priority.PLAYER));
            scheduler.close();
            for (var lease : leases) {
                assertThrows(Exception.class, () -> lease.future().get(5, TimeUnit.SECONDS));
                lease.close();
            }
            assertThrows(WallFailure.class, () -> scheduler.requireRoute(0, Priority.PLAYER));
        }
    }

    @Test void fineSampleRequestsShareTheActiveRunAndCloseWithTheScheduler() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var scheduler = new PlannerScheduler(recipe, () -> {
            entered.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("测试未释放地形通道");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
            return AnalyticTerrainOracle.ridge(true);
        }, new SegmentCacheStore(directory.resolve("cache"), recipe), Runnable::run)) {
            try {
                var running = scheduler.requireFineSamples(Priority.PLAYER);
                // 保持实际地形请求在途，避免第二次调用碰巧落在第一次已经结束之后。
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertFalse(running.isDone());
                assertSame(running, scheduler.requireFineSamples(Priority.PLAYER));
                scheduler.close();
                var failure = assertThrows(ExecutionException.class, () -> running.get(5, TimeUnit.SECONDS));
                assertEquals(FailureCode.CLOSED, assertInstanceOf(WallFailure.class, failure.getCause()).code());
            } finally {
                release.countDown();
                scheduler.close();
                scheduler.drain().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test void lateWorldACallbackCannotPublishWorldB() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var delayedIo = new java.util.concurrent.ConcurrentLinkedQueue<Runnable>();
        var a = new PlannerScheduler(recipe, () -> AnalyticTerrainOracle.ridge(false), new SegmentCacheStore(directory.resolve("a/cache"), recipe), delayedIo::add);
        var old = a.requireGeometry(0, Priority.PLAYER);
        long timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (delayedIo.isEmpty() && System.nanoTime() < timeout) Thread.sleep(5);
        assertFalse(delayedIo.isEmpty());
        a.close();
        try (var io = Executors.newSingleThreadExecutor();
             var b = new PlannerScheduler(recipe, () -> AnalyticTerrainOracle.ridge(false), new SegmentCacheStore(directory.resolve("b/cache"), recipe), io);
             var timer = ticks(b)) {
            for (var task : delayedIo) task.run();
            assertTrue(old.future().isCompletedExceptionally());
            try (var fresh = b.requireGeometry(0, Priority.PLAYER)) {
                assertEquals(0, fresh.future().get(30, TimeUnit.SECONDS).key().index());
            }
        }
    }

    @Test void neighborHydrologyNeverWaitsOnNeighborGeometry() throws Exception {
        var recipe = PlanningFixtures.recipe(1);
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> AnalyticTerrainOracle.ridge(true), new SegmentCacheStore(directory.resolve("cache"), recipe), io);
             var timer = ticks(scheduler)) {
            var leases = new ArrayList<PlanLease<SegmentGeometry>>();
            for (long i : new long[] {3, 1, 2, 0}) leases.add(scheduler.requireGeometry(i, Priority.PLAYER));
            for (var lease : leases) {
                var actual = lease.future().get(30, TimeUnit.SECONDS);
                var expected = scheduler.computeGeometryNow(actual.key().index(), AnalyticTerrainOracle.ridge(true));
                assertArrayEquals(CanonicalCodec.geometry(expected), CanonicalCodec.geometry(actual));
                lease.close();
            }
        }
    }

    @Test void lastSafeSegmentEndsBeforeWorldLimit() throws Exception {
        var recipe = PlanningFixtures.recipe(0, 1 << 30, 0, 7000);
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> AnalyticTerrainOracle.ridge(true), new SegmentCacheStore(directory.resolve("cache"), recipe), io);
             var timer = ticks(scheduler)) {
            try (var first = scheduler.requireGeometry(0, Priority.PLAYER); var last = scheduler.requireGeometry(1, Priority.PLAYER)) {
                assertTrue(first.future().get(30, TimeUnit.SECONDS).terminal().isEmpty());
                var value = last.future().get(30, TimeUnit.SECONDS);
                assertEquals(TerminalKind.WORLD_LIMIT, value.terminal().orElseThrow().kind());
                assertEquals(value.localSQ8().getLast(), value.terminal().get().localSQ8());
            }
            assertThrows(WallFailure.class, () -> scheduler.requireGeometry(2, Priority.PLAYER));
        }
    }

    @Test void startupPumpProgressesWithoutNormalTicks() throws Exception {
        var recipe = PlanningFixtures.recipe(0, 1 << 30, 0, 7000);
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> AnalyticTerrainOracle.ridge(true), new SegmentCacheStore(directory.resolve("cache"), recipe), io)) {
            var lease = scheduler.requirePlan(1, Priority.PLAYER);
            scheduler.startupPump();
            var plan = lease.future().get(30, TimeUnit.SECONDS);
            assertFalse(plan.stations().stations().isEmpty());
            assertEquals(1, plan.geometry().key().index());
            assertFalse(plan.sites().isEmpty());
            lease.close();
        }
    }

    @Test void prewarmedStartupStillServesNewPlansBeforeFirstTick() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> new AnalyticTerrainOracle(
                     (x, z) -> AnalyticTerrainOracle.dry(64), true),
                     new SegmentCacheStore(directory.resolve("cache"), recipe), io)) {
            // 按需启动先进入就绪状态，大范围预热由后续阶段单独推进。
            scheduler.startupPump();
            long timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!scheduler.diagnostics().containsKey("startup-ready") && System.nanoTime() < timeout) {
                assertFalse(scheduler.diagnostics().containsKey("startup-failed"));
                Thread.sleep(2);
            }
            assertTrue(scheduler.diagnostics().containsKey("startup-ready"), "demand-only pump must start");
            assertTrue(scheduler.diagnostics().containsKey("demand-only"), "early startup must not bulk-prewarm");
            assertFalse(scheduler.bulkReady());
            // 编译回调必须拿到已经钉住的完整批次；否则启动时会丢计划或重新规划。
            var pinnedAtHook = new CompletableFuture<List<PlanLease<SegmentPlan>>>();
            var hookCalls = new AtomicInteger();
            scheduler.onBulkReady(() -> {
                hookCalls.incrementAndGet();
                pinnedAtHook.complete(scheduler.prewarmLeases());
            });
            scheduler.afterRoadBulk();
            scheduler.afterRoadBulk();
            timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!scheduler.diagnostics().containsKey("bulk-ready") && System.nanoTime() < timeout) {
                assertFalse(scheduler.diagnostics().containsKey("bulk-failed"));
                Thread.sleep(2);
            }
            assertTrue(scheduler.diagnostics().containsKey("bulk-ready"), "bulk prewarm must finish once requested");
            assertTrue(scheduler.bulkReady());
            assertFalse(scheduler.startupFailed());
            var pinned = pinnedAtHook.get(5, TimeUnit.SECONDS);
            assertFalse(pinned.isEmpty());
            assertEquals((long) pinned.size(), scheduler.diagnostics().get("prewarm-requested-segments"));
            for (int i = 0; i < pinned.size(); i++) {
                var plan = pinned.get(i).future().resultNow();
                assertEquals(i, plan.geometry().key().index());
            }
            assertEquals(1, hookCalls.get());
            scheduler.releasePrewarmLeases();
            assertTrue(scheduler.prewarmLeases().isEmpty());
            try (var later = scheduler.requirePlan(6, Priority.PLAYER)) {
                var plan = later.future().get(10, TimeUnit.SECONDS);
                assertEquals(6, plan.geometry().key().index());
                assertFalse(plan.stations().stations().isEmpty());
            }
            scheduler.tick(new SliceBudget(4096, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(25)));
            timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!scheduler.diagnostics().containsKey("startup-handoff") && System.nanoTime() < timeout) {
                Thread.sleep(2);
            }
            assertTrue(scheduler.diagnostics().containsKey("startup-handoff"), "first tick must retire the startup timer");
        }
    }

    @Test void otherDimensionAndDistantLateralChunksReturnExplicitEmptyWindows() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> AnalyticTerrainOracle.ridge(true), new SegmentCacheStore(directory.resolve("cache"), recipe), io)) {
            try (var nether = scheduler.requireWindow(new ChunkKey("minecraft:the_nether", 0, 0), 32, Priority.PLAYER);
                 var distant = scheduler.requireWindow(new ChunkKey(recipe.dimension(), 0, 10000), 32, Priority.PLAYER)) {
                assertTrue(nether.future().get(1, TimeUnit.SECONDS).plans().isEmpty());
                assertTrue(distant.future().get(1, TimeUnit.SECONDS).plans().isEmpty());
            }
        }
    }

    @Test void rejectedOptionalCacheReadsStillDeliverComputedGeometry() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        try (var scheduler = new PlannerScheduler(recipe, () -> AnalyticTerrainOracle.ridge(true),
                new SegmentCacheStore(directory.resolve("cache"), recipe), task -> { throw new RejectedExecutionException("fixture"); })) {
            scheduler.startupPump();
            try (var lease = scheduler.requireGeometry(0, Priority.PLAYER)) {
                var geometry = lease.future().get(10, TimeUnit.SECONDS);
                assertEquals(0, geometry.key().index());
                assertTrue(scheduler.failures().isEmpty(), "可重建缓存读取失败后正式几何仍可完成");
                assertTrue(scheduler.diagnostics().get("cache-backpressure") > 0);
            }
        }
    }

    @Test void rejectedRequiredFinalWriteTerminatesTheSchedulerWithItsOriginalCause() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var rejection = new RejectedExecutionException("最终计划磁盘拒绝");
        try (var scheduler = new PlannerScheduler(recipe, () -> AnalyticTerrainOracle.ridge(true),
                new SegmentCacheStore(directory.resolve("required/cache"), recipe), task -> { throw rejection; })) {
            var required = scheduler.freezeStartupPlans(List.of());
            var error = assertThrows(ExecutionException.class, () -> required.get(5, TimeUnit.SECONDS));
            var failure = assertInstanceOf(WallFailure.class, error.getCause());
            assertEquals(FailureCode.IO_FAILED, failure.code());
            assertSame(rejection, failure.getCause());
            scheduler.drain().get(5, TimeUnit.SECONDS);
            assertTrue(scheduler.closed());
            assertEquals("CACHE_IO", scheduler.failures().get("first").phase());
        }
    }

    @Test void nonOverworldAndTamperedRecipeCannotCreateSecondPlanner() {
        var valid = PlanningFixtures.recipe(0);
        var otherDimension = new WorldRecipe(valid.instance(), valid.wallId(), valid.seed(), "minecraft:the_nether",
                valid.frozenSpawn(), valid.axis(), valid.bounds(), valid.config(), valid.terrainHash(), valid.paletteHash(),
                valid.templatesHash(), valid.recipeHash());
        assertThrows(WallFailure.class, () -> new PlannerScheduler(otherDimension, () -> AnalyticTerrainOracle.ridge(true),
                new SegmentCacheStore(directory.resolve("nether/cache"), otherDimension), Runnable::run));
        var tampered = new WorldRecipe(valid.instance(), valid.wallId(), 99, valid.dimension(),
                valid.frozenSpawn(), valid.axis(), valid.bounds(), valid.config(), valid.terrainHash(), valid.paletteHash(),
                valid.templatesHash(), valid.recipeHash());
        assertThrows(WallFailure.class, () -> new PlannerScheduler(tampered, () -> AnalyticTerrainOracle.ridge(true),
                new SegmentCacheStore(directory.resolve("tampered/cache"), tampered), Runnable::run));
    }

    @Test void manyDistinctPlansCannotReserveAwayTheirDependencies() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> new AnalyticTerrainOracle(
                     (x, z) -> AnalyticTerrainOracle.dry(64), true), new SegmentCacheStore(directory.resolve("cache"), recipe), io);
             var timer = ticks(scheduler)) {
            var leases = new ArrayList<PlanLease<SegmentPlan>>();
            try {
                for (int i = 19; i >= 0; i--) leases.add(scheduler.requirePlan(i, Priority.PLAYER));
                for (var lease : leases) {
                    var plan = lease.future().get(30, TimeUnit.SECONDS);
                    assertFalse(plan.stations().stations().isEmpty());
                }
            } finally { leases.forEach(PlanLease::close); }
        }
    }

    @Test void fineSampleIndexCompletesWhenTheEnvelopeHoldsFewerSegmentsThanTheTarget() throws Exception {
        // 夹具世界范围只能容纳两段，实际入队计数应使精采聚合正常结束。
        long configured = local.plaincraft.greatwall.config.GreatWallConfig.get().prewarmSegmentsTarget();
        long effective = configured > 0L ? configured : 4; // 预热目标取正式启动段数。
        assertTrue(effective > 2, "precondition: prewarm target must exceed the two safe segments");
        var recipe = PlanningFixtures.recipe(0, 1 << 30, 0, 7000);
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> AnalyticTerrainOracle.ridge(true), new SegmentCacheStore(directory.resolve("cache"), recipe), io);
             var timer = ticks(scheduler)) {
            try (var first = scheduler.requireRoute(0, Priority.PLAYER);
                 var second = scheduler.requireRoute(1, Priority.PLAYER)) {
                var firstRoute = first.future().get(30, TimeUnit.SECONDS);
                var secondRoute = second.future().get(30, TimeUnit.SECONDS);
                var future = scheduler.requireFineSamples(Priority.PLAYER);
                // 索引由完成回调发布，等待上限只用于终止卡住的用例。
                var index = future.get(120, TimeUnit.SECONDS);
                assertTrue(index.size() > 0, "the index must carry the sampled columns");
                // 入队循环结束后才能发布包含两段证据的完整索引。
                var head = firstRoute.points().getFirst();
                var tail = secondRoute.points().getLast();
                assertTrue(index.contains(local.plaincraft.greatwall.geometry.FixedMath.floorBlock(head.xQ8()),
                        local.plaincraft.greatwall.geometry.FixedMath.floorBlock(head.zQ8())),
                        "the first segment's opening column must be sampled");
                assertTrue(index.contains(local.plaincraft.greatwall.geometry.FixedMath.floorBlock(tail.xQ8()),
                        local.plaincraft.greatwall.geometry.FixedMath.floorBlock(tail.zQ8())),
                        "the last safe segment's final column must be sampled");
            }
        }
    }
}
