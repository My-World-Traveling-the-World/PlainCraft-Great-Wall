package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 分段采样只唤醒长城编译。整窗计划与保护均已发布后，才允许下游开始生成区块。 */
class PrewarmWorldgenGateTest {
    @AfterEach
    void clearState() {
        PrewarmProgress.clear();
    }

    @Test
    void theSegmentSignalDoesNotReleaseTheWorldgenGate() throws Exception {
        PrewarmProgress.clear();
        PrewarmProgress.begin(4, 16);

        try (var waiter = new PrewarmWaiter(() -> PrewarmProgress.awaitWorldgenReady(30, TimeUnit.SECONDS))) {
            waiter.assertWaiting();
            PrewarmProgress.signalReady();
            assertTrue(PrewarmProgress.awaitCompletion(0, TimeUnit.NANOSECONDS));
            assertFalse(PrewarmProgress.awaitWorldgenReady(0, TimeUnit.NANOSECONDS));
            PrewarmProgress.signalWorldgenReady();
            waiter.assertResult(true);
        }
    }

    @Test
    void publishingReleasesTheWorldgenGate() {
        PrewarmProgress.begin(4, 16);
        assertFalse(PrewarmProgress.awaitWorldgenReady(0, TimeUnit.NANOSECONDS),
                "启动窗口编译完成前仍需等待");

        PrewarmProgress.finish(true);
        assertTrue(PrewarmProgress.awaitWorldgenReady(0, TimeUnit.NANOSECONDS));
    }

    /** 失败时结束内部等待，道路继续等待有效的长城占地。 */
    @Test
    void aFailedPrewarmHoldsTheWorldgenGate() {
        PrewarmProgress.begin(4, 16);

        PrewarmProgress.finish(false);
        assertFalse(PrewarmProgress.awaitWorldgenReady(0, TimeUnit.NANOSECONDS));
        assertTrue(PrewarmProgress.awaitCompletion(0, TimeUnit.NANOSECONDS));
    }

    @Test
    void aSuccessfulPrewarmReleasesTheWorldgenGate() {
        PrewarmProgress.begin(4, 16);

        PrewarmProgress.finish(true);
        assertTrue(PrewarmProgress.awaitWorldgenReady(0, TimeUnit.NANOSECONDS));
        assertTrue(PrewarmProgress.awaitCompletion(0, TimeUnit.NANOSECONDS));
    }

    @Test
    void withoutARequestedPrewarmTheGateIsOpen() {
        PrewarmProgress.clear();

        // 兼容入口允许缺省预热，生产道路入口则要求当前会话明确放行。
        assertTrue(PrewarmProgress.awaitWorldgenReady(0, TimeUnit.NANOSECONDS));
        assertFalse(PrewarmProgress.awaitWorldgenReadyStrict(0, TimeUnit.NANOSECONDS));
    }

    @Test
    void aNewWorldPrewarmClosesTheGateAgain() {
        PrewarmProgress.begin(4, 16);
        PrewarmProgress.finish(true);
        assertTrue(PrewarmProgress.awaitWorldgenReady(0, TimeUnit.NANOSECONDS));

        PrewarmProgress.clear();
        PrewarmProgress.begin(4, 16);
        assertFalse(PrewarmProgress.awaitWorldgenReady(0, TimeUnit.NANOSECONDS),
                "新一轮预热必须等待本轮计划发布");
    }
}
