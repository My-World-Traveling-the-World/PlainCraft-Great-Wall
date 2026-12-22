// 独立冻结 d8364723 的分组与地基算法，只共用不可变值对象。
package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import local.plaincraft.greatwall.planning.WallFoundationPlanner.*;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;

/** 基于完整横截面采样计算墙基地面及各列回填，保留冻结实现作为独立参照。 */
public final class FrozenWallFoundationPlanner {
    private FrozenWallFoundationPlanner() {
    }

    public static List<ColumnFoundation> plan(List<WallFinePlanner.FineColumn> samples) {
        Objects.requireNonNull(samples, "samples");
        // 断面按横向偏移连续发出，由正到负或由负到正的回绕标记下一个断面。
        var grouped = new java.util.TreeMap<Long, List<WallFinePlanner.FineColumn>>();
        for (var sample : samples) {
            if (!sample.hasSectionIdentity()) {
                // 无路线身份的解析夹具按中心坐标分组。
                grouped.computeIfAbsent(Long.MIN_VALUE + sample.centreX(), ignored -> new ArrayList<>()).add(sample);
            } else {
                grouped.computeIfAbsent(sample.globalSQ8(), ignored -> new ArrayList<>()).add(sample);
            }
        }
        var groups = new ArrayList<>(grouped.values());
        var result = new ArrayList<ColumnFoundation>(groups.size());
        for (var columns : groups) {
            WallFinePlanner.FineColumn centre = null;
            for (var sample : columns) {
                if (sample.lateral() == 0) { centre = sample; break; }
            }
            if (centre == null) continue;
            // 墙基取完整断面的最高地面。
            int base = Integer.MIN_VALUE;
            for (var sample : columns) base = Math.max(base, sample.sample().groundTopY());
            if (base == Integer.MIN_VALUE) base = 0;
            // 低于墙基的列回填到自身地表。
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
