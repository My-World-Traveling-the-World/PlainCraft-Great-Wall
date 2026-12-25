package local.plaincraft.greatwall.planning;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import local.plaincraft.greatwall.model.WallTypes.SegmentPlan;

/** 独占最终计划版本和落盘确认，推进器登记与发布，查询线程只读取不可变的已发布快照。 */
final class FinalPlanStage {
    private final Executor pump;
    private final Function<List<SegmentPlan>, CompletableFuture<Void>> persist;
    private final BooleanSupplier closed;
    private final Supplier<? extends Throwable> closedFailure;
    private final ConcurrentMap<String, Long> state;
    private volatile Map<Long, SegmentPlan> published = Map.of();
    /** 每批单独保留待确认版本，重叠批次失败时不会把别批尚未落盘的计划带入发布。 */
    private final ArrayDeque<Publication> pending = new ArrayDeque<>();

    FinalPlanStage(Executor pump, Function<List<SegmentPlan>, CompletableFuture<Void>> persist,
            BooleanSupplier closed, Supplier<? extends Throwable> closedFailure, ConcurrentMap<String, Long> state) {
        this.pump = pump;
        this.persist = persist;
        this.closed = closed;
        this.closedFailure = closedFailure;
        this.state = state;
    }

    SegmentPlan published(SegmentPlan original) {
        return published.getOrDefault(original.geometry().key().index(), original);
    }

    /** 仅由推进器调用，迟到的原始写入须采用该段最新的在途最终版本。 */
    SegmentPlan forPersistence(SegmentPlan original) {
        long segment = original.geometry().key().index();
        for (var iterator = pending.descendingIterator(); iterator.hasNext();) {
            var plan = iterator.next().versions().get(segment);
            if (plan != null) return plan;
        }
        return published(original);
    }

    CompletableFuture<Void> freeze(List<SegmentPlan> plans) {
        var frozen = List.copyOf(plans);
        var result = new CompletableFuture<Void>();
        if (closed.getAsBoolean()) return CompletableFuture.failedFuture(closedFailure.get());
        try {
            pump.execute(() -> {
                if (closed.getAsBoolean()) { result.completeExceptionally(closedFailure.get()); return; }
                var versions = new HashMap<Long, SegmentPlan>();
                for (var plan : frozen) versions.put(plan.geometry().key().index(), plan);
                var publication = new Publication(Map.copyOf(versions), result, System.nanoTime());
                pending.addLast(publication);
                state.merge("final-plan-submitted", 1L, Long::sum);
                state.put("final-plan-pending", (long) pending.size());
                try {
                    persist.apply(frozen).whenComplete((ignored, failure) -> {
                        if (closed.getAsBoolean()) {
                            result.completeExceptionally(failure == null ? closedFailure.get() : failure);
                            return;
                        }
                        try { pump.execute(() -> finish(publication, failure)); }
                        catch (RejectedExecutionException stopped) { result.completeExceptionally(stopped); }
                    });
                } catch (Throwable failure) { finish(publication, failure); }
            });
        } catch (RejectedExecutionException stopped) { result.completeExceptionally(stopped); }
        return result;
    }

    private void finish(Publication publication, Throwable failure) {
        pending.remove(publication);
        state.put("final-plan-pending", (long) pending.size());
        // 这是登记到确认发布的阶段墙钟，包含串行磁盘队列和推进回调的等待。
        long duration = System.nanoTime() - publication.started();
        state.merge("final-plan-publish-nanos", duration, Long::sum);
        state.merge("final-plan-max-publish-nanos", duration, Math::max);
        if (failure != null) {
            state.merge("final-plan-failures", 1L, Long::sum);
            publication.result().completeExceptionally(failure);
        } else if (closed.getAsBoolean()) {
            publication.result().completeExceptionally(closedFailure.get());
        } else {
            // 按已完成的本批增量合并，不能用登记时的旧快照覆盖其他批次的成功发布。
            var values = new HashMap<>(published);
            values.putAll(publication.versions());
            published = Map.copyOf(values);
            state.merge("final-plan-completed", 1L, Long::sum);
            publication.result().complete(null);
        }
    }

    /** 调用方先结束等待，原有磁盘队列仍负责实际排空，迟到确认不能发布。 */
    void close() {
        for (var publication : pending) publication.result().completeExceptionally(closedFailure.get());
        pending.clear();
        state.put("final-plan-pending", 0L);
    }

    private record Publication(Map<Long, SegmentPlan> versions, CompletableFuture<Void> result, long started) {}
}
