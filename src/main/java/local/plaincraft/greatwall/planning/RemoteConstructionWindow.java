package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.LongFunction;
import local.plaincraft.greatwall.model.PlanLease;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 远段定高向后补齐受影响的邻段，直到窗口首站不再变化，避免在已发布墙体上接出台阶。 */
public final class RemoteConstructionWindow {
    public record Prepared(List<SegmentPlan> plans, FineHeightIndex terrain, long firstUpdated) {}
    private final WorldRecipe recipe;
    private final LongFunction<PlanLease<SegmentPlan>> request;
    private final Function<SegmentPlan, CompletableFuture<FineHeightIndex>> sample;
    private final Runnable active;
    private final java.util.concurrent.Executor executor;
    private final TreeMap<Long, SegmentPlan> originals = new TreeMap<>();
    private final PlanningRequest<Prepared> result = new PlanningRequest<>();
    private FineHeightIndex terrain;
    private final long current;
    private final long firstRequired;

    private RemoteConstructionWindow(WorldRecipe recipe, SegmentPlan plan,
            LongFunction<PlanLease<SegmentPlan>> request,
            Function<SegmentPlan, CompletableFuture<FineHeightIndex>> sample, Runnable active, long firstRequired,
            java.util.concurrent.Executor executor) {
        this.recipe = recipe;
        this.request = request;
        this.sample = sample;
        this.active = active;
        this.executor = executor;
        current = plan.geometry().key().index();
        this.firstRequired = firstRequired;
        originals.put(current, plan);
    }

    /** 邻段沿用正式计划租约与逐段精采缓存，错误交回本段重试，不改变全局就绪状态。 */
    public static CompletableFuture<Prepared> prepare(WorldRecipe recipe, SegmentPlan plan,
            LongFunction<PlanLease<SegmentPlan>> request,
            Function<SegmentPlan, CompletableFuture<FineHeightIndex>> sample, Runnable active, long firstRequired) {
        return prepare(recipe, plan, request, sample, active, firstRequired,
                java.util.concurrent.ForkJoinPool.commonPool());
    }

    /** 生产续接登记到会话执行器，关闭时连同邻段求解一起排空。 */
    public static CompletableFuture<Prepared> prepare(WorldRecipe recipe, SegmentPlan plan,
            LongFunction<PlanLease<SegmentPlan>> request,
            Function<SegmentPlan, CompletableFuture<FineHeightIndex>> sample, Runnable active, long firstRequired,
            java.util.concurrent.Executor executor) {
        if (firstRequired < 0 || firstRequired > plan.geometry().key().index())
            return CompletableFuture.failedFuture(new IllegalArgumentException("远段重试起点越界"));
        var work = new RemoteConstructionWindow(recipe, plan, request, sample, active, firstRequired, executor);
        try {
            active.run();
            var prepared = work.result.track(sample.apply(plan)).thenComposeAsync(index -> {
                work.result.active();
                work.terrain = index;
                return work.current == 0 ? work.solve() : work.prepend(work.current - 1);
            }, executor);
            work.result.finishWith(prepared);
        } catch (Throwable failure) {
            work.result.completeExceptionally(failure);
        }
        return work.result;
    }

    private CompletableFuture<Prepared> prepend(long index) {
        result.active();
        active.run();
        var lease = result.own(request.apply(index));
        return lease.future().thenCompose(sampled -> result.track(sample.apply(sampled)).thenComposeAsync(columns -> {
            result.active();
            active.run();
            originals.put(index, sampled);
            terrain = terrain.withSupplemental(List.copyOf(columns.columns()));
            return solve();
        }, executor));
    }

    private CompletableFuture<Prepared> solve() {
        result.active();
        active.run();
        if (originals.firstKey() > firstRequired) return prepend(originals.firstKey() - 1);
        var solved = WindowHeightEnvelope.solve(recipe, List.copyOf(originals.values()), terrain,
                StructureObstacleIndex.empty(0));
        var first = solved.getFirst();
        var original = originals.firstEntry().getValue();
        // 缓坡影响尚未收敛时继续向后取一段，不能把窗口边缘强行锁死而放弃可建墙线。
        if (original.geometry().key().index() > 0
                && !sameBoundaryHeight(first, original)) return prepend(original.geometry().key().index() - 1);
        long updated = firstRequired;
        for (var plan : solved) {
            var before = originals.get(plan.geometry().key().index());
            if (!plan.stations().stations().equals(before.stations().stations()) || !plan.sites().equals(before.sites()))
                updated = Math.min(updated, plan.geometry().key().index());
        }
        // 编译受影响窗口的首块时仍要带上其前一段的贡献，防止整块替换丢掉旧半截墙。
        if (updated == originals.firstKey() && updated > 0) {
            final long firstUpdated = updated;
            var lease = result.own(request.apply(updated - 1));
            return lease.future().thenCompose(context -> result.track(sample.apply(context)).thenApplyAsync(columns -> {
                result.active();
                active.run();
                var plans = new ArrayList<SegmentPlan>();
                plans.add(context);
                plans.addAll(solved);
                return new Prepared(List.copyOf(plans), terrain.withSupplemental(List.copyOf(columns.columns())), firstUpdated);
            }, executor));
        }
        return CompletableFuture.completedFuture(new Prepared(solved, terrain, updated));
    }

    private static boolean sameBoundaryHeight(SegmentPlan a, SegmentPlan b) {
        var left = a.stations().stations();
        var right = b.stations().stations();
        return left.isEmpty() && right.isEmpty() || !left.isEmpty() && !right.isEmpty()
                && left.getFirst().walkY() == right.getFirst().walkY();
    }
}
