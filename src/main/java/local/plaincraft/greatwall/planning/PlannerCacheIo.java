package local.plaincraft.greatwall.planning;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.function.Consumer;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;

/** 可选缓存与必需证据分别限额，按同一磁盘队列的提交顺序执行。 */
final class PlannerCacheIo {
    private static final int MAX_PENDING = 128;
    private final Executor pump, io;
    private final SegmentCacheStore store;
    private final ConcurrentHashMap<String, Long> state;
    private final Consumer<WallFailure> fatal;
    private record Pending(Runnable action, Consumer<WallFailure> rejected, boolean required) {}
    private final ArrayDeque<Pending> queue = new ArrayDeque<>();
    private boolean active;
    private final java.util.Set<CompletableFuture<Void>> requiredWrites = ConcurrentHashMap.newKeySet();
    /** 关闭后仍在磁盘线程中的任务必须结案，才能对外报告调度器已排空。 */
    private final java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
    private final CompletableFuture<Void> drained = new CompletableFuture<>();

    PlannerCacheIo(Executor pump, Executor io, SegmentCacheStore store,
            ConcurrentHashMap<String, Long> state, Consumer<WallFailure> fatal) {
        this.pump = pump;
        this.io = io;
        this.store = store;
        this.state = state;
        this.fatal = fatal;
    }

    CompletableFuture<Optional<SegmentPlan>> readPlan(SegmentKey key) {
        return read(() -> store.readPlan(key));
    }

    CompletableFuture<Optional<SegmentGeometry>> readGeometry(SegmentKey key) {
        return read(() -> store.readGeometry(key));
    }

    CompletableFuture<Optional<PrefixSummary>> readPrefix(long segment) {
        return read(() -> store.readPrefix(segment, store.recipeHash()));
    }

    private <T> CompletableFuture<Optional<T>> read(IoRead<T> operation) {
        if (state.containsKey("cache-disabled")) return CompletableFuture.completedFuture(Optional.empty());
        var result = new CompletableFuture<Optional<T>>();
        try {
            execute(() -> {
                try { result.complete(operation.read()); }
                catch (IOException error) { state.put("cache-disabled", 1L); result.complete(Optional.empty()); }
                catch (Throwable error) { result.completeExceptionally(error); }
            }, failure -> {
                noteRejection();
                result.complete(Optional.empty());
            });
        } catch (RejectedExecutionException full) {
            noteRejection();
            result.complete(Optional.empty());
        }
        return result;
    }

    void persist(SegmentGeometry value) { write(() -> store.writeGeometry(value)); }
    void persist(SegmentPlan value) { write(() -> store.writePlan(value)); }
    CompletableFuture<Void> persistPrefix(PrefixSummary value) {
        return write(() -> store.writePrefix(value, store.recipeHash()));
    }

    CompletableFuture<Void> resetRemoteStructurePrefixes(long firstRemote) {
        return requiredWrite(() -> store.invalidate(firstRemote, firstRemote, store.recipeHash()));
    }

    CompletableFuture<Void> verifyStructureEvidence(long segment, String hash) {
        return requiredWrite(() -> store.verifyStructureEvidence(segment, hash));
    }

    CompletableFuture<Void> persistFinalPlans(java.util.List<SegmentPlan> plans) {
        // 与原始计划共用串行磁盘队列，确保最终高度不会被较早计划的写入覆盖。
        return requiredWrite(() -> {
            for (var plan : plans) {
                if (closed()) throw new WallFailure(FailureCode.CLOSED, "计划写入时调度器已关闭");
                store.writePlan(plan);
            }
        });
    }

    private CompletableFuture<Void> requiredWrite(IoWrite operation) {
        var result = new CompletableFuture<Void>();
        requiredWrites.add(result);
        result.whenComplete((ignored, error) -> requiredWrites.remove(result));
        try { execute(() -> {
            try {
                if (closed()) throw new WallFailure(FailureCode.CLOSED, "缓存证据写入前调度器已关闭");
                operation.write();
                if (closed()) throw new WallFailure(FailureCode.CLOSED, "计划写入结束时调度器已关闭");
                result.complete(null);
            } catch (Throwable failure) { result.completeExceptionally(failure); }
        }); } catch (RuntimeException rejected) {
            var failure = new WallFailure(closed() ? FailureCode.CLOSED : FailureCode.IO_FAILED,
                    "必需计划写入未能排队", rejected);
            result.completeExceptionally(failure);
            rejectRequired(failure);
        }
        return result;
    }

    private CompletableFuture<Void> write(IoWrite operation) {
        if (state.containsKey("cache-disabled") || closed()) return CompletableFuture.completedFuture(null);
        var result = new CompletableFuture<Void>();
        try {
            execute(() -> {
                try { operation.write(); result.complete(null); }
                catch (IOException error) { state.put("cache-disabled", 1L); result.complete(null); }
                catch (Throwable error) { result.completeExceptionally(error); }
            }, failure -> {
                noteRejection();
                result.complete(null);
            });
        } catch (RejectedExecutionException full) {
            noteRejection();
            result.complete(null);
        }
        return result;
    }

    private void noteRejection() {
        // 队列满只跳过本次操作，后续还可以命中缓存。
        if (closed()) state.put("cache-disabled", 1L);
        else state.merge("cache-backpressure", 1L, Long::sum);
    }

    void execute(Runnable task) {
        execute(task, this::rejectRequired, true);
    }

    private void rejectRequired(WallFailure failure) {
        requiredWrites.forEach(future -> future.completeExceptionally(failure));
        if (failure.code() != FailureCode.CLOSED) {
            state.put("cache-disabled", 1L);
            fatal.accept(failure);
        }
    }

    private void execute(Runnable task, Consumer<WallFailure> onRejected) {
        execute(task, onRejected, false);
    }

    private void execute(Runnable task, Consumer<WallFailure> onRejected, boolean required) {
        if (closed()) throw new RejectedExecutionException("planner closed");
        // 分开准入以免可重建缓存挤掉最终计划；共用 FIFO，避免旧稿晚写覆盖最终高度。
        String capacityKey = required ? "io-required-pending" : "io-optional-pending";
        boolean[] admitted = {false};
        state.compute(capacityKey, (key, old) -> {
            long count = old == null ? 0 : old;
            if (count >= MAX_PENDING) return count;
            admitted[0] = true;
            return count + 1;
        });
        if (!admitted[0]) throw new RejectedExecutionException("planner cache IO queue capacity");
        state.merge("io-pending", 1L, Long::sum);
        inFlight.incrementAndGet();
        try {
            pump.execute(() -> {
                if (closed()) {
                    try { onRejected.accept(new WallFailure(FailureCode.CLOSED, "缓存操作在关闭后取消")); }
                    finally { release(required); }
                    return;
                }
                queue.addLast(new Pending(task, onRejected, required));
                pumpQueue();
            });
        } catch (RuntimeException rejected) {
            release(required);
            throw rejected;
        }
    }

    private void pumpQueue() {
        if (active || queue.isEmpty() || closed()) return;
        active = true;
        Pending next = queue.removeFirst();
        try {
            io.execute(() -> {
                try { next.action().run(); }
                finally {
                    release(next.required());
                    try { pump.execute(() -> { active = false; pumpQueue(); }); }
                    catch (RejectedExecutionException closing) { /* 关闭已结案公开规划请求。 */ }
                }
            });
        } catch (RuntimeException rejected) {
            active = false;
            release(next.required());
            var failure = new WallFailure(FailureCode.IO_FAILED, "磁盘执行器拒绝缓存操作", rejected);
            next.rejected().accept(failure);
            // 可重建读写被拒后继续处理队列，必需写入则由失败处理器结束会话。
            pumpQueue();
        }
    }

    void discardQueued() {
        // 仅归还未送往磁盘的额度；在跑的任务退出时会归还自己的额度。
        var failure = new WallFailure(FailureCode.CLOSED, "计划写入在调度器关闭时取消");
        while (!queue.isEmpty()) {
            var next = queue.removeFirst();
            try { next.rejected().accept(failure); }
            finally { release(next.required()); }
        }
        requiredWrites.forEach(future -> future.completeExceptionally(failure));
        completeDrainIfSettled();
    }

    /** 关闭路径等待已经送入磁盘执行器的最后一项写入。 */
    CompletableFuture<Void> drain() {
        completeDrainIfSettled();
        return drained;
    }

    private void release(boolean required) {
        state.computeIfPresent(required ? "io-required-pending" : "io-optional-pending", (key, old) -> old - 1);
        state.computeIfPresent("io-pending", (key, old) -> old - 1);
        int remaining = inFlight.decrementAndGet();
        if (remaining < 0) throw new IllegalStateException("planner cache IO in-flight count underflow");
        completeDrainIfSettled();
    }

    private void completeDrainIfSettled() {
        if (closed() && inFlight.get() == 0) drained.complete(null);
    }

    private boolean closed() { return state.containsKey("closed"); }

    @FunctionalInterface private interface IoRead<T> { Optional<T> read() throws IOException; }
    @FunctionalInterface private interface IoWrite { void write() throws IOException; }
}
