package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 启动线程轮询分段采样，继续驱动服务端回调。道路另等整窗发布及保护恢复。 */
class PrewarmProgressPollTest {
    @BeforeEach
    @AfterEach
    void clearState() {
        PrewarmProgress.clear();
    }

    private static boolean poll() {
        return PrewarmProgress.awaitCompletion(0, TimeUnit.NANOSECONDS);
    }

    @Test
    void aPollReturnsWhileTheRootSearchIsStillRunning() throws Exception {
        PrewarmProgress.request();
        PrewarmProgress.beginRootSearch(16);
        // 等待轮询返回后才允许结束选址，调度延迟不会影响对先后顺序的判断。
        try (var caller = new PrewarmWaiter(PrewarmProgressPollTest::poll)) {
            caller.assertResult(false);
            assertTrue(PrewarmProgress.isActive());
        }
    }

    @Test
    void pollFollowsTheStartupStagesUntilCompilationCanBegin() {
        PrewarmProgress.request();
        assertFalse(poll());
        PrewarmProgress.beginRootSearch(16);
        assertFalse(poll());
        PrewarmProgress.begin(4, 16);
        for (int segment = 1; segment <= 4; segment++) {
            PrewarmProgress.setCompleted(segment);
            assertFalse(poll(), "计数到达目标仍需分段任务正式结案");
        }
        PrewarmProgress.signalReady();
        assertTrue(poll());
        assertFalse(PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
        PrewarmProgress.finish(true);
        assertTrue(poll());
    }

    @Test
    void noPrewarmAtAllReportsDoneImmediately() {
        assertTrue(poll());
        assertFalse(PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
    }

    @Test
    void aFailedPrewarmEndsPollingButHoldsTheRoadGate() {
        PrewarmProgress.request();
        PrewarmProgress.beginRootSearch(16);
        assertFalse(poll());
        PrewarmProgress.finish(false);
        assertTrue(poll());
        assertTrue(PrewarmProgress.isFailed());
        assertFalse(PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
    }

    @Test
    void theRootSearchWindowReportsNotDone() {
        PrewarmProgress.beginRootSearch(16);
        assertFalse(poll(), "选址阶段尚未确定段数，仍需等待本轮采样");
    }

    @Test
    void aNewSessionStartsClean() {
        PrewarmProgress.request();
        PrewarmProgress.begin(4, 16);
        PrewarmProgress.finish(true);
        PrewarmProgress.clear();
        assertTrue(poll());
        assertFalse(PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
    }
}
