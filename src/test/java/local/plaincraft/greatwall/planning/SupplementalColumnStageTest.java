package local.plaincraft.greatwall.planning;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;
import local.plaincraft.greatwall.terrain.OracleLane;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SupplementalColumnStageTest {
    @TempDir Path directory;

    @Test void loadedReferenceColumnsCompleteWithoutInitializingNativeTerrain() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var file = directory.resolve("loaded-columns.bin");
        FineSampleCache.load(file, recipe.recipeHash()).store(List.of(
                new FineSampleCache.Entry(1, 2, AnalyticTerrainOracle.dry(64)),
                new FineSampleCache.Entry(3, 4, AnalyticTerrainOracle.dry(75))));
        var cache = FineSampleCache.load(file, recipe.recipeHash());
        var opens = new AtomicInteger();
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> {
                 opens.incrementAndGet();
                 return new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(-20), true);
             }, new SegmentCacheStore(directory.resolve("loaded"), recipe), io)) {
            var columns = scheduler.requireSupplementalColumns(List.of(
                    new WallFinePlanner.Target(1, 2, 0),
                    new WallFinePlanner.Target(3, 4, 0)), Priority.PLAYER, cache).get(5, TimeUnit.SECONDS);
            assertEquals(List.of(64, 75), columns.stream().map(c -> c.sample().groundTopY()).toList());
            assertEquals(0, opens.get(), "已在内存中的准确证据无需启动原生地形");
            assertEquals(2, scheduler.referenceColumns().size());
        }
    }

    @Test void sessionReferenceHitsDoNotWaitForAnExpiredSamplingBudget() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var opens = new AtomicInteger();
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> {
                 opens.incrementAndGet();
                 return new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(-20), true);
             }, new SegmentCacheStore(directory.resolve("memo-budget"), recipe), io)) {
            scheduler.referenceColumns().putIfAbsent(FineSampleCache.pack(1, 2), AnalyticTerrainOracle.dry(64));
            scheduler.tick(new SliceBudget(1, System.nanoTime() - 1));
            var columns = scheduler.requireSupplementalColumns(
                    List.of(new WallFinePlanner.Target(1, 2, 0)), Priority.PLAYER).get(2, TimeUnit.SECONDS);
            assertEquals(64, columns.getFirst().sample().groundTopY());
            assertEquals(0, opens.get());
        }
    }

    @Test void mixedHitsAndRepeatedCoordinatesPreserveEverySectionIdentity() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var reads = new AtomicInteger();
        var targets = List.of(
                new WallFinePlanner.Target(1, 2, -4, 10, 5, 6),
                new WallFinePlanner.Target(3, 4, 2, 20, 7, 8),
                new WallFinePlanner.Target(1, 2, 4, 30, 9, 10),
                new WallFinePlanner.Target(3, 4, -2, 40, 11, 12));
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> new AnalyticTerrainOracle((x, z) -> {
                 reads.incrementAndGet();
                 return AnalyticTerrainOracle.dry(75);
             }, true), new SegmentCacheStore(directory.resolve("mixed"), recipe), io)) {
            scheduler.referenceColumns().putIfAbsent(FineSampleCache.pack(1, 2), AnalyticTerrainOracle.dry(64));
            var columns = scheduler.requireSupplementalColumns(targets, Priority.PLAYER).get(5, TimeUnit.SECONDS);
            assertEquals(targets.stream().map(target -> target.resolve(
                    AnalyticTerrainOracle.dry(target.x() == 1 ? 64 : 75))).toList(), columns,
                    "地形列按坐标复用，截面里程、横向位置和中心身份须逐项保留");
            assertEquals(1, reads.get(), "同一请求的重复缺列只探测一次");
            var counters = scheduler.diagnostics();
            assertEquals(4L, counters.get("supplemental-requested-targets"));
            assertEquals(1L, counters.get("supplemental-cached-columns"));
            assertEquals(1L, counters.get("supplemental-missing-columns"));
        }
    }

    @Test void aClosedSessionDoesNotServePreviouslyVerifiedColumns() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var opens = new AtomicInteger();
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> {
                 opens.incrementAndGet();
                 return new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(64), true);
             }, new SegmentCacheStore(directory.resolve("closed-hits"), recipe), io)) {
            scheduler.referenceColumns().putIfAbsent(FineSampleCache.pack(1, 2), AnalyticTerrainOracle.dry(64));
            scheduler.close();
            var request = scheduler.requireSupplementalColumns(
                    List.of(new WallFinePlanner.Target(1, 2, 0)), Priority.PLAYER);
            assertThrows(ExecutionException.class, () -> request.get(2, TimeUnit.SECONDS));
            scheduler.drain().get(5, TimeUnit.SECONDS);
            assertEquals(0, opens.get());
            assertTrue(scheduler.referenceColumns().isEmpty());
        }
    }

    @Test void firstFailedSliceEndsTheRequestWithoutWaitingForAnUnfinishedBrother() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var held = new CountDownLatch(1);
        var abandoned = new CountDownLatch(1);
        var expected = new IllegalStateException("首个失败须立即交还");
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> new NaturalTerrainOracle() {
                 private final class Cursor implements ColumnCursor {
                     final int x;
                     Cursor(int x) { this.x = x; }
                     public boolean done() { return false; }
                 }
                 public ColumnCursor begin(int x, int z, SampleKind kind) {
                     if (x == 1) held.countDown();
                     return new Cursor(x);
                 }
                 public WorkState advance(ColumnCursor cursor, int limit) {
                     if (((Cursor) cursor).x == 2 && held.getCount() == 0) throw expected;
                     return WorkState.MORE;
                 }
                 public ColumnSample finish(ColumnCursor cursor) { throw new AssertionError("未完成列"); }
                 public void abandon(ColumnCursor cursor) {
                     if (((Cursor) cursor).x == 1) abandoned.countDown();
                 }
                 public String fingerprint() { return recipe.terrainHash(); }
                 public void close() {}
             }, new SegmentCacheStore(directory.resolve("first-error"), recipe), io)) {
            var future = scheduler.requireSupplementalColumns(List.of(new WallFinePlanner.Target(1, 0, 0),
                    new WallFinePlanner.Target(2, 0, 0)), Priority.PLAYER);
            assertTrue(held.await(5, TimeUnit.SECONDS));
            var failure = assertThrows(ExecutionException.class, () -> future.get(2, TimeUnit.SECONDS));
            assertSame(expected, failure.getCause());
            assertTrue(abandoned.await(5, TimeUnit.SECONDS), "兄弟列须在原通道归还");
            assertFalse(scheduler.closed());
        }
    }

    @Test void runtimeSupplementCannotReplaceAnExpiredTickBudgetWithAStartupBudget() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var entered = new CountDownLatch(1);
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> new AnalyticTerrainOracle((x, z) -> {
                 entered.countDown();
                 return AnalyticTerrainOracle.dry(64);
             }, true), new SegmentCacheStore(directory.resolve("tick-budget"), recipe), io)) {
            scheduler.tick(new SliceBudget(1, System.nanoTime() - 1));
            var future = scheduler.requireSupplementalColumns(List.of(new WallFinePlanner.Target(1, 0, 0)),
                    Priority.PLAYER);
            assertFalse(entered.await(150, TimeUnit.MILLISECONDS),
                    "运行期补列驱动不能越过服务端已耗尽的预算");
            for (int i = 0; i < 100 && !future.isDone(); i++) {
                scheduler.tick(new SliceBudget(128, System.nanoTime() + TimeUnit.SECONDS.toNanos(1)));
                Thread.sleep(5);
            }
            assertEquals(1, future.get(5, TimeUnit.SECONDS).size());
        }
    }

    @Test void gameplaySupplementUsesTheReducedLaneCapacity() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var opened = new AtomicInteger();
        var two = new CountDownLatch(2);
        var third = new CountDownLatch(3);
        var lanes = new ArrayList<OracleLane>();
        for (int i = 0; i < 6; i++) {
            lanes.add(new OracleLane(recipe.instance(), i, recipe.terrainHash(), () -> new NaturalTerrainOracle() {
                public ColumnCursor begin(int x, int z, SampleKind kind) {
                    opened.incrementAndGet();
                    two.countDown(); third.countDown();
                    return () -> false;
                }
                public WorkState advance(ColumnCursor cursor, int limit) { return WorkState.MORE; }
                public ColumnSample finish(ColumnCursor cursor) { throw new AssertionError("未完成列"); }
                public void abandon(ColumnCursor cursor) {}
                public String fingerprint() { return recipe.terrainHash(); }
                public void close() {}
            }));
        }
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, lanes,
                     new SegmentCacheStore(directory.resolve("runtime-capacity"), recipe), io)) {
            scheduler.tick(new SliceBudget(4096, System.nanoTime() + TimeUnit.SECONDS.toNanos(1)));
            var future = scheduler.requireSupplementalColumns(java.util.stream.IntStream.range(0, 6)
                    .mapToObj(i -> new WallFinePlanner.Target(i, 0, 0)).toList(), Priority.PLAYER);
            assertTrue(two.await(5, TimeUnit.SECONDS));
            assertFalse(third.await(150, TimeUnit.MILLISECONDS), "游玩期只允许两个采样通道占用活动列");
            assertEquals(2, opened.get());
            future.cancel(false);
        }
    }

    @Test void handoffResumesParkedStartupColumnsBeforeAdmittingFreshRuntimeColumns() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var entered = new CountDownLatch(6);
        var ready = new java.util.concurrent.atomic.AtomicBoolean();
        var finished = new AtomicInteger();
        var premature = new java.util.concurrent.atomic.AtomicBoolean();
        var lanes = new ArrayList<OracleLane>();
        for (int i = 0; i < 6; i++) {
            lanes.add(new OracleLane(recipe.instance(), i, recipe.terrainHash(), () -> new NaturalTerrainOracle() {
                private final class Cursor implements ColumnCursor {
                    final int x;
                    Cursor(int x) { this.x = x; }
                    public boolean done() { return ready.get(); }
                }
                public ColumnCursor begin(int x, int z, SampleKind kind) {
                    if (x < 6) entered.countDown();
                    else if (finished.get() < 5) premature.set(true);
                    return new Cursor(x);
                }
                public WorkState advance(ColumnCursor cursor, int limit) {
                    return ready.get() ? WorkState.DONE : WorkState.MORE;
                }
                public ColumnSample finish(ColumnCursor cursor) {
                    if (((Cursor) cursor).x < 6) finished.incrementAndGet();
                    return AnalyticTerrainOracle.dry(64);
                }
                public void abandon(ColumnCursor cursor) {}
                public String fingerprint() { return recipe.terrainHash(); }
                public void close() {}
            }));
        }
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, lanes,
                     new SegmentCacheStore(directory.resolve("handoff-columns"), recipe), io)) {
            var startup = scheduler.requireSupplementalColumns(java.util.stream.IntStream.range(0, 6)
                    .mapToObj(i -> new WallFinePlanner.Target(i, 0, 0)).toList(), Priority.PLAYER);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            scheduler.tick(new SliceBudget(1, System.nanoTime() - 1));
            var runtime = scheduler.requireSupplementalColumns(List.of(new WallFinePlanner.Target(100, 0, 0)),
                    Priority.PLAYER);
            ready.set(true);
            for (int i = 0; i < 200 && (!startup.isDone() || !runtime.isDone()); i++) {
                scheduler.tick(new SliceBudget(128, System.nanoTime() + TimeUnit.SECONDS.toNanos(1)));
                Thread.sleep(5);
            }
            assertEquals(6, startup.get(5, TimeUnit.SECONDS).size());
            assertEquals(1, runtime.get(5, TimeUnit.SECONDS).size());
            assertFalse(premature.get(), "低编号通道不能不断接新任务，使高编号旧列失去推进机会");
        }
    }

    @Test void overlappingRectanglesOnlySubmitUniqueMissingColumns() {
        var existing=FineHeightIndex.of(List.of(new WallFinePlanner.FineColumn(1,1,0,AnalyticTerrainOracle.dry(64))),true);
        var boxes=List.of(new Bounds(-3,0,-2,3,1,3),new Bounds(0,0,0,5,1,4),new Bounds(-3,0,-2,3,1,3));
        var expected=new HashSet<String>();
        for(var b:boxes)for(int z=b.minZ();z<b.maxZExclusive();z++)for(int x=b.minX();x<b.maxXExclusive();x++)
            if(!existing.contains(x,z))expected.add(x+","+z);
        var targets=SupplementalColumns.missing(boxes,existing);
        assertEquals(expected,targets.stream().map(t->t.x()+","+t.z()).collect(java.util.stream.Collectors.toSet()));
        assertEquals(expected.size(),targets.size(),"重叠候选不能重复提交原生探测");
        assertTrue(targets.size()>20);
        assertEquals(targets,SupplementalColumns.missing(List.of(boxes.get(1),boxes.get(0)),existing));
    }

    @Test void missingColumnsProgressWithoutInitialSamplerOrServerTicks() throws Exception {
        var recipe=PlanningFixtures.recipe(0);
        var reads=new ConcurrentHashMap<String,AtomicInteger>();
        try(var io=Executors.newSingleThreadExecutor();var scheduler=new PlannerScheduler(recipe,
                ()->new AnalyticTerrainOracle((x,z)->{
                    reads.computeIfAbsent(x+","+z,k->new AtomicInteger()).incrementAndGet();
                    return AnalyticTerrainOracle.dry(x-z);
                },true),new SegmentCacheStore(directory.resolve("columns"),recipe),io)) {
            var targets=List.of(new WallFinePlanner.Target(-2,3,0),new WallFinePlanner.Target(16,-1,0),new WallFinePlanner.Target(31,31,0));
            // 补列驱动独立完成三列采样，无需启动推进器、刻推进或全段精采请求。
            var columns=scheduler.requireSupplementalColumns(targets,Priority.PLAYER_PREFETCH).get(10,TimeUnit.SECONDS);
            assertEquals(3,columns.size());
            assertEquals(List.of(-5,17,0),columns.stream().map(c->c.sample().groundTopY()).toList());
            assertEquals(Set.of("-2,3","16,-1","31,31"),reads.keySet());
            assertTrue(reads.values().stream().allMatch(n->n.get()==1));
            assertTrue(columns.stream().allMatch(c->c.sample().quality()==Quality.REFERENCE));
        }
    }

    @Test void noMissingColumnsDoNotInitializeNativeTerrain() throws Exception {
        var recipe=PlanningFixtures.recipe(0);var opens=new AtomicInteger();
        try(var io=Executors.newSingleThreadExecutor();var scheduler=new PlannerScheduler(recipe,()->{
            opens.incrementAndGet();return new AnalyticTerrainOracle((x,z)->AnalyticTerrainOracle.dry(64),true);
        },new SegmentCacheStore(directory.resolve("empty"),recipe),io)) {
            assertEquals(List.of(),scheduler.requireSupplementalColumns(List.of(),Priority.PLAYER).get(1,TimeUnit.SECONDS));
            assertEquals(0,opens.get());
        }
    }

    @Test void closingSessionReleasesAnUnfinishedSupplementalRequest() throws Exception {
        var recipe=PlanningFixtures.recipe(0);var entered=new CountDownLatch(1);
        try(var io=Executors.newSingleThreadExecutor();var scheduler=new PlannerScheduler(recipe,()->new NaturalTerrainOracle(){
            private final ColumnCursor cursor=()->false;
            public ColumnCursor begin(int x,int z,SampleKind kind){entered.countDown();return cursor;}
            public WorkState advance(ColumnCursor cursor,int limit){return WorkState.MORE;}
            public ColumnSample finish(ColumnCursor cursor){throw new AssertionError("未完成的列不能结案");}
            public String fingerprint(){return recipe.terrainHash();}
            public void close(){}
        },new SegmentCacheStore(directory.resolve("close"),recipe),io)) {
            var request=scheduler.requireSupplementalColumns(List.of(new WallFinePlanner.Target(1,2,0)),Priority.PLAYER);
            assertTrue(entered.await(5,TimeUnit.SECONDS),"必须确实进入采样，不能只测已关闭前置拒绝");
            scheduler.close();
            assertThrows(ExecutionException.class,()->request.get(5,TimeUnit.SECONDS));
            scheduler.drain().get(5,TimeUnit.SECONDS);
        }
    }

    @Test void cancelledColumnsAreAbandonedBeforeTheSameSchedulerAcceptsNewWork() throws Exception {
        var recipe=PlanningFixtures.recipe(0);
        var entered=new CountDownLatch(1);
        var abandoned=new AtomicInteger();
        try(var io=Executors.newSingleThreadExecutor();var scheduler=new PlannerScheduler(recipe,()->new NaturalTerrainOracle(){
            private final class Cursor implements ColumnCursor {
                final boolean held;
                Cursor(boolean held){this.held=held;}
                public boolean done(){return !held;}
            }
            private Cursor active;
            public ColumnCursor begin(int x,int z,SampleKind kind){
                assertNull(active,"取消任务的列须先在所属通道归还");
                active=new Cursor(x<8);
                if(active.held)entered.countDown();
                return active;
            }
            public WorkState advance(ColumnCursor cursor,int limit){return cursor.done()?WorkState.DONE:WorkState.MORE;}
            public ColumnSample finish(ColumnCursor cursor){
                assertSame(active,cursor);active=null;return AnalyticTerrainOracle.dry(75);
            }
            public void abandon(ColumnCursor cursor){assertSame(active,cursor);active=null;abandoned.incrementAndGet();}
            public String fingerprint(){return recipe.terrainHash();}
            public void close(){}
        },new SegmentCacheStore(directory.resolve("cancel"),recipe),io)) {
            var held=scheduler.requireSupplementalColumns(List.of(new WallFinePlanner.Target(1,2,0),
                    new WallFinePlanner.Target(3,4,0)),Priority.PLAYER);
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            assertTrue(held.cancel(false));
            var next=scheduler.requireSupplementalColumns(List.of(new WallFinePlanner.Target(9,9,0)),Priority.PLAYER)
                    .get(5,TimeUnit.SECONDS);
            assertEquals(75,next.getFirst().sample().groundTopY());
            assertTrue(abandoned.get()>0);
            assertFalse(scheduler.closed());
        }
    }
}
