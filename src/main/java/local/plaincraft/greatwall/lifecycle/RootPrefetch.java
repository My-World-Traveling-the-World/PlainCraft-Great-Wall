package local.plaincraft.greatwall.lifecycle;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.FailureCode;
import local.plaincraft.greatwall.terrain.OracleLane;

/** 只向空闲辅助通道预取有限地形列，候选顺序和最终选线仍由主通道决定。 */
final class RootPrefetch {
    private static final int MAX_COLUMNS_PER_LANE = 64;
    private final BooleanSupplier stopped;
    private final Set<OracleLane> inFlight = ConcurrentHashMap.newKeySet();
    private final AtomicLong batches = new AtomicLong();
    private final AtomicLong submissions = new AtomicLong();
    private final AtomicLong refusals = new AtomicLong();
    private final AtomicLong taskFailures = new AtomicLong();
    private final AtomicLong busyLaneSkips = new AtomicLong();
    private final AtomicLong claimedColumns = new AtomicLong();
    private final AtomicLong completedColumns = new AtomicLong();
    private final AtomicLong duplicateColumns = new AtomicLong();
    private volatile int lastSize;

    RootPrefetch(BooleanSupplier stopped) {
        this.stopped = stopped;
    }

    void schedule(RootSearch search, OracleLane primary, List<OracleLane> lanes) {
        if (stopped.getAsBoolean() || lanes == null || lanes.size() < 2) return;
        var available = new ArrayList<OracleLane>();
        for (var lane : lanes) {
            if (lane == primary) continue;
            if (inFlight.contains(lane)) busyLaneSkips.incrementAndGet();
            else available.add(lane);
        }
        if (available.isEmpty()) return;
        // 先确认有空闲通道，再枚举当前阶段仍需要的列。
        var pending = search.pendingCoarseReads();
        if (pending.isEmpty()) pending = search.pendingFootprintReads();
        if (pending.isEmpty()) return;
        int perLane = Math.min(MAX_COLUMNS_PER_LANE,
                Math.max(4, (pending.size() + available.size() - 1) / available.size()));
        int cursor = 0;
        boolean submitted = false;
        for (var lane : available) {
            if (cursor >= pending.size()) break;
            if (!inFlight.add(lane)) continue;
            int end = Math.min(pending.size(), cursor + perLane);
            var mine = new ArrayList<RootSearch.ColumnKey>(end - cursor);
            for (; cursor < end; cursor++) {
                var key = pending.get(cursor);
                if (search.claimPrefetch(key)) mine.add(key);
            }
            if (mine.isEmpty()) {
                inFlight.remove(lane);
                continue;
            }
            try {
                var accepted = lane.submit(oracle -> {
                    try {
                        for (var key : mine) {
                            if (stopped.getAsBoolean()) break;
                            if (search.prefetch(key, oracle)) completedColumns.incrementAndGet();
                            else duplicateColumns.incrementAndGet();
                        }
                    } finally {
                        search.releasePrefetch(mine);
                    }
                    return null;
                });
                submissions.incrementAndGet();
                claimedColumns.addAndGet(mine.size());
                submitted = true;
                accepted.whenComplete((ignored, failure) -> {
                    if (failure != null) {
                        Throwable cause = failure instanceof java.util.concurrent.CompletionException
                                ? failure.getCause() : failure;
                        if (cause instanceof WallFailure wall
                                && (wall.code() == FailureCode.CAPACITY || wall.code() == FailureCode.CLOSED)) {
                            refusals.incrementAndGet();
                        } else taskFailures.incrementAndGet();
                        search.releasePrefetch(mine);
                    }
                    inFlight.remove(lane);
                });
            } catch (RuntimeException refused) {
                refusals.incrementAndGet();
                search.releasePrefetch(mine);
                inFlight.remove(lane);
            }
        }
        if (submitted) {
            batches.incrementAndGet();
            lastSize = pending.size();
        }
    }

    Map<String, Long> diagnostics() {
        return Map.of("prefetch-batches", batches.get(),
                "prefetch-submissions", submissions.get(),
                "prefetch-lane-refusals", refusals.get(),
                "prefetch-task-failures", taskFailures.get(),
                "prefetch-last-size", (long) lastSize,
                "prefetch-busy-lane-skips", busyLaneSkips.get(),
                "prefetch-active-lanes", (long) inFlight.size(),
                "prefetch-claimed-columns", claimedColumns.get(),
                "prefetch-completed-columns", completedColumns.get(),
                "prefetch-duplicate-columns", duplicateColumns.get());
    }
}
