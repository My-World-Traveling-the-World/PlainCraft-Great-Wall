package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.WorldManifest;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;
import local.plaincraft.greatwall.terrain.OracleLane;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 从正式选址调度入口验证预取上限，使用闩锁控制慢通道，不依赖机器耗时。 */
final class WorldBootstrapPrefetchTest {
    @TempDir Path directory;

    @Test void aSlowLaneCannotAccumulateMoreBatchesWhileThePrimaryAdvances() throws Exception {
        try (var fixture = new Fixture(true);
                var main = flatOracle()) {
            fixture.schedule();
            assertTrue(fixture.started.await(10, TimeUnit.SECONDS));
            for (int i = 0; i < 3; i++) {
                fixture.root.advance(main, 256);
                fixture.schedule();
            }
            assertEquals(1L, fixture.spare.diagnostics().get("queued"),
                    "主通道继续推进时，慢通道只能保留正在执行的一批");
            assertEquals(1L, fixture.bootstrap.prefetchDiagnostics().get("prefetch-batches"));
            assertTrue(fixture.bootstrap.prefetchDiagnostics().get("prefetch-busy-lane-skips") >= 3);
        }
    }

    @Test void oneDispatchDoesNotClaimTheEntireRemainingSurvey() throws Exception {
        try (var fixture = new Fixture(false)) {
            fixture.schedule();
            fixture.settle();
            assertEquals(64, fixture.reads.get(), "单个辅助通道每批至多预取 64 列");
            assertFalse(fixture.root.pendingCoarseReads().isEmpty(), "后续列留给下一次实际需要的预取");
            assertEquals(0L, fixture.bootstrap.prefetchDiagnostics().get("prefetch-active-lanes"));
            assertEquals(64L, fixture.bootstrap.prefetchDiagnostics().get("prefetch-claimed-columns"));
            assertEquals(64L, fixture.bootstrap.prefetchDiagnostics().get("prefetch-completed-columns"));
            assertEquals(0L, fixture.bootstrap.prefetchDiagnostics().get("prefetch-duplicate-columns"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"flat", "lake", "ridge"})
    void finishedBatchesReleaseTheLaneAndPreserveTheSelectedAxis(String terrainKind) throws Exception {
        BiFunction<Integer, Integer, ColumnSample> terrain = switch (terrainKind) {
            case "flat" -> (x, z) -> AnalyticTerrainOracle.dry(64);
            case "lake" -> (x, z) -> x > 800 && x < 2600 && Math.abs(z) < 1000
                    ? AnalyticTerrainOracle.water(64, 50) : AnalyticTerrainOracle.dry(64);
            case "ridge" -> (x, z) -> AnalyticTerrainOracle.dry(
                    80 + (int) (12 * StrictMath.sin(x / 700.0) * StrictMath.cos(z / 1100.0)));
            default -> throw new AssertionError(terrainKind);
        };
        try (var fixture = new Fixture(false, terrain);
                var main = new AnalyticTerrainOracle(terrain, true);
                var reference = new AnalyticTerrainOracle(terrain, true)) {
            var sequential = newRoot();
            fixture.schedule();
            fixture.settle();
            fixture.root.advance(main, 256);
            fixture.schedule();
            fixture.settle();
            assertEquals(2L, fixture.bootstrap.prefetchDiagnostics().get("prefetch-batches"));
            while (fixture.root.advance(main, 256) != WorkState.DONE) {}
            while (sequential.advance(reference, 256) != WorkState.DONE) {}
            assertEquals(sequential.finish().axis(), fixture.root.finish().axis());
            assertTrue(fixture.root.prefetchHitCount() > 0);
        }
    }

    @Test void asynchronousLaneRejectionReturnsClaimsAndAdmission() throws Exception {
        try (var fixture = new Fixture(false)) {
            fixture.spare.close();
            fixture.spare.drain().get(10, TimeUnit.SECONDS);
            var expected = fixture.root.pendingCoarseReads();
            fixture.schedule();
            fixture.schedule();
            assertEquals(expected, fixture.root.pendingCoarseReads());
            assertEquals(2L, fixture.bootstrap.prefetchDiagnostics().get("prefetch-lane-refusals"));
            assertEquals(0L, fixture.bootstrap.prefetchDiagnostics().get("prefetch-active-lanes"));
            assertEquals(0, fixture.reads.get());
        }
    }

    @Test void aSamplingFailureIsReportedSeparatelyFromLaneAdmissionRejection() throws Exception {
        try (var fixture = new Fixture(false, (x, z) -> {
            throw new IllegalStateException("预取采样失败");
        })) {
            fixture.schedule();
            assertThrows(java.util.concurrent.ExecutionException.class, fixture::settle);
            var diagnostics = fixture.bootstrap.prefetchDiagnostics();
            assertEquals(0L, diagnostics.get("prefetch-lane-refusals"));
            assertEquals(1L, diagnostics.get("prefetch-task-failures"));
            assertEquals(0L, diagnostics.get("prefetch-completed-columns"));
            assertEquals(0L, diagnostics.get("prefetch-active-lanes"));
        }
    }

    @Test void failedPrefetchAbandonsItsCursorAndAllowsRetryingThatColumn() {
        var root = newRoot();
        var key = root.pendingCoarseReads().getFirst();
        var attempts = new AtomicInteger();
        var abandoned = new AtomicInteger();
        try (var oracle = new NaturalTerrainOracle() {
            final AnalyticTerrainOracle delegate = flatOracle();
            ColumnCursor active;
            @Override public ColumnCursor begin(int x, int z, SampleKind kind) {
                assertNull(active, "前一失败列必须先归还");
                return active = delegate.begin(x, z, kind);
            }
            @Override public WorkState advance(ColumnCursor cursor, int limit) {
                if (attempts.getAndIncrement() == 0) throw new IllegalStateException("首列失败");
                return delegate.advance(cursor, limit);
            }
            @Override public ColumnSample finish(ColumnCursor cursor) {
                var result = delegate.finish(cursor);
                active = null;
                return result;
            }
            @Override public void abandon(ColumnCursor cursor) {
                assertSame(active, cursor);
                delegate.abandon(cursor);
                active = null;
                abandoned.incrementAndGet();
            }
            @Override public String fingerprint() { return delegate.fingerprint(); }
            @Override public void close() { delegate.close(); }
        }) {
            assertTrue(root.claimPrefetch(key));
            assertThrows(IllegalStateException.class, () -> root.prefetch(key, oracle));
            assertEquals(1, abandoned.get());
            assertTrue(root.claimPrefetch(key), "失败必须归还列认领");
            assertTrue(root.prefetch(key, oracle));
            assertTrue(root.claimPrefetch(key));
            assertFalse(root.prefetch(key, oracle), "已有结果不能再次计为实际完成采样");
        }
    }

    private static RootSearch newRoot() {
        var domain = new SpawnDomain();
        domain.authorize(new ChunkKey("minecraft:overworld", 0, 0), 1);
        return new RootSearch(new Point3i(0, 64, 0),
                new DimensionBounds(-64, 320, 30_000_000), domain.snapshot(), (oracle, cursor) -> true,
                false, local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance.none(), true);
    }

    private static AnalyticTerrainOracle flatOracle() {
        return new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(64), true);
    }

    private final class Fixture implements AutoCloseable {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release;
        final AtomicInteger reads = new AtomicInteger();
        final RootSearch root = newRoot();
        final WorldBootstrap bootstrap;
        final OracleLane primary;
        final OracleLane spare;

        Fixture(boolean hold) throws Exception {
            this(hold, (x, z) -> AnalyticTerrainOracle.dry(64));
        }

        @SuppressWarnings("unchecked")
        Fixture(boolean hold, BiFunction<Integer, Integer, ColumnSample> terrain) throws Exception {
            release = new CountDownLatch(hold ? 1 : 0);
            bootstrap = new WorldBootstrap(new WorldManifest(directory.resolve(UUID.randomUUID().toString())),
                    Runnable::run, 17, false);
            var session = UUID.randomUUID();
            primary = new OracleLane(session, 0, "a".repeat(64), WorldBootstrapPrefetchTest::flatOracle);
            spare = new OracleLane(session, 1, "a".repeat(64), () -> new AnalyticTerrainOracle((x, z) -> {
                started.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS), "测试结束前须释放慢通道");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                reads.incrementAndGet();
                return terrain.apply(x, z);
            }, false));
            var field = WorldBootstrap.class.getDeclaredField("laneSnapshot");
            field.setAccessible(true);
            ((ConcurrentHashMap<String, List<OracleLane>>) field.get(bootstrap))
                    .put("lanes", List.of(primary, spare));
        }

        void schedule() throws Exception {
            var method = WorldBootstrap.class.getDeclaredMethod("schedulePrefetch", RootSearch.class, OracleLane.class);
            method.setAccessible(true);
            method.invoke(bootstrap, root, primary);
        }

        void settle() throws Exception {
            spare.submit(oracle -> null).get(10, TimeUnit.SECONDS);
        }

        @Override public void close() throws Exception {
            release.countDown();
            bootstrap.close();
            bootstrap.drain().get(10, TimeUnit.SECONDS);
        }
    }
}
