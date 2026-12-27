package local.plaincraft.greatwall.terrain;

import java.util.ArrayList;
import java.util.List;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 宽海仍保留中央断口。海滩群系可伸到水下，按同一水段的实测岸线计算两端入水距离。 */
public final class SeaShore {
    private static final long REACH = 12L * 256;

    private SeaShore() {}

    public static boolean measuredOcean(WaterEvidence water) {
        // 水文预算耗尽也会产生 WIDE，但缺测宽度的断点没有向水里延长的依据。
        return water.classification() == WaterClass.WIDE && water.channelWidthQ8() > 0
                && water.crossing().toQ8() - water.crossing().fromQ8() > 2 * REACH;
    }

    public static ArcInterval gap(WaterEvidence ocean, List<WaterEvidence> waters) {
        long left = ocean.crossing().fromQ8(), right = ocean.crossing().toQ8();
        if (!measuredOcean(ocean)) return ocean.crossing();
        for (var water : waters) {
            if (water.classification() != WaterClass.NARROW || !water.banks().isEmpty()
                    || !water.inputHash().equals(ocean.inputHash())) continue;
            var shore = water.crossing();
            // 相邻的湖河不并入海段；这里只折算海洋群系边界外的短浅滩。
            if (shore.toQ8() - shore.fromQ8() > 32L * 256) continue;
            if (shore.toQ8() == ocean.crossing().fromQ8()) left = shore.fromQ8();
            if (shore.fromQ8() == ocean.crossing().toQ8()) right = shore.toQ8();
        }
        return new ArcInterval(left + REACH, right - REACH);
    }

    /** 最后一段入海墙与岸线同高；断口内没有马道，不要求两岸同高。 */
    public static List<ArcInterval> levelArms(SegmentGeometry geometry, long base) {
        var arms = new ArrayList<ArcInterval>();
        for (var ocean : geometry.water()) if (measuredOcean(ocean)) {
            var gap = gap(ocean, geometry.water());
            long left = base + gap.fromQ8(), right = base + gap.toQ8();
            arms.add(new ArcInterval(left - REACH, left));
            arms.add(new ArcInterval(right, right + REACH));
        }
        return arms;
    }
}
