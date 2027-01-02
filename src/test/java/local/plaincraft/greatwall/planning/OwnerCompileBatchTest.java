package local.plaincraft.greatwall.planning;

import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OwnerCompileBatchTest {
    @Test void shrinkingBatchPublishesEveryOwnerInOrderAndRestoresCapacity() {
        String key = "plaincraft.autotune.heapPressure";
        String old = System.setProperty(key, "0");
        var order = new java.util.ArrayList<Integer>();
        try (var batch = new OwnerCompileBatch<Integer>(64, 8, new CompileCancellation(), order::add)) {
            for (int i = 0; i < 96; i++) {
                if (i == 11) System.setProperty(key, "2");
                if (i == 19) System.setProperty(key, "3");
                if (i == 32) System.setProperty(key, "0");
                int owner = i;
                batch.add(() -> owner);
                if (i == 11 || i == 31) assertEquals(i + 1, batch.emitted());
            }
            batch.drain();
            assertEquals(64, batch.peak());
            assertEquals(java.util.stream.IntStream.range(0, 96).boxed().toList(), order);
        } finally {
            if (old == null) System.clearProperty(key); else System.setProperty(key, old);
        }
    }

    @Test void firstPlanIsPublishedOnTheOwnerWhileTheSecondIsStillCompiling() {
        var secondStarted = new CountDownLatch(1);
        var firstPublished = new CountDownLatch(1);
        var caller = Thread.currentThread();
        var published = new java.util.ArrayList<Integer>();
        try (var batch = new OwnerCompileBatch<Integer>(3, 2, new CompileCancellation(), value -> {
            assertSame(caller, Thread.currentThread());
            published.add(value);
            if (value == 1) firstPublished.countDown();
        })) {
            batch.add(() -> { await(secondStarted); return 1; });
            batch.add(() -> {
                secondStarted.countDown();
                await(firstPublished);
                return 2;
            });
            batch.add(() -> null);
            assertEquals(java.util.List.of(1, 2), published);
            assertEquals(2, batch.emitted());
        }
    }

    @Test void publishingFailureStopsTheBatchAndWaitsForStartedReaders() {
        var secondStarted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var cause = new IllegalStateException("发布失败");
        var published = new java.util.ArrayList<Integer>();
        try (var batch = new OwnerCompileBatch<Integer>(2, 2, new CompileCancellation(), value -> {
            published.add(value);
            release.countDown();
            throw cause;
        })) {
            batch.add(() -> { await(secondStarted); return 1; });
            var failure = assertThrows(IllegalStateException.class, () -> batch.add(() -> {
                secondStarted.countDown();
                await(release);
                finished.countDown();
                return 2;
            }));
            assertSame(cause, failure);
            assertEquals(0, finished.getCount());
            assertEquals(java.util.List.of(1), published);
            assertEquals(0, batch.emitted());
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @Test void fullBatchCompletesBeforeMoreEvidenceCanBeQueuedAndTailRunsOnce() {
        var visits = new AtomicIntegerArray(5);
        try (var batch = new OwnerCompileBatch<Integer>(2, 2, new CompileCancellation(), ignored -> {})) {
            batch.add(() -> visits.incrementAndGet(0));
            assertEquals(0, visits.get(0), "未满的批次须保留输入，等到批满后才执行");
            batch.add(() -> visits.incrementAndGet(1));
            assertEquals(1, visits.get(0), "批满时必须完成，不能继续积累区块证据");
            assertEquals(1, visits.get(1));
            batch.add(() -> visits.incrementAndGet(2));
            batch.add(() -> visits.incrementAndGet(3));
            batch.add(() -> visits.incrementAndGet(4));
            assertEquals(0, visits.get(4));
            // 最后一批不会凑满；重复结案也不能重跑已完成的工作。
            batch.drain();
            batch.drain();
            assertEquals(2, batch.peak());
            for (int i = 0; i < visits.length(); i++) assertEquals(1, visits.get(i), "区块任务 " + i);
        }
    }
}
