package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.lifecycle.PrewarmProgress;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 启动失败必须在正常游戏刻开始前结案，不能等待一个永远不会成功的编译。 */
class BulkPrewarmFailureTest {
    @TempDir Path directory;

    @BeforeEach
    @AfterEach
    void clear() {
        PrewarmProgress.clear();
    }

    @Test
    void failedBatchSettlesTheStartupWithoutPublishingOrWaitingForTheFirstTick() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var successHooks = new AtomicInteger();
        var originalFailure = new IllegalArgumentException("水文预热反例");
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> new AnalyticTerrainOracle((x, z) -> {
                 throw originalFailure;
             }, true), new SegmentCacheStore(directory.resolve("cache"), recipe), io)) {
            scheduler.onBulkReady(successHooks::incrementAndGet);
            scheduler.startupPump();
            scheduler.afterRoadBulk();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!scheduler.diagnostics().containsKey("bulk-failed") && System.nanoTime() < deadline) {
                Thread.sleep(2);
            }
            assertTrue(scheduler.diagnostics().containsKey("bulk-failed"));
            assertTrue(scheduler.startupFailed());
            assertFalse(scheduler.bulkReady());
            assertTrue(PrewarmProgress.awaitCompletion(1, TimeUnit.SECONDS));
            assertTrue(PrewarmProgress.isFinished(), "异常批次必须结束启动等待，不能依赖正常游戏刻");
            assertTrue(PrewarmProgress.isFailed());
            assertFalse(PrewarmProgress.isPublished());
            assertFalse(PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
            assertEquals(0, successHooks.get());
            assertTrue(scheduler.prewarmLeases().isEmpty());
            assertFalse(scheduler.closed(), "批次结案不应关闭仍可复用的采样调度器");
            assertSame(originalFailure, scheduler.startupFailure(),
                    "会话失败分类必须取得原始异常，不能只留下 bulk-failed 计数");
        }
    }
}
