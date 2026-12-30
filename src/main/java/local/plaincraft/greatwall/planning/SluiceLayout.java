package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 水关按实际水道排布。相邻段都用同一组全局里程，避免把一条河按群系和段缝切成数座楼。 */
final class SluiceLayout {
    private static final long MIN_CHANNEL = 12L * 256;
    private static final long SPACING = 384L * 256;
    // 水关两侧各有 41 格楼体、24 格直墙及 64 格过渡，双关之间再留 14 格普通墙。
    private static final long MIN_SPACING = 272L * 256;

    private SluiceLayout() {}

    /** 算法 20 及更早的地标配方按各段独立排楼，续建须沿用原编号。 */
    static List<Long> legacyPositions(List<SegmentGeometry> segments, Map<Long, PrefixSummary> prefixes,
                                      long terminal) {
        var positions = new ArrayList<Long>();
        for (var segment : segments) {
            long start = prefixes.get(segment.key().index()).lengthBeforeQ8();
            long end = Math.min(start + segment.localSQ8().getLast(), terminal);
            for (var w : segment.water()) {
                if (!SiteScheduler.crossable(w)) continue;
                long left = Math.max(start, start + w.crossing().fromQ8());
                long right = Math.min(end, start + w.crossing().toQ8());
                long span = right - left;
                if (span < MIN_CHANNEL) continue;
                int count = Math.max(1, Math.toIntExact((span + 480L * 256) / (960L * 256)));
                for (int i = 0; i < count; i++) positions.add(left + (2L * i + 1) * span / (2 * count));
            }
        }
        return positions;
    }

    static Map<Long, ArcInterval> positions(List<SegmentGeometry> segments, Map<Long, PrefixSummary> prefixes,
                                            long terminal) {
        var runs = new ArrayList<ArcInterval>();
        for (var segment : segments.stream().sorted(Comparator.comparingLong(g -> g.key().index())).toList()) {
            long start = prefixes.get(segment.key().index()).lengthBeforeQ8();
            long end = Math.min(start + segment.localSQ8().getLast(), terminal);
            var local = new ArrayList<ArcInterval>();
            for (var w : segment.water()) {
                if (w.classification() != WaterClass.NARROW || !SiteScheduler.crossable(w)) continue;
                long a = Math.max(start, start + w.crossing().fromQ8());
                long b = Math.min(end, start + w.crossing().toQ8());
                if (a < b) local.add(new ArcInterval(a, b));
            }
            local.sort(Comparator.comparingLong(ArcInterval::fromQ8));
            for (var piece : local) {
                if (!runs.isEmpty() && runs.getLast().toQ8() >= piece.fromQ8()) {
                    var previous = runs.removeLast();
                    piece = new ArcInterval(previous.fromQ8(), Math.max(previous.toQ8(), piece.toQ8()));
                }
                runs.add(piece);
            }
        }
        var positions = new HashMap<Long, ArcInterval>();
        for (var run : runs) {
            long span = run.toQ8() - run.fromQ8();
            if (span < MIN_CHANNEL) continue;
            if (span >= 2 * SPACING + MIN_SPACING) {
                // 大湖可能跨出相邻段取证窗。以全局里程排长列，窗口平移也不能重排湖心。
                long first = Math.ceilDiv(run.fromQ8() + MIN_SPACING / 2, SPACING) * SPACING;
                for (long s = first; s <= run.toQ8() - MIN_SPACING / 2; s += SPACING)
                    positions.put(s, run);
            } else {
                long center = run.fromQ8() + span / 2;
                if (span < SPACING) positions.put(center, run);
                else {
                    long half = Math.max(MIN_SPACING / 2, span / 4);
                    positions.put(center - half, run);
                    positions.put(center + half, run);
                }
            }
        }
        return positions;
    }
}
