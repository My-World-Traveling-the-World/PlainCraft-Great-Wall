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
public final class RemoteSegmentPrefetch {
    private long next;
    private boolean busy;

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
        var lease = request.apply(next);
        busy = true;
        lease.future().thenComposeAsync(plan -> prepare.apply(plan).thenApply(ignored -> plan), pump)
                .whenCompleteAsync((plan, error) -> {
            busy = false;
            lease.close();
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
    }
}
