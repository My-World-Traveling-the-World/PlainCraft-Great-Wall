package local.plaincraft.greatwall.planning;

import java.util.Comparator;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import local.plaincraft.greatwall.model.WallTypes.JobProgress;
import local.plaincraft.greatwall.model.WallTypes.Priority;
import local.plaincraft.greatwall.model.WallTypes.SegmentPlan;

/** 输入列已冻结的高度求解独占一个 CPU 线程，队列与结果交付仍由规划推进器管理。 */
final class ContractStage {
    static final String THREAD_PREFIX = "pgw-contract-";
    private final PlannerPump pump;
    private final ExecutorService worker;
    private final ConcurrentMap<String, Long> state;
    private final Map<UUID, JobProgress> progress;
    private final BiConsumer<Long, Throwable> onFailure;
    private final Supplier<? extends Throwable> closedFailure;
    private final PriorityQueue<Task> pending = new PriorityQueue<>(
            Comparator.comparing((Task task) -> task.priority).thenComparingLong(task -> task.sequence));
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private Task active;
    private long sequence;
    private boolean closed;

    ContractStage(PlannerPump pump, UUID session, ConcurrentMap<String, Long> state,
            Map<UUID, JobProgress> progress, BiConsumer<Long, Throwable> onFailure,
            Supplier<? extends Throwable> closedFailure) {
        this.pump = pump;
        this.state = state;
        this.progress = progress;
        this.onFailure = onFailure;
        this.closedFailure = closedFailure;
        worker = Executors.newSingleThreadExecutor(action -> {
            var thread = new Thread(action, THREAD_PREFIX + session);
            thread.setDaemon(true);
            return thread;
        });
    }

    /** 仅接收已准入计划的末段工作，现有计划准入最多允许四项同时在途。 */
    void submit(long segment, Priority priority, CompletableFuture<SegmentPlan> result,
            Supplier<SegmentPlan> compute) {
        if (closed) {
            result.completeExceptionally(closedFailure.get());
            return;
        }
        if (result.isDone()) return;
        var task = new Task(sequence++, segment, priority, result, compute);
        pending.add(task);
        state.merge("contract-submitted", 1L, Long::sum);
        progress.put(task.id, new JobProgress(task.id, "HEIGHT_CONTRACT", 0, 1, true));
        result.whenComplete((value, failure) -> {
            if (!result.isCancelled()) return;
            try {
                pump.execute(() -> {
                    if (pending.remove(task)) {
                        progress.remove(task.id);
                        state.merge("contract-cancelled", 1L, Long::sum);
                        dispatch();
                    }
                });
            } catch (RejectedExecutionException stopped) {
                // 关闭已结束所有结果，实际执行线程仍通过排空回执归还。
            }
        });
        dispatch();
    }

    void promote(long segment, Priority priority) {
        for (var task : pending.toArray(Task[]::new)) {
            if (task.segment == segment && priority.compareTo(task.priority) < 0) {
                pending.remove(task);
                task.priority = priority;
                pending.add(task);
            }
        }
    }

    private void dispatch() {
        state.put("contract-queued", (long) pending.size());
        if (closed || active != null) return;
        while (!pending.isEmpty()) {
            var task = pending.remove();
            state.put("contract-queued", (long) pending.size());
            if (task.result.isDone()) {
                progress.remove(task.id);
                state.merge("contract-cancelled", 1L, Long::sum);
                continue;
            }
            active = task;
            state.put("contract-active", 1L);
            worker.execute(() -> run(task));
            return;
        }
    }

    private void run(Task task) {
        SegmentPlan plan = null;
        Throwable failure = null;
        long started = System.nanoTime();
        try {
            if (!task.result.isDone()) {
                state.merge("contract-started", 1L, Long::sum);
                plan = task.compute.get();
            }
        } catch (Throwable error) {
            failure = error;
        }
        long duration = System.nanoTime() - started;
        state.merge("contract-compute-nanos", duration, Long::sum);
        state.merge("contract-max-nanos", duration, Math::max);
        var value = plan;
        var error = failure;
        try {
            pump.execute(() -> finish(task, value, error));
        } catch (RejectedExecutionException stopped) {
            task.result.completeExceptionally(closedFailure.get());
        }
    }

    private void finish(Task task, SegmentPlan plan, Throwable failure) {
        active = null;
        state.put("contract-active", 0L);
        progress.remove(task.id);
        if (!task.result.isDone()) {
            if (closed) task.result.completeExceptionally(closedFailure.get());
            else if (failure != null) {
                onFailure.accept(task.segment, failure);
                state.merge("contract-failures", 1L, Long::sum);
                task.result.completeExceptionally(failure);
            } else {
                state.merge("contract-completed", 1L, Long::sum);
                task.result.complete(plan);
            }
        } else if (task.result.isCancelled()) {
            state.merge("contract-cancelled", 1L, Long::sum);
        }
        dispatch();
    }

    /** 先结束调用方等待，再等当前有界求解真正退出；迟到结果不能重新发布。 */
    void close() {
        if (closed) return;
        closed = true;
        for (var task : pending) {
            task.result.completeExceptionally(closedFailure.get());
            progress.remove(task.id);
        }
        pending.clear();
        state.put("contract-queued", 0L);
        if (active != null) {
            active.result.completeExceptionally(closedFailure.get());
            progress.remove(active.id);
        }
        worker.execute(() -> {
            state.put("contract-active", 0L);
            drained.complete(null);
        });
        worker.shutdown();
    }

    CompletableFuture<Void> drain() { return drained.copy(); }

    private static final class Task {
        final UUID id = UUID.randomUUID();
        final long sequence, segment;
        final CompletableFuture<SegmentPlan> result;
        final Supplier<SegmentPlan> compute;
        Priority priority;

        Task(long sequence, long segment, Priority priority, CompletableFuture<SegmentPlan> result,
                Supplier<SegmentPlan> compute) {
            this.sequence = sequence;
            this.segment = segment;
            this.priority = priority;
            this.result = result;
            this.compute = compute;
        }
    }
}
