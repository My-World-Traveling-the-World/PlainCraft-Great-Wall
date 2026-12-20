package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** 用实际等待状态安排下一次启动事件，超时只负责在闩锁失效时结束测试。 */
final class PrewarmWaiter implements AutoCloseable {
    private final FutureTask<Boolean> result;
    private final Thread thread;

    PrewarmWaiter(Callable<Boolean> await) {
        result = new FutureTask<>(await);
        thread = Thread.ofPlatform().name("test-wall-prewarm").daemon().start(result);
    }

    void assertWaiting() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.isAlive() && thread.getState() != Thread.State.TIMED_WAITING
                && System.nanoTime() < deadline) Thread.sleep(1);
        assertEquals(Thread.State.TIMED_WAITING, thread.getState(), "等待者应已进入本轮闩锁");
    }

    void assertResult(boolean expected) throws Exception {
        assertEquals(expected, result.get(5, TimeUnit.SECONDS));
    }

    @Override
    public void close() throws InterruptedException {
        result.cancel(true);
        thread.join(5000);
        assertFalse(thread.isAlive(), "测试结束后仍有预热等待者");
    }
}
