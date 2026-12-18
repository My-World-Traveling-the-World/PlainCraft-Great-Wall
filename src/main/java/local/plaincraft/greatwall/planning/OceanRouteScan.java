package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.List;
import local.plaincraft.greatwall.terrain.WaterBiome;

/** 按群系路径定位候选海段。施工所用的实际水面由水文采样确认。 */
public final class OceanRouteScan {
    // 海段长度按首尾海洋点之间的站点数计算，包含中途的小岛。
    public static final int MIN_RUN_POINTS = 8;
    public static final int MAX_ISLAND_GAP_POINTS = 4;
    // 按群系判定终点时使用的弧长阈值，单位为格。
    public static final int TERMINATE_WIDTH_BLOCKS = 50;

    private OceanRouteScan() {
    }

    /** 首尾下标均指海洋点，宽度按两点间的弧长向下取整。 */
    public record OceanRun(int fromIndex, int toIndex, int widthBlocks) {
        public boolean terminates() {
            return widthBlocks > TERMINATE_WIDTH_BLOCKS;
        }
    }

    /** 群系键和 Q8 弧长逐点对应，缺失的群系键按陆地处理。 */
    public static List<OceanRun> scan(List<String> biomeKeys, List<Long> arcPerPoint) {
        if (biomeKeys == null || biomeKeys.isEmpty()) return List.of();
        if (arcPerPoint == null || arcPerPoint.size() != biomeKeys.size()) {
            throw new IllegalArgumentException("arcPerPoint must align with biomeKeys");
        }
        int size = biomeKeys.size();
        var ocean = new boolean[size];
        for (int i = 0; i < size; i++) ocean[i] = isOcean(biomeKeys.get(i));

        var runs = new ArrayList<OceanRun>();
        int start = -1;
        int lastOcean = -1;
        int landGap = 0;
        for (int i = 0; i < size; i++) {
            if (ocean[i]) {
                if (start < 0) start = i;
                lastOcean = i;
                landGap = 0;
                continue;
            }
            if (start < 0) continue;
            // 陆地连续超过四点时，在前一个海洋点结束本段。
            if (++landGap > MAX_ISLAND_GAP_POINTS) {
                add(runs, start, lastOcean, arcPerPoint);
                start = -1;
                landGap = 0;
            }
        }
        if (start >= 0) add(runs, start, lastOcean, arcPerPoint);
        return List.copyOf(runs);
    }

    public static java.util.Optional<OceanRun> firstTerminating(List<OceanRun> runs) {
        for (var run : runs) {
            if (run.terminates()) return java.util.Optional.of(run);
        }
        return java.util.Optional.empty();
    }

    /** 取入海前的陆地点。首点就在海里时，岸线停在起点。 */
    public static int shoreIndex(OceanRun run) {
        return Math.max(0, run.fromIndex() - 1);
    }

    public static boolean isOcean(String biomeKey) {
        return WaterBiome.from(biomeKey) == WaterBiome.OCEAN;
    }

    private static void add(List<OceanRun> runs, int from, int to, List<Long> arcPerPoint) {
        if (to < from) return;
        if (to - from + 1 < MIN_RUN_POINTS) return;
        long span = arcPerPoint.get(to) - arcPerPoint.get(from);
        runs.add(new OceanRun(from, to, (int) Math.max(0L, span / 256L)));
    }
}
