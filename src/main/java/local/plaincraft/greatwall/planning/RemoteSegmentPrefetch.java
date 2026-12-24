package local.plaincraft.greatwall.planning;

import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.LongPredicate;
import local.plaincraft.greatwall.geometry.Projection;
import local.plaincraft.greatwall.model.PlanLease;
import local.plaincraft.greatwall.model.WallTypes.Axis;
import local.plaincraft.greatwall.model.WallTypes.SegmentPlan;

/** 无限墙逐段预取草稿和精采证据。游标由规划线程独占，不能作为施工或占地发布进度。 */
public final class RemoteSegmentPrefetch implements AutoCloseable {
    private long next;
    private boolean busy;
    private PlanningRequest<SegmentPlan> inFlight;

    RemoteSegmentPrefetch(long first) {
        next = first;
    }

    /** 沿墙多准备一段。横向范围与查询窗口的主廊、山脊、构件及最大查询边距一致。 */
    public static long target(Axis axis, int x, int z) {
        long lateral = ((long) z - axis.origin().z()) * axis.exQ30()
                - ((long) x - axis.origin().x()) * axis.ezQ30();
        if (Math.abs(lateral) > (512L + 512 + 96 + 512) << 30) return -1;
        return Projection.segmentAt(Projection.axisUQ8(axis, x, z)) + 1;
    }

    void advance(long target, LongPredicate fits, LongFunction<PlanLease<SegmentPlan>> request,
            Function<SegmentPlan, CompletableFuture<?>> prepare, Executor pump, Map<String, Long> state) {
        if (busy || next > target || state.containsKey("background-terminal") || !fits.test(next)) return;
        var preparation = new PlanningRequest<SegmentPlan>();
        var lease = preparation.own(request.apply(next));
        busy = true;
        inFlight = preparation;
        preparation.whenCompleteAsync((plan, error) -> {
            busy = false;
            if (inFlight == preparation) inFlight = null;
            if (error != null) {
                // 草稿、采样或写盘失败都保留同一段，租约覆盖整个准备过程。
                state.put("background-retry", next);
                return;
            }
            state.remove("background-retry");
            state.put("background-planned", next);
            state.put("background-prepared", next);
            next++;
            if (plan.geometry().terminal().isPresent() || plan.prefix().terminal().isPresent()) {
                state.put("background-terminal", 1L);
            }
        }, pump);
        preparation.finishWith(lease.future().thenComposeAsync(plan -> {
            preparation.active();
            return preparation.track(prepare.apply(plan)).thenApply(ignored -> plan);
        }, pump));
    }

    /** 仅在原推进器关闭本轮准备，先取消实际补采，再归还共享计划视图。 */
    @Override public void close() {
        if (inFlight != null) inFlight.cancel(false);
    }
}
