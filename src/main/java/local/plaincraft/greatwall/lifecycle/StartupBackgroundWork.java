package local.plaincraft.greatwall.lifecycle;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.FailureCode;

/** 在会话现有执行器上准备启动数据，关闭后拒绝领取结果，排空后才允许释放执行器。 */
final class StartupBackgroundWork implements AutoCloseable, Executor {
    private final Executor executor;
    private final Runnable active;
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private boolean closed;
    private int pending;

    StartupBackgroundWork(Executor executor, Runnable active) {
        this.executor = executor;
        this.active = active;
    }

    /** CompletableFuture 的编译续接也登记到同一排空计数，关闭不能提前释放其输入和执行器。 */
    @Override public void execute(Runnable action) {
        synchronized (this) {
            if (closed) throw new java.util.concurrent.RejectedExecutionException("长城启动任务已关闭");
            pending++;
        }
        var finished = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            executor.execute(() -> {
                try { action.run(); }
                finally { if (finished.compareAndSet(false, true)) settled(); }
            });
        } catch (RuntimeException failure) {
            // 直接执行器也可能由任务体抛出异常，此时 finally 已经结算。
            if (finished.compareAndSet(false, true)) settled();
            throw failure;
        }
    }

    <T> CompletableFuture<T> submit(Supplier<T> action) {
        var result = new CompletableFuture<T>();
        try {
            execute(() -> {
                try {
                    checkActive();
                    T value = action.get();
                    checkActive();
                    result.complete(value);
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                }
            });
        } catch (RuntimeException failure) {
            result.completeExceptionally(failure);
        }
        // 取消某个等待视图不会提前释放实际还在读盘或求解的任务。
        return result.copy();
    }

    private void checkActive() {
        synchronized (this) {
            if (closed) throw closedFailure();
        }
        active.run();
    }

    private synchronized void settled() {
        pending--;
        if (closed && pending == 0) drained.complete(null);
    }

    CompletableFuture<Void> drain() { return drained.copy(); }

    @Override public synchronized void close() {
        closed = true;
        if (pending == 0) drained.complete(null);
    }

    private static WallFailure closedFailure() {
        return new WallFailure(FailureCode.CLOSED, "长城启动后台任务已关闭");
    }
}
