package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;

/** 一批只含同一候选的缺列。各分片独占自己的结果槽，全部归还后才交给楼址游标。 */
final class SiteProbeBatch {
    private final boolean exact;
    private final List<Cursor> slices = new ArrayList<>();
    private final AtomicInteger firstRejected = new AtomicInteger(Integer.MAX_VALUE);

    SiteProbeBatch(Iterable<Point2q> points, boolean exact, int width, int lanes) {
        this.exact = exact;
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
    }

    final class Cursor {
        private final List<Target> targets = new ArrayList<>();
        private NaturalTerrainOracle.ColumnCursor column;
        private int index, sampled;

        int sampled() { return sampled; }
        int reused() { return index - sampled; }

        boolean advance(NaturalTerrainOracle oracle, int limit, ReferenceColumnMemo memo, FineSampleCache cache) {
            for (int used = 0; used < limit && index < targets.size(); used++) {
                var target = targets.get(index);
                if (column == null) {
                    // 保留排在失格列之前的所有证据，后面的列停止发起新请求。
                    if (target.order > firstRejected.get()) return true;
                    long key = FineSampleCache.pack(target.x, target.z);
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
                    memo.rememberSurvey(FineSampleCache.pack(target.x, target.z), target.sample);
                    sampled++;
                }
                index++;
                if (!ImportedSiteHeightPolicy.usableColumn(target.sample)) {
                    firstRejected.accumulateAndGet(target.order, Math::min);
                    return true;
                }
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
