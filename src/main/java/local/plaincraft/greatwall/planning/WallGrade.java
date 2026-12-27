package local.plaincraft.greatwall.planning;

import java.util.List;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 分段预排与全窗定稿共用的墙身净高和纵坡。站距、楼口边界和段缝都按真实里程计算。 */
final class WallGrade {
    static final int NORMAL_HEIGHT = 20;
    // 实物墙从马道下第十五层开始，平地额外五层是填基，横坡较高的一侧可先收掉填基。
    static final int BODY_HEIGHT = 15;
    private static final int SHOULDER = 2;

    private WallGrade() {}

    static int center(ColumnSample column) {
        return Math.max(column.groundTopY() + (column.waterTopY().isPresent() ? BODY_HEIGHT : NORMAL_HEIGHT),
                column.waterTopY().orElse(Integer.MIN_VALUE));
    }

    /** 原地求解。楼体和两侧直墙不分配坡长，接引曲线被压短时同时限制实际水平距离。 */
    static void solve(List<Station> stations, List<SiteRecord> sites, int[] targets) {
        var limits = new int[stations.size()];
        for (int i = 1; i < limits.length; i++) {
            var a = stations.get(i - 1);
            var b = stations.get(i);
            long arc = b.globalSQ8() - a.globalSQ8();
            long chord = FixedMath.hypotQ8(b.point().xQ8() - a.point().xQ8(), b.point().zQ8() - a.point().zQ8());
            // 曲线按格重采时允许累计的定点舍入差，里程本身不足两格的短边始终保持同高。
            limits[i] = Math.toIntExact(Math.min(arc, chord + 8) / (2 * 256));
            for (var site : sites) if (site.state() == SiteState.PLANNED
                    && ImportedSiteGeometry.levelAt(site, a.globalSQ8())
                    && ImportedSiteGeometry.levelAt(site, b.globalSQ8())) {
                limits[i] = 0;
                break;
            }
        }
        // 两条最低上包络均满足山地上限，逐点取低仍满足该上限。普通四格缓坡最多多垫两层，
        // 再高就沿山地两格一级的包络提前接坡，避免山头把数百格之外的平地一起顶高。
        int[] gentle = targets.clone();
        raise(gentle, limits, 2);
        raise(targets, limits, 1);
        for (int i = 0; i < targets.length; i++) targets[i] = Math.min(gentle[i], targets[i] + SHOULDER);
    }

    private static void raise(int[] heights, int[] limits, int divisor) {
        for (int i = 1; i < heights.length; i++)
            heights[i] = Math.max(heights[i], heights[i - 1] - limits[i] / divisor);
        for (int i = heights.length - 2; i >= 0; i--)
            heights[i] = Math.max(heights[i], heights[i + 1] - limits[i + 1] / divisor);
    }
}
