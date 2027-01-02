/* 文件职责：按路线切片或实物模板占地安排地形精采，汇总供施工编译使用的地面、水面和河床列。 */
package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;
import local.plaincraft.greatwall.terrain.FineSampleCache;

/** 每个游标分步推进一个切片。切片之间可共享坐标认领和实测结果，截面填充值只在本轮汇总时使用。 */
public final class WallFinePlanner {
    private WallFinePlanner() {
    }

    /** 宽截面的横向半宽，覆盖旋转后关城、门楼等构件的轴对齐包围盒及边缘余量。 */
    public static final int LATERAL = 52;

    /** 普通墙段的横向半宽，需要扩宽的路线点由站点排布指定。 */
    public static final int BASE_LATERAL = 16;

    /** 沿路线两端切线向外补采的长度，为端部构件和落地出口留出地形余量。 */
    public static final int APRON_BLOCKS = 64;

    /** 横向偏移以中线为零，正负区分两侧。含截面身份的列还记录全局弧长和参考坐标。 */
    public record FineColumn(int x, int z, int lateral, ColumnSample sample,
                             long globalSQ8, int centreX, int centreZ) {
        public FineColumn(int x, int z, int lateral, ColumnSample sample) {
            this(x, z, lateral, sample, Long.MIN_VALUE, x, z);
        }
        public FineColumn {
            Objects.requireNonNull(sample, "sample");
            if (lateral < -LATERAL || lateral > LATERAL) throw new IllegalArgumentException("lateral out of wall width");
        }
        public boolean hasSectionIdentity() { return globalSQ8 != Long.MIN_VALUE; }
    }

    public static Cursor begin(RoutePath route, NaturalTerrainOracle oracle) {
        return begin(route, oracle, 0, route.points().size());
    }

    /** 每个切片处理左闭右开的路线点范围，首尾切片另负责端部延伸。 */
    public static Cursor begin(RoutePath route, NaturalTerrainOracle oracle, int fromIndex, int toIndex) {
        return begin(route, oracle, fromIndex, toIndex, FineSampleCache.none());
    }

    /** 可复用已缓存的地形列，命中时省去本次地形探测。 */
    public static Cursor begin(RoutePath route, NaturalTerrainOracle oracle, int fromIndex, int toIndex,
                               FineSampleCache cache) {
        return begin(route, oracle, fromIndex, toIndex, cache, null);
    }

    /** wideAt 按路线点指定宽截面，未提供时全部采用宽截面。 */
    public static Cursor begin(RoutePath route, NaturalTerrainOracle oracle, int fromIndex, int toIndex,
                               FineSampleCache cache, java.util.function.IntPredicate wideAt) {
        return begin(route, oracle, fromIndex, toIndex, cache, wideAt, null);
    }

    /** 切片间共享实测列，侧翼填充值则按各自截面的相邻列决定。 */
    public static Cursor begin(RoutePath route, NaturalTerrainOracle oracle, int fromIndex, int toIndex,
                               FineSampleCache cache, java.util.function.IntPredicate wideAt,
                               java.util.Map<Long, ColumnSample> walks) {
        return begin(route, oracle, fromIndex, toIndex, cache, wideAt, walks, null);
    }

    /** 按世界坐标分配列的归属，未指定前序水况的非起点切片继承遇水加密状态。 */
    public static Cursor begin(RoutePath route, NaturalTerrainOracle oracle, int fromIndex, int toIndex,
                               FineSampleCache cache, java.util.function.IntPredicate wideAt,
                               java.util.Map<Long, ColumnSample> walks, java.util.Set<Long> claims) {
        return begin(route, oracle, fromIndex, toIndex, cache, wideAt, walks, claims, fromIndex > 0, 0L);
    }

    /** 生产入口传入路线的全局弧长起点，便于跨段合并截面。 */
    public static Cursor begin(RoutePath route, NaturalTerrainOracle oracle, int fromIndex, int toIndex,
                               FineSampleCache cache, java.util.function.IntPredicate wideAt,
                               java.util.Map<Long, ColumnSample> walks, java.util.Set<Long> claims,
                               boolean carryWater, long globalBaseQ8) {
        Objects.requireNonNull(route, "route");
        Objects.requireNonNull(oracle, "oracle");
        Objects.requireNonNull(cache, "cache");
        return new Cursor(route, oracle, fromIndex, toIndex, cache, wideAt, walks, claims, carryWater,
                globalBaseQ8, 1, FineSamplePlan.Rules.CROSS_SECTION);
    }

    /** 显式指定切片起始水况，弧长从本段零点起算。 */
    public static Cursor begin(RoutePath route, NaturalTerrainOracle oracle, int fromIndex, int toIndex,
                               FineSampleCache cache, java.util.function.IntPredicate wideAt,
                               java.util.Map<Long, ColumnSample> walks, java.util.Set<Long> claims,
                               boolean carryWater) {
        return begin(route, oracle, fromIndex, toIndex, cache, wideAt, walks, claims, carryWater, 0L);
    }

    /** 仅在启用持久缓存时收集本轮新探测的列，缓存命中和侧翼填充不重复写盘。 */
    public static List<FineColumn> probed(Cursor c) {
        return List.copyOf(c.probed);
    }

    /** 按世界坐标合并前的输出列数，供统计相邻截面的重叠量。 */
    public static int emittedRaw(Cursor c) {
        return c.rawEmissions;
    }

    /** 过滤空截面和重复截面后，实际建立采样计划的截面数。 */
    public static long sections(Cursor c) {
        return c.sections;
    }

    /** 按去重后的待测列数统计超过普通截面宽度的截面。 */
    public static long wideSections(Cursor c) {
        return c.wideSections;
    }

    /** 按实际发起的地形探测计数，独立于缓存是否启用。 */
    public static long probedColumns(Cursor c) {
        return c.probedColumns;
    }

    /** 每次只推进给定数量的原语，后续调用必须回到同一工作线程。 */
    public static WorkState advance(Cursor c, int primitiveLimit) {
        if (primitiveLimit < 1 || primitiveLimit > 4096) throw new IllegalArgumentException("primitive limit 1..4096");
        c.claimOwner();
        for (int op = 0; op < primitiveLimit && !c.done(); op++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new WallFailure(FailureCode.CLOSED, "fine sample interrupted");
            }
            step(c);
        }
        return c.done() ? WorkState.DONE : WorkState.MORE;
    }

    public static List<FineColumn> finish(Cursor c) {
        if (!c.done()) throw new IllegalStateException("fine planner incomplete");
        return List.copyOf(c.results);
    }

    /** 失败切片的输出不会发布，归还其列认领供重试重新补齐。 */
    public static void abandon(Cursor c) {
        if (c == null) return;
        try {
            if (c.column != null) {
                c.oracle.abandon(c.column);
                c.column = null;
            }
        } finally {
            if (c.walks instanceof ReferenceColumnMemo memo) {
                for (var column : c.probed) {
                    memo.abandonMeasurement(key(column.x(), column.z()), column.sample());
                }
                c.probed.clear();
            }
            if (c.claims != null) c.claims.removeAll(c.ownedClaims);
            c.ownedClaims.clear();
        }
    }

    /** 以段号和切片边界确定合并顺序，异步回调到达顺序不参与排序。 */
    public static long sampleOrder(RoutePath route, int fromIndex, int toIndex) {
        return (((long) route.key().index()) << 40) ^ (((long) fromIndex) << 20) ^ (toIndex & 0xfffffL);
    }

    private static void step(Cursor c) {
        if (c.index >= c.end) {
            c.completed = true;
            return;
        }
        if (c.pending == null) {
            if (c.gridStep > 1 && Math.floorMod(c.index, c.gridStep) != 0) {
                // 跳过网格外的路线点，水况仍取最近一次实际处理的截面。
                c.index++;
                return;
            }
            c.pending = c.section();
            if (c.pending.isEmpty()) { c.pending = null; c.index++; return; }
            if (c.claims != null) {
                // 相邻截面和切片可能落在同一世界列，首次认领的游标负责输出。
                java.util.ArrayList<Target> claimed = new java.util.ArrayList<>(c.pending.size());
                for (var target : c.pending) {
                    long columnKey = key(target.x(), target.z());
                    if (c.claims.add(columnKey)) {
                        c.ownedClaims.add(columnKey);
                        claimed.add(target);
                    }
                }
                c.pending = claimed;
                if (c.pending.isEmpty()) {
                    c.pending = null;
                    c.index++;
                    return;
                }
            }
            if (redundant(c)) {
                // 已有结果覆盖整个截面，跳过时保留上次实际探测的水况。
                c.pending = null;
                c.index++;
                return;
            }
            // 认领后两侧剩余列数可能不同，按横向偏移最小值定位必须实测的核心带。
            int centreSlot = 0;
            int nearest = Integer.MAX_VALUE;
            for (int slot = 0; slot < c.pending.size(); slot++) {
                int lateral = Math.abs(c.pending.get(slot).lateral());
                if (lateral < nearest) { nearest = lateral; centreSlot = slot; }
            }
            c.plan = new FineSamplePlan(c.pending.size(), c.rules, c.waterCarry, centreSlot);
            c.slot = -1;
            c.emit = 0;
            c.sections++;
            if (c.pending.size() > 2 * BASE_LATERAL + 1) c.wideSections++;
        }
        if (c.column != null) {
            if (!c.column.done()) {
                c.oracle.advance(c.column, 1);
                return;
            }
            var sample = c.oracle.finish(c.column);
            c.column = null;
            recordMeasured(c, sample);
            return;
        }
        int next = c.plan.nextSlot();
        if (next >= 0) {
            c.slot = next;
            var target = c.pending.get(next);
            // 先查会话内实测结果，再查磁盘缓存，避免把会话命中计为磁盘未命中。
            long packed = key(target.x(), target.z());
            var cached = c.walks == null ? null : c.walks.get(packed);
            if (cached == null) cached = c.cache.get(target.x(), target.z());
            if (cached != null) {
                c.plan.record(next, cached);
                return;
            }
            // 选线与楼址调查只暂存候选列。首次进入正式截面时仍要登记写盘，不能当作已提交。
            if (c.walks instanceof ReferenceColumnMemo memo) {
                var surveyed = memo.surveyed(packed);
                if (surveyed != null) {
                    recordMeasured(c, surveyed);
                    return;
                }
            }
            if (c.footprint != null && c.oracle.cellWidth() == 4) {
                long mask = ((ImportedSamplePath) c.route).mask8x8(target.x(), target.z());
                c.column = c.oracle.beginFine(target.x(), target.z(), mask);
            } else {
                c.column = c.oracle.begin(target.x(), target.z(), SampleKind.REFERENCE);
            }
            c.probedColumns++;
            return;
        }
        // 实测和加密完成后按槽位顺序逐列输出，再把水况交给下一个截面。
        if (c.emit >= c.pending.size()) {
            c.waterCarry = c.plan.escalated();
            c.pending = null;
            c.plan = null;
            c.index++;
            return;
        }
        int slot = c.emit++;
        c.rawEmissions++;
        var target = c.pending.get(slot);
        var column = target.resolve(c.plan.column(slot));
        long columnKey = key(target.x(), target.z());
        Integer previous = c.emitted.get(columnKey);
        if (previous == null) {
            c.emitted.put(columnKey, c.results.size());
            c.results.add(column);
        } else {
            // 与最终高度索引使用同一优先规则，就地替换胜出的列，同序时保留先到者。
            var existing = c.results.get(previous);
            if (FineHeightIndex.prefers(column, existing)) c.results.set(previous, column);
        }
        c.sampled.add(columnKey);
    }

    private static void recordMeasured(Cursor c, ColumnSample sample) {
        c.plan.record(c.slot, sample);
        var walked = c.pending.get(c.slot);
        if (c.walks != null && sample.quality() == Quality.REFERENCE && !sample.upperCensored()) {
            if (c.walks.putIfAbsent(key(walked.x(), walked.z()), sample) != null) return;
        }
        if (c.cache.persistent()) c.probed.add(walked.resolve(sample));
    }

    /** 普通截面可复用共享实测结果。实物占地仍需为本次施工索引输出命中的列。 */
    private static boolean redundant(Cursor c) {
        boolean shared = c.walks != null && !c.walks.isEmpty();
        if (c.sampled.isEmpty() && !shared) return false;
        for (var target : c.pending) {
            long columnKey = key(target.x(), target.z());
            if (c.sampled.contains(columnKey)) continue;
            // 本轮已经认领的列仍须输出，会话完成值只证明地形，不代表已进入本轮汇总索引。
            if (c.claims == null && c.footprint == null && shared && c.walks.containsKey(columnKey)) continue;
            return false;
        }
        return true;
    }

    /** 坐标键与最终高度索引一致，高位存 X，低位存 Z。 */
    private static long key(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    /** 尚未取得地形值的目标列，保留其所属截面的身份。 */
    record Target(int x, int z, int lateral, long globalSQ8, int centreX, int centreZ) {
        Target(int x, int z, int lateral) { this(x, z, lateral, Long.MIN_VALUE, x, z); }
        FineColumn resolve(ColumnSample sample) {
            return new FineColumn(x, z, lateral, sample, globalSQ8, centreX, centreZ);
        }
    }

    /** 以路线弦方向为切线，沿法线展开横截面，并合并落在同一方块的目标。 */
    static List<Target> crossSection(List<Point2q> points, int index, int cx, int cz) {
        return crossSection(points, index, cx, cz, LATERAL, 1);
    }

    static List<Target> crossSection(List<Point2q> points, int index, int cx, int cz, int halfWidth) {
        return crossSection(points, index, cx, cz, halfWidth, 1);
    }

    /** 横向网格仅保留偏移为步长整数倍的列。路线尾点取前一条弦的方向。 */
    static List<Target> crossSection(List<Point2q> points, int index, int cx, int cz, int halfWidth,
                                     int gridStep) {
        long dx, dz;
        if (index + 1 < points.size()) {
            var next = points.get(index + 1);
            dx = next.xQ8() - points.get(index).xQ8();
            dz = next.zQ8() - points.get(index).zQ8();
        } else {
            var prev = points.get(index - 1);
            dx = points.get(index).xQ8() - prev.xQ8();
            dz = points.get(index).zQ8() - prev.zQ8();
        }
        double length = StrictMath.hypot(dx, dz);
        if (length < 1.0) {
            // 零长度线段没有可用法线，只采中心列。
            return List.of(new Target(cx, cz, 0));
        }
        return crossSection(dx / length, dz / length, cx, cz, halfWidth, gridStep);
    }

    private static List<Target> crossSection(double ux, double uz, int cx, int cz) {
        return crossSection(ux, uz, cx, cz, LATERAL, 1);
    }

    private static List<Target> crossSection(double ux, double uz, int cx, int cz, int halfWidth) {
        return crossSection(ux, uz, cx, cz, halfWidth, 1);
    }

    private static List<Target> crossSection(double ux, double uz, int cx, int cz, int halfWidth,
                                             int gridStep) {
        return crossSection(ux, uz, cx, cz, halfWidth, gridStep, Long.MIN_VALUE);
    }

    /** 法线由单位切线旋转得到，向下取整后按世界坐标去重。 */
    private static List<Target> crossSection(double ux, double uz, int cx, int cz, int halfWidth,
                                              int gridStep, long globalS) {
        var result = new ArrayList<Target>();
        var seen = new java.util.HashSet<Long>();
        double nx = -uz, nz = ux;
        for (int lateral = -halfWidth; lateral <= halfWidth; lateral++) {
            if (gridStep > 1 && Math.floorMod(lateral, gridStep) != 0) continue;
            int x = (int) Math.floor(cx + nx * lateral), z = (int) Math.floor(cz + nz * lateral);
            long key = ((long) x << 32) ^ (z & 0xffffffffL);
            if (seen.add(key)) result.add(new Target(x, z, lateral, globalS, cx, cz));
        }
        return result;
    }

    private static List<Target> crossSectionIdentity(double ux, double uz, int cx, int cz, int halfWidth,
                                                      int gridStep, long globalS) {
        var result = new ArrayList<Target>();
        var seen = new java.util.HashSet<Long>();
        double nx = -uz, nz = ux;
        for (int lateral = -halfWidth; lateral <= halfWidth; lateral++) {
            if (gridStep > 1 && Math.floorMod(lateral, gridStep) != 0) continue;
            int x = (int) Math.floor(cx + nx * lateral), z = (int) Math.floor(cz + nz * lateral);
            long key = ((long) x << 32) ^ (z & 0xffffffffL);
            if (seen.add(key)) result.add(new Target(x, z, lateral, globalS, cx, cz));
        }
        return result;
    }

    /** 沿端点切线延伸采样，沿用端点的法线和宽截面。 */
    private static List<Target> apron(List<Point2q> points, int endIndex, int alongBlocks, boolean forward,
                                      int gridStep) {
        var end = points.get(endIndex);
        var other = points.get(forward ? Math.max(0, endIndex - 1) : Math.min(points.size() - 1, endIndex + 1));
        // 两端的切线都指向路线前进方向，外扩方向由正负号区分。
        long dx = forward ? end.xQ8() - other.xQ8() : other.xQ8() - end.xQ8();
        long dz = forward ? end.zQ8() - other.zQ8() : other.zQ8() - end.zQ8();
        int cx = FixedMath.floorBlock(end.xQ8());
        int cz = FixedMath.floorBlock(end.zQ8());
        double length = StrictMath.hypot(dx, dz);
        if (length < 1.0) return List.of(new Target(cx, cz, 0));
        double ux = dx / length, uz = dz / length;
        double sign = forward ? 1.0 : -1.0;
        int x = (int) Math.floor(end.xQ8() / 256.0 + sign * ux * alongBlocks);
        int z = (int) Math.floor(end.zQ8() / 256.0 + sign * uz * alongBlocks);
        return crossSection(ux, uz, x, z, LATERAL, gridStep);
    }

    /** 切片的采样状态。每次推进可停在单列探测或截面输出之间。 */
    public static final class Cursor {
        private final RoutePath route;
        private final long globalBaseQ8;
        private final NaturalTerrainOracle oracle;
        /** 切片原始范围，端部延伸量另计。 */
        private final int fromIndex, toIndex;
        /** 含延伸段的结束下标，起点向外延伸时使用负下标。 */
        private final int end;
        private final int apronBefore, apronAfter;
        private Thread owner;
        private final List<FineColumn> results = new ArrayList<>();
        /** 本次需交给持久缓存的新实测列。 */
        private final List<FineColumn> probed = new ArrayList<>();
        /** 已输出的世界坐标，用于判断整个截面是否可跳过。 */
        private final java.util.HashSet<Long> sampled = new java.util.HashSet<>();
        /** 每个世界坐标在结果表中的下标，同一列只保留当前优先级最高的结果。 */
        private final java.util.HashMap<Long, Integer> emitted = new java.util.HashMap<>();
        /** 沿线和横向的网格步长，先于截面内部的侧翼抽样生效。 */
        private final int gridStep;
        /** 同一会话内可复用的地形样本。 */
        private final java.util.Map<Long, ColumnSample> walks;
        /** 跨切片认领的坐标，未提供时各游标自行去重。 */
        private final java.util.Set<Long> claims;
        /** 只释放本切片取得的认领，其他并行切片的列归属保持有效。 */
        private final java.util.Set<Long> ownedClaims = new java.util.HashSet<>();
        private final FineSampleCache cache;
        private final java.util.function.IntPredicate wideAt;
        /** 构造时确定采样规则，整个切片沿用同一份参数。 */
        private final FineSamplePlan.Rules rules;
        private final ImportedSamplingFootprint footprint;
        private FineSamplePlan plan;
        /** 输出顺序与实际探测顺序不同，各自保存当前槽位。 */
        private int emit;
        private int rawEmissions;
        private long sections, wideSections, probedColumns;
        /** 上一个已处理截面是否因水况转为全采。 */
        private boolean waterCarry;
        private int index;
        private List<Target> pending;
        private int slot;
        private NaturalTerrainOracle.ColumnCursor column;
        private boolean completed;

        Cursor(RoutePath route, NaturalTerrainOracle oracle, int fromIndex, int toIndex,
               FineSampleCache cache, java.util.function.IntPredicate wideAt,
               java.util.Map<Long, ColumnSample> walks, java.util.Set<Long> claims,
               boolean carryWater, long globalBaseQ8, int gridStep, FineSamplePlan.Rules rules) {
            this.route = route;
            this.globalBaseQ8 = globalBaseQ8;
            this.oracle = oracle;
            this.cache = cache;
            this.wideAt = wideAt;
            this.walks = walks;
            this.claims = claims;
            this.waterCarry = carryWater;
            this.footprint = route instanceof ImportedSamplePath imported ? imported.footprint() : null;
            // 施工占地每列都要有真实证据，避免陡坡、门洞或水下地基取到邻列替身。
            this.gridStep = footprint == null ? gridStep : 1;
            this.rules = footprint == null ? rules : FineSamplePlan.Rules.full();
            this.fromIndex = Math.max(0, fromIndex);
            this.toIndex = Math.min(route.points().size(), Math.max(this.fromIndex, toIndex));
            // 只有含路线端点的切片需要延伸。实物占地已覆盖端楼，缺少占地表时为澄海楼预留 112 格。
            int apron = footprint != null ? 0 : route instanceof ImportedSamplePath ? 112 : APRON_BLOCKS;
            this.apronBefore = this.fromIndex == 0 ? apron : 0;
            this.apronAfter = this.toIndex == route.points().size() ? apron : 0;
            // 内部切片从自己的首个路线点开始，省去重复构造和认领前缀截面的开销。
            this.index = this.fromIndex - this.apronBefore;
            this.end = this.toIndex + this.apronAfter;
        }

        /** 实物路线按占地表取列，其余路线按中线截面和两端延伸段取列。 */
        private List<Target> section() {
            var points = route.points();
            if (footprint != null) return footprint.section((ImportedSamplePath) route, index,
                    globalBaseQ8 + route.localSQ8().get(index));
            if (index < 0) return identify(apron(points, 0, -index, false, gridStep),
                    globalBaseQ8 + index * 256L, 0, 0);
            if (index >= points.size()) return identify(
                    apron(points, points.size() - 1, index - (points.size() - 1), true, gridStep),
                    globalBaseQ8 + route.localSQ8().getLast()
                            + (index - points.size() + 1L) * 256L, points.size() - 1,
                    index - points.size() + 1);
            var centre = points.get(index);
            return identify(crossSection(points, index, FixedMath.floorBlock(centre.xQ8()),
                    FixedMath.floorBlock(centre.zQ8()), halfWidth(), gridStep),
                    globalBaseQ8 + route.localSQ8().get(index), index, 0);
        }

        private List<Target> identify(List<Target> source, long globalS, int centreIndex, int along) {
            var anchor = source.get(Math.min(centreIndex, source.size() - 1));
            int cx = anchor.x(), cz = anchor.z();
            if (along != 0) {
                long[] tangent;
                if (source.size() > 1) {
                    int a = Math.min(centreIndex, source.size() - 2);
                    int b = Math.min(centreIndex + 1, source.size() - 1);
                    tangent = new long[]{source.get(b).x() - source.get(a).x(),
                            source.get(b).z() - source.get(a).z()};
                } else {
                    tangent = new long[]{1, 0};
                }
                double length = StrictMath.hypot(tangent[0], tangent[1]);
                if (length > 0) {
                    cx = (int) Math.floor(cx + tangent[0] * along / length);
                    cz = (int) Math.floor(cz + tangent[1] * along / length);
                }
            }
            final int centreX = cx, centreZ = cz;
            return source.stream().map(t -> new Target(t.x(), t.z(), t.lateral(), globalS, centreX, centreZ)).toList();
        }

        private static List<Target> identify(List<Target> source, long globalS) {
            return source.stream().map(t -> new Target(t.x(), t.z(), t.lateral(), globalS,
                    t.centreX(), t.centreZ())).toList();
        }

        /** 普通路线按站点排布切换截面宽度，两端延伸段始终取宽截面。 */
        private int halfWidth() {
            if (wideAt == null) return LATERAL;
            return wideAt.test(index) ? LATERAL : BASE_LATERAL;
        }

        private void claimOwner() {
            if (owner == null) owner = Thread.currentThread();
            else if (owner != Thread.currentThread()) throw new IllegalStateException("fine cursor has a different owner");
        }

        public boolean done() { return completed; }
        public int sampledColumns() { return results.size(); }
    }
}
