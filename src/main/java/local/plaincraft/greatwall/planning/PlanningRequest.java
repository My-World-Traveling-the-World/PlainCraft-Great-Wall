package local.plaincraft.greatwall.planning;

import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import local.plaincraft.greatwall.model.PlanLease;

/**
 * 一次独立准备请求拥有实际异步步骤及租约。
 * 外层取消或首错立即取消尚未结束的步骤，租约在请求结案时归还，共享规划只关闭本请求的视图。
 */
public final class PlanningRequest<T> extends CompletableFuture<T> {
    private final Set<CompletableFuture<?>> pending = ConcurrentHashMap.newKeySet();
    private final Set<PlanLease<?>> leases = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean settling = new AtomicBoolean();

    public void active() {
        if (settling.get()) throw new CancellationException("规划准备请求已结案");
    }

    public <V> CompletableFuture<V> track(CompletableFuture<V> future) {
        pending.add(future);
        future.whenComplete((value, failure) -> pending.remove(future));
        if (settling.get()) future.cancel(false);
        return future;
    }

    public <V> PlanLease<V> own(PlanLease<V> lease) {
        leases.add(lease);
        if (settling.get()) {
            lease.close();
            leases.remove(lease);
        }
        return lease;
    }

    public void finishWith(CompletableFuture<T> future) {
        track(future).whenComplete((value, failure) -> {
            if (failure == null) complete(value);
            else completeExceptionally(failure);
        });
    }

    @Override public boolean complete(T value) {
        if (!settling.compareAndSet(false, true)) return false;
        release(false);
        return super.complete(value);
    }

    @Override public boolean completeExceptionally(Throwable failure) {
        if (!settling.compareAndSet(false, true)) return false;
        release(true);
        return super.completeExceptionally(failure);
    }

    @Override public boolean cancel(boolean interrupt) {
        if (!settling.compareAndSet(false, true)) return false;
        release(true);
        return super.cancel(interrupt);
    }

    private void release(boolean cancel) {
        if (cancel) pending.forEach(future -> future.cancel(false));
        leases.forEach(PlanLease::close);
        leases.clear();
    }
}
