package local.plaincraft.greatwall.planning;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;

/** 一批只含同一候选的缺列。各分片独占自己的结果槽，全部归还后才交给楼址游标。 */
final class SiteProbeBatch {
    private final boolean exact;
    private final SiteKind kind;
    private final List<Cursor> slices = new ArrayList<>();
    private final AtomicInteger firstRejected = new AtomicInteger(Integer.MAX_VALUE);

    SiteProbeBatch(Iterable<Point2q> points, boolean exact, int width, int lanes) {
        this(points, exact, width, lanes, SiteKind.GATE);
    }

    SiteProbeBatch(Iterable<Point2q> points, boolean exact, int width, int lanes, SiteKind kind) {
        this.exact = exact;
        this.kind = kind;
        var cells = new HashMap<Long, Cursor>();
        int order = 0;
        for (var point : points) {
            int x = FixedMath.floorBlock(point.xQ8()), z = FixedMath.floorBlock(point.zQ8());
            long cell = FineSampleCache.pack(Math.floorDiv(x, width), Math.floorDiv(z, width));
            var slice = cells.get(cell);
            if (slice == null) {
                if (slices.size() < lanes) slices.add(new Cursor());
                slice = slices.get(cells.size() % lanes);
                cells.put(cell, slice);
            }
            slice.targets.add(new Target(point, x, z, order++));
        }
    }

    List<Cursor> slices() { return slices; }

    void copyInto(Map<Point2q, ColumnSample> output) {
        for (var slice : slices) {
            for (var target : slice.targets) {
                if (target.sample != null) output.put(target.point, target.sample);
            }
        }
    }

    private static final class Target {
        final Point2q point;
        final int x, z, order;
        ColumnSample sample;

        Target(Point2q point, int x, int z, int order) {
            this.point = point;
            this.x = x;
            this.z = z;
            this.order = order;
        }

        long key() { return FineSampleCache.pack(x, z); }
    }

    /** 相邻段可同时调查同座楼。只在推进线程登记在途列，地形游标始终由原通道独占。 */
    static final class Dispatch {
        private final Long2ObjectOpenHashMap<CompletableFuture<Void>> pending = new Long2ObjectOpenHashMap<>();
        private final Executor pump;
        private final ReferenceColumnMemo memo;

        Dispatch(Executor pump, ReferenceColumnMemo memo) {
            this.pump = pump;
            this.memo = memo;
        }

        CompletableFuture<Void> submit(Cursor slice, PlanningRequest<?> request,
                                       Function<Cursor, CompletableFuture<Void>> start) {
            request.active();
            if (slice.reusePrefix(memo)) return CompletableFuture.completedFuture(null);
            int from = slice.index;
            var targets = slice.targets;
            for (int i = from; i < targets.size(); i++) {
                var owner = pending.get(targets.get(i).key());
                if (owner != null && !owner.isDone()) {
                    // 等待前不占列或通道。前批可能提前否决、失败或被取消，只读回已完成的准确列。
                    var retry = owner.handleAsync((ignored, failure) -> submit(slice, request, start), pump);
                    return request.track(retry).thenCompose(Function.identity());
                }
            }
            var task = start.apply(slice);
            for (int i = from; i < targets.size(); i++) pending.put(targets.get(i).key(), task);
            return task.whenCompleteAsync((ignored, failure) -> {
                for (int i = from; i < targets.size(); i++) pending.remove(targets.get(i).key(), task);
            }, pump);
        }
    }

    final class Cursor {
        private final List<Target> targets = new ArrayList<>();
        private NaturalTerrainOracle.ColumnCursor column;
        private int index, sampled;

        int sampled() { return sampled; }
        int reused() { return index - sampled; }

        // 原生列要创建、推进、交付三步。稀疏取证常每通道只有一列，不必占满整批预算。
        int reservation(int limit) { return Math.min(limit, 3 * (targets.size() - index)); }

        private boolean reusePrefix(ReferenceColumnMemo memo) {
            while (index < targets.size()) {
                var target = targets.get(index);
                if (target.order > firstRejected.get()) return true;
                target.sample = memo.surveyed(target.key());
                if (target.sample == null) return false;
                if (!accept(target)) return true;
            }
            return true;
        }

        private boolean accept(Target target) {
            index++;
            // 批采与最终裁决使用同一种楼的水深、河床和支撑要求，避免深水关被拆成单列重试。
            if (ImportedSiteHeightPolicy.usableColumn(target.sample, kind)) return true;
            firstRejected.accumulateAndGet(target.order, Math::min);
            return false;
        }

        boolean advance(NaturalTerrainOracle oracle, int limit, ReferenceColumnMemo memo, FineSampleCache cache) {
            for (int used = 0; used < limit && index < targets.size(); used++) {
                var target = targets.get(index);
                if (column == null) {
                    // 保留排在失格列之前的所有证据，后面的列停止发起新请求。
                    if (target.order > firstRejected.get()) return true;
                    long key = target.key();
                    target.sample = memo.surveyed(key);
                    if (target.sample == null && cache.size() > 0) {
                        target.sample = cache.get(target.x, target.z);
                        // 读盘已有的列登记到会话表，移交获选楼址时不再算作新采。
                        if (target.sample != null) memo.putIfAbsent(key, target.sample);
                    }
                    if (target.sample == null) {
                        column = exact ? oracle.begin(target.x, target.z, SampleKind.REFERENCE)
                                : oracle.beginRoute(target.x, target.z);
                        continue;
                    }
                } else if (!column.done()) {
                    oracle.advance(column, 1);
                    continue;
                } else {
                    target.sample = oracle.finish(column);
                    column = null;
                    memo.rememberSurvey(target.key(), target.sample);
                    sampled++;
                }
                if (!accept(target)) return true;
            }
            return index == targets.size();
        }

        void abandon(NaturalTerrainOracle oracle) {
            if (column != null) {
                oracle.abandon(column);
                column = null;
            }
        }
    }
}
