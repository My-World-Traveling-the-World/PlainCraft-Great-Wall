package local.plaincraft.greatwall.generation;

import java.util.ArrayList;
import java.util.List;
import local.plaincraft.greatwall.component.EndCap;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;

/**
 * 从冻结计划计算长城群系与道路停铺共用的水平走廊。正式树冠避让另查施工列。
 *
 * <p>计算只读取 {@link PlanWindow}，可直接用于规划后的不可变索引。
 * {@code RouteBiomeMaskTest} 逐盒核对原有群系边界。
 *
 * <p>保护盒覆盖完整高度范围，实际查询使用左闭右开的 XZ 矩形
 * {@code [minX, maxXExclusive) x [minZ, maxZExclusive)}。
 */
public final class CorridorBoxes {
    /** 半墙宽 10 格，加植被余量 32 格和栅格取整余量 2 格。 */
    private static final int SEGMENT_MARGIN = 44;
    /** 出口可从带状路段任意位置起步，此基础余量包含植被与栅格余量。 */
    private static final int EXIT_MARGIN_BASE = 34;
    /** 楼址占地外扩的植被余量。 */
    private static final int SITE_MARGIN = 32;
    /** 按调用入口限制整窗或单段保护盒数量。 */
    private static final int MAX_BOXES = 8192;

    private CorridorBoxes() {}

    /**
     * 群系核心域 {@code H} 为全部规划矩形的 XZ 并集。
     * 普通带状路段外扩 {@value #SEGMENT_MARGIN} 格，潜在出口额外纳入旋转端帽包络，
     * 未抑制楼址外扩 {@value #SITE_MARGIN} 格。
     */
    public static List<Bounds> hard(PlanWindow plans, String dimension) {
        return hard(plans, dimension, true);
    }

    static List<Bounds> hardForIndex(PlanWindow plans, String dimension) {
        // 共享索引只存一份走廊；保留逐段容量守卫，避免把合法长走廊按旧的整窗总数拒绝。
        return hard(plans, dimension, false);
    }

    private static List<Bounds> hard(PlanWindow plans, String dimension, boolean limitWholeWindow) {
        var boxes = new ArrayList<Bounds>();
        var cap = EndCap.potentialLocalBounds();
        long tangent = Math.max(Math.abs((long) cap.minX()), Math.abs((long) cap.maxXExclusive()));
        long normal = Math.max(Math.abs((long) cap.minZ()), Math.abs((long) cap.maxZExclusive()));
        int exitMargin = Math.addExact(EXIT_MARGIN_BASE,
                Math.toIntExact((long) StrictMath.ceil(StrictMath.hypot(tangent, normal))));
        for (var plan : plans.plans()) {
            int prior = boxes.size();
            if (!plan.geometry().key().dimension().equals(dimension)) {
                throw new IllegalArgumentException("foreign vegetation plan dimension");
            }
            var stations = plan.stations().stations();
            for (int index = 1; index < stations.size(); index++) {
                var a = stations.get(index - 1).point();
                var b = stations.get(index).point();
                int minX = Math.toIntExact(Math.floorDiv(Math.min(a.xQ8(), b.xQ8()), 256));
                int maxX = Math.toIntExact(Math.floorDiv(Math.max(a.xQ8(), b.xQ8()), 256));
                int minZ = Math.toIntExact(Math.floorDiv(Math.min(a.zQ8(), b.zQ8()), 256));
                int maxZ = Math.toIntExact(Math.floorDiv(Math.max(a.zQ8(), b.zQ8()), 256));
                // 整段矩形包含半墙宽、植被余量和栅格取整余量。
                boxes.add(new Bounds(Math.subtractExact(minX, SEGMENT_MARGIN), Integer.MIN_VALUE,
                        Math.subtractExact(minZ, SEGMENT_MARGIN),
                        Math.addExact(maxX, SEGMENT_MARGIN + 1), Integer.MAX_VALUE,
                        Math.addExact(maxZ, SEGMENT_MARGIN + 1)));
                // 出口起点包含四格退让网格，按端帽旋转外接圆扩展整段包络。
                // 当前端帽 [-30,30)×[-15,15) 的取整半径为 34 格，再叠加基础余量。
                boxes.add(new Bounds(Math.subtractExact(minX, exitMargin), Integer.MIN_VALUE,
                        Math.subtractExact(minZ, exitMargin),
                        Math.addExact(maxX, exitMargin + 1), Integer.MAX_VALUE,
                        Math.addExact(maxZ, exitMargin + 1)));
            }
            for (var site : plan.sites()) {
                if (site.state() == SiteState.SUPPRESSED) continue;
                var b = site.bounds();
                boxes.add(new Bounds(Math.subtractExact(b.minX(), SITE_MARGIN), Integer.MIN_VALUE,
                        Math.subtractExact(b.minZ(), SITE_MARGIN),
                        Math.addExact(b.maxXExclusive(), SITE_MARGIN), Integer.MAX_VALUE,
                        Math.addExact(b.maxZExclusive(), SITE_MARGIN)));
            }
            if (boxes.size() - (limitWholeWindow ? 0 : prior) > MAX_BOXES) {
                throw new WallFailure(FailureCode.CAPACITY, "植被保护盒超出容量");
            }
        }
        return List.copyOf(boxes);
    }

    /** 返回距离最近的首个保护盒索引，使等距情况下的选择稳定。 */
    public static int ordinal(List<Bounds> boxes, int x, int z) {
        long best = Long.MAX_VALUE;
        int bestIndex = -1;
        for (int index = 0; index < boxes.size(); index++) {
            long distance = distance(boxes.get(index), x, z);
            if (distance < best) { best = distance; bestIndex = index; }
        }
        return bestIndex;
    }

    /**
     * 返回 {@code (x, z)} 到全部左闭右开矩形的最小切比雪夫格距。
     * 位于保护域内时距离为零。
     *
     * <p>距离计算使用 {@code long}，负坐标与正坐标沿用相同的边界规则。
     */
    public static long distance(List<Bounds> boxes, int x, int z) {
        long best = Long.MAX_VALUE;
        for (var box : boxes) {
            long distance = distance(box, x, z);
            if (distance < best) best = distance;
        }
        return best;
    }

    public static long distance(Bounds box, int x, int z) {
        long dx = Math.max(Math.max((long) box.minX() - x, 0L), (long) x - (box.maxXExclusive() - 1L));
        long dz = Math.max(Math.max((long) box.minZ() - z, 0L), (long) z - (box.maxZExclusive() - 1L));
        return Math.max(dx, dz);
    }

    /** 将 {@code H} 的每个 XZ 边界向外扩展 {@code margin} 格。 */
    public static List<Bounds> grow(List<Bounds> boxes, int margin) {
        if (margin < 0) throw new IllegalArgumentException("negative growth");
        var grown = new ArrayList<Bounds>(boxes.size());
        for (var box : boxes) {
            grown.add(new Bounds(Math.subtractExact(box.minX(), margin), box.minY(),
                    Math.subtractExact(box.minZ(), margin),
                    Math.addExact(box.maxXExclusive(), margin), box.maxYExclusive(),
                    Math.addExact(box.maxZExclusive(), margin)));
        }
        return List.copyOf(grown);
    }

    /** 判断两个左闭右开的 XZ 矩形是否重叠。 */
    public static boolean intersects(Bounds a, Bounds b) {
        return a.minX() < b.maxXExclusive() && a.maxXExclusive() > b.minX()
                && a.minZ() < b.maxZExclusive() && a.maxZExclusive() > b.minZ();
    }
}
