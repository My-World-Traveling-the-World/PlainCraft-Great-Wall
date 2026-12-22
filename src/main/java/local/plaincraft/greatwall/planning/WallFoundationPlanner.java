package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * 根据完整横截面采样决定墙基高度和各侧列填方范围。
 * 每站取截面最高地表为基准，较低列记录补齐到基准的填方，栅格化阶段消费该结果。
 */
public final class WallFoundationPlanner {
    private WallFoundationPlanner() {
    }

    /** 一站中心列的墙基高度及各侧列填方。 */
    public record ColumnFoundation(long globalSQ8, int centreX, int centreZ, int baseY,
            List<FillColumn> fills) {
        public ColumnFoundation(int centreX, int centreZ, int baseY, List<FillColumn> fills) {
            this(Long.MIN_VALUE, centreX, centreZ, baseY, fills);
        }
        public ColumnFoundation {
            fills = List.copyOf(fills);
        }
    }

    /**
     * 记录侧向偏移 lateral 处从自然地表补齐到墙基的列。
     * surfaceY 为实心地表的上一格，实际填充区间为 [surfaceY - 1, baseY)，包含压实后的自然表层。
     */
    public record FillColumn(int lateral, int surfaceY, int x, int z, int baseY) {
        public FillColumn {
            if (lateral < -WallFinePlanner.LATERAL || lateral > WallFinePlanner.LATERAL)
                throw new IllegalArgumentException("lateral out of wall width");
        }
    }

    public static List<ColumnFoundation> plan(List<WallFinePlanner.FineColumn> samples) {
        Objects.requireNonNull(samples, "samples");
        // 只改变分组查找方式；组顺序、站内次序和最高点地基规则由独立旧实现对拍。
        var groups = FoundationGroups.ordered(samples);
        var result = new ArrayList<ColumnFoundation>(groups.size());
        for (var columns : groups) {
            WallFinePlanner.FineColumn centre = null;
            for (var sample : columns) {
                if (sample.lateral() == 0) { centre = sample; break; }
            }
            if (centre == null) continue;
            // 地基仍取完整横截面最高点，左右两翼都参与，不能只看中心高度。
            int base = Integer.MIN_VALUE;
            for (var sample : columns) base = Math.max(base, sample.sample().groundTopY());
            if (base == Integer.MIN_VALUE) base = 0;
            // 每个低于基准的列保留原填充深度，此处不增加地形读取或改变门洞处理。
            var fills = new ArrayList<FillColumn>();
            for (var sample : columns) {
                int surface = sample.sample().groundTopY();
                if (surface < base) fills.add(new FillColumn(sample.lateral(), surface, sample.x(), sample.z(), base));
            }
            fills.sort(Comparator.comparingInt(FillColumn::lateral));
            result.add(new ColumnFoundation(centre.globalSQ8(), centre.x(), centre.z(), base, fills));
        }
        return List.copyOf(result);
    }

}
