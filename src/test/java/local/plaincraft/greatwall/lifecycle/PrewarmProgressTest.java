package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 检查长城内部的分段等待和进度展示。请求登记可能早于选址和分段预热。 */
class PrewarmProgressTest {
    @BeforeEach
    @AfterEach
    void clearState() {
        PrewarmProgress.clear();
    }

    @Test
    void delayedScanCallbackCannotMoveTheCompletedCounterBackward() {
        var scan = PrewarmProgress.Stage.STRUCTURE_SCAN;
        PrewarmProgress.setSubProgress(scan, 95, 100);
        PrewarmProgress.setSubProgress(scan, 88, 100);
        assertEquals(95, PrewarmProgress.subDoneFor(scan));
        PrewarmProgress.setSubProgress(scan, 100, 100);
        assertEquals(100, PrewarmProgress.subDoneFor(scan));
    }

    @Test
    void aWaiterAlreadyBlockedIsReleasedByTheFirstFinish() throws Exception {
        assertEarlyWaiterReleased(true);
    }

    @Test
    void aFailedPrewarmReleasesWaitersToo() throws Exception {
        assertEarlyWaiterReleased(false);
    }

    private static void assertEarlyWaiterReleased(boolean success) throws Exception {
        PrewarmProgress.request();
        try (var waiter = new PrewarmWaiter(() -> PrewarmProgress.awaitCompletion(30, TimeUnit.SECONDS))) {
            waiter.assertWaiting();
            PrewarmProgress.beginRootSearch(16);
            PrewarmProgress.begin(4, 16);
            assertFalse(PrewarmProgress.awaitCompletion(0, TimeUnit.NANOSECONDS));
            PrewarmProgress.finish(success);
            waiter.assertResult(true);
            assertEquals(!success, PrewarmProgress.isFailed());
            assertEquals(success, PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
        }
    }

    @Test
    void aSecondPrewarmBlocksRatherThanBeingFinishedByTheFirst() throws Exception {
        PrewarmProgress.begin(2, 4);
        PrewarmProgress.markPublished();
        PrewarmProgress.finish(true);
        PrewarmProgress.clear();
        PrewarmProgress.begin(2, 4);
        assertFalse(PrewarmProgress.isPublished());
        try (var waiter = new PrewarmWaiter(() -> PrewarmProgress.awaitCompletion(30, TimeUnit.SECONDS))) {
            waiter.assertWaiting();
            PrewarmProgress.finish(true);
            waiter.assertResult(true);
        }
    }

    @Test void lateStartsCannotEraseTheFailureOfTheSameSession() {
        PrewarmProgress.beginRootSearch(4);
        PrewarmProgress.finish(false);
        PrewarmProgress.begin(4, 4);
        PrewarmProgress.beginRootSearch(4);
        assertTrue(PrewarmProgress.isFinished());
        assertTrue(PrewarmProgress.isFailed());
        assertFalse(PrewarmProgress.isActive());
        assertFalse(PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
    }

    @Test void anOldDrainCannotClearTheReplacementSession() {
        long old = PrewarmProgress.epoch();
        var drain = new java.util.concurrent.CompletableFuture<Void>();
        drain.thenRun(() -> PrewarmProgress.ifCurrent(old, PrewarmProgress::clear));
        PrewarmProgress.clear();
        PrewarmProgress.begin(3, 2);
        drain.complete(null);
        assertTrue(PrewarmProgress.isActive());
        assertEquals(3, PrewarmProgress.snapshot().total());
    }

    @Test
    void waitingWithNoPrewarmEverStartedReturnsImmediately() {
        // 已中断的线程一旦调用闩锁等待就会走中断分支，未登记请求时应直接返回。
        Thread.currentThread().interrupt();
        try {
            assertTrue(PrewarmProgress.awaitCompletion(30, TimeUnit.SECONDS));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aRequestedPrewarmThatHasNotStartedYetStillBlocks() {
        PrewarmProgress.request();
        assertFalse(PrewarmProgress.awaitCompletion(1, TimeUnit.NANOSECONDS));
        PrewarmProgress.begin(4, 16);
        PrewarmProgress.finish(true);
        assertTrue(PrewarmProgress.awaitCompletion(1, TimeUnit.SECONDS));
    }

    @Test
    void clearingForgetsThatAPrewarmWasRequested() {
        PrewarmProgress.request();
        PrewarmProgress.clear();
        assertTrue(PrewarmProgress.awaitCompletion(0, TimeUnit.NANOSECONDS));
    }

    @Test
    void theSnapshotReportsProgressOnlyWhileActive() {
        assertFalse(PrewarmProgress.snapshot().active());
        PrewarmProgress.begin(4, 16);
        PrewarmProgress.enterRootSearch();
        var searching = PrewarmProgress.snapshot();
        assertTrue(searching.active());
        assertTrue(searching.rootSearch());
        assertEquals(4, searching.total());
        assertEquals(0, searching.percent());
        PrewarmProgress.enterPlanning();
        PrewarmProgress.setCompleted(2);
        var planning = PrewarmProgress.snapshot();
        assertFalse(planning.rootSearch());
        assertEquals(50, planning.percent());
        PrewarmProgress.finish(true);
        assertFalse(PrewarmProgress.snapshot().active());
    }

    @Test
    void completedCannotExceedTotal() {
        PrewarmProgress.begin(2, 4);
        PrewarmProgress.setCompleted(99);
        var snapshot = PrewarmProgress.snapshot();
        assertEquals(2, snapshot.completed());
        assertEquals(100, snapshot.percent());
    }

    /** 精采列数按估算显示，实际列数超过预估时仍应保留进行中状态。 */
    @Test
    void aRunningStageNeverReadsOneHundredPercentEvenPastItsEstimate() {
        PrewarmProgress.begin(4, 16);
        PrewarmProgress.setStage(PrewarmProgress.Stage.FINE_SAMPLE);
        PrewarmProgress.setSubProgress(120_376, 120_376);
        assertTrue(PrewarmProgress.snapshot().stagePercent() <= 99);
        PrewarmProgress.setSubProgress(1_205_514, 120_376);
        assertTrue(PrewarmProgress.snapshot().stagePercent() <= 99);
        PrewarmProgress.setSubProgress(60_188, 120_376);
        assertTrue(PrewarmProgress.snapshot().stagePercent() < 99);
    }
}
