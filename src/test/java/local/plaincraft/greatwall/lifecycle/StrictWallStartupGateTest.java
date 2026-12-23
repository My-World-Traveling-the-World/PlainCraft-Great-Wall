package local.plaincraft.greatwall.lifecycle;

import java.util.concurrent.TimeUnit;
import local.plaincraft.greatwall.generation.WallRoadRecovery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 严格出口是长城给下游的生产判据；退出旧世界只能结束等待，不能变成成功。 */
class StrictWallStartupGateTest {
    @BeforeEach
    @AfterEach
    void clear() {
        PrewarmProgress.clear();
    }

    @Test
    void noRequestDoesNotMeanPublished() {
        assertFalse(PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
    }

    @Test
    void repeatedRiverSignalPreservesPublicationBeforeAndAfterGuardRestore() {
        PrewarmProgress.request();
        PrewarmProgress.begin(2, 1);
        PrewarmProgress.signalReady();
        PrewarmProgress.markPublished();
        // 河流广播和准备世界的回调都会登记请求。编译只发布一次，保护恢复前仍需看见它。
        PrewarmProgress.request();
        assertTrue(PrewarmProgress.isPublished());
        assertFalse(PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
        StartupRoadProtection.finishAfterRestore(() ->
                new WallRoadRecovery.Report(1, 3, 4, 0, 0, 0, false));
        PrewarmProgress.request();
        assertTrue(PrewarmProgress.isPublished(), "远段预取仍能读取本轮发布状态");
        assertTrue(PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
    }

    @Test
    void aNewWorldRootSearchCanSettleItsOwnFailureAndDoesNotReusePublishedPlans() {
        PrewarmProgress.begin(2, 1);
        PrewarmProgress.markPublished();
        PrewarmProgress.finish(true);
        PrewarmProgress.clear();
        PrewarmProgress.beginRootSearch(1);
        assertFalse(PrewarmProgress.isFinished());
        assertFalse(PrewarmProgress.isPublished());
        assertFalse(PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
        PrewarmProgress.finish(false);
        assertTrue(PrewarmProgress.isFailed());
        assertTrue(PrewarmProgress.awaitCompletion(0, TimeUnit.NANOSECONDS));
        assertFalse(PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
    }

    @Test
    void segmentCompletionAndFailureBothKeepStrictGateClosed() {
        PrewarmProgress.request();
        PrewarmProgress.begin(2, 1);
        PrewarmProgress.signalReady();
        assertTrue(PrewarmProgress.awaitCompletion(0, TimeUnit.NANOSECONDS));
        assertFalse(PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
        PrewarmProgress.finish(false);
        assertTrue(PrewarmProgress.isFailed());
        assertFalse(PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
    }

    @Test
    void earlyWaiterSurvivesBeginAndOnlyPublicationReleasesIt() throws Exception {
        PrewarmProgress.request();
        try (var waiter = strictWaiter()) {
            waiter.assertWaiting();
            PrewarmProgress.begin(2, 1);
            PrewarmProgress.finish(true);
            waiter.assertResult(true);
        }
    }

    @Test
    void clearingOldWorldReleasesWaiterAsNotReady() throws Exception {
        PrewarmProgress.request();
        try (var waiter = strictWaiter()) {
            waiter.assertWaiting();
            PrewarmProgress.clear();
            waiter.assertResult(false);
            assertFalse(PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
        }
    }

    @Test
    void reopenedWorldClearsStageAndSubProgress() {
        PrewarmProgress.begin(2, 1);
        PrewarmProgress.setStage(PrewarmProgress.Stage.COMPILE);
        PrewarmProgress.setSubProgress(PrewarmProgress.Stage.COMPILE, 7, 10);
        assertEquals(7, PrewarmProgress.subDoneFor(PrewarmProgress.Stage.COMPILE));
        PrewarmProgress.finish(true);
        PrewarmProgress.clear();
        var snapshot = PrewarmProgress.snapshot();
        assertEquals(PrewarmProgress.Stage.ROOT_SEARCH, snapshot.stage());
        assertEquals(0, snapshot.subDone());
        assertEquals(0, snapshot.subTotal());
        assertTrue(snapshot.subByStage().isEmpty());
        assertEquals(0, PrewarmProgress.subDoneFor(PrewarmProgress.Stage.COMPILE));
        assertFalse(PrewarmProgress.isPublished());
    }

    @Test
    void interruptedStrictWaitReturnsFalseAndPreservesInterrupt() {
        Thread.currentThread().interrupt();
        try {
            assertFalse(PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    private static PrewarmWaiter strictWaiter() {
        return new PrewarmWaiter(() -> PrewarmProgress.awaitWorldgenReadyStrict(30, TimeUnit.SECONDS));
    }
}
