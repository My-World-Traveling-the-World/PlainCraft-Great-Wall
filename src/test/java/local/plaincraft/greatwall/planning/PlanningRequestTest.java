package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.model.PlanLease;
import org.junit.jupiter.api.Test;

/** 取消只传播到本次实际步骤，共享规划结果继续由其他租约使用。 */
class PlanningRequestTest {
    @Test void firstErrorKeepsItsCauseAndCancelsOtherStepsBeforeNotifyingTheCaller() {
        var request = new PlanningRequest<Void>();
        var pending = request.track(new CompletableFuture<Void>());
        var release = new AtomicInteger();
        var shared = new CompletableFuture<Void>();
        request.own(new PlanLease<>(UUID.randomUUID(), shared, release::incrementAndGet));
        var expected = new IllegalStateException("原始失败");
        assertTrue(request.completeExceptionally(expected));
        assertSame(expected, assertThrows(java.util.concurrent.CompletionException.class, request::join).getCause());
        assertTrue(pending.isCancelled());
        assertEquals(1, release.get());
        assertFalse(shared.isDone());
        assertFalse(request.cancel(false));
        assertEquals(1, release.get());
    }

    @Test void lateStepsAndLeasesAreImmediatelyReturnedAfterCancellation() {
        var request = new PlanningRequest<Void>();
        assertTrue(request.cancel(false));
        var future = request.track(new CompletableFuture<Void>());
        var release = new AtomicInteger();
        var lease = request.own(new PlanLease<>(UUID.randomUUID(), new CompletableFuture<Void>(),
                release::incrementAndGet));
        assertTrue(future.isCancelled());
        assertTrue(lease.future().isCancelled());
        assertEquals(1, release.get());
        assertThrows(java.util.concurrent.CancellationException.class, request::active);
    }
}
