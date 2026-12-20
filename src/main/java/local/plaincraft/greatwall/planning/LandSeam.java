package local.plaincraft.greatwall.planning;

/** 相邻段按绝对坐标定缝。除两侧直段外，还要给直段外的第一处水面留出转向距离。 */
final class LandSeam {
    private static final int[] ACROSS = {0, -8, 8};
    private static final int MAX_STATIONS = 7;
    private static final int LOOK_AHEAD_BLOCKS = 512;
    private static final int CENTER_COST = 1 + MAX_STATIONS * (ACROSS.length - 1);
    private static final int OBSTACLE_COST = (MAX_STATIONS + 1) * CENTER_COST;
    // 即使两端分别偏向相反方向，扣掉接缝直线后，也有足够的距离转向。
    private static final int[] DISTANCES = {0, 16, 32, 48, 64, 96, 128, 160, 192, 256, 320, 384, 448, 496,
            544, 592, 640, 696};

    private final int[] stations = {0, -8, 8, -16, 16, 0, 0};
    private int stationCount = stations.length - 2;
    private int lookAhead = -24;
    private int candidate, probe, cost, bestCost = Integer.MAX_VALUE, best;

    int along() { return lookAhead != 0 ? lookAhead : stations[probe / ACROSS.length]; }
    int across() { return lookAhead != 0 ? 0 : offset() + ACROSS[probe % ACROSS.length]; }
    int result() { return best; }

    private int offset() {
        int distance = DISTANCES[(candidate + 1) / 2];
        return candidate % 2 == 0 ? distance : -distance;
    }

    boolean accept(boolean blocked, boolean wet) {
        if (lookAhead != 0) {
            // 每侧只记最近的一处。候选再多也不用把整条远端中线重复采样。
            if (blocked || wet) stations[stationCount++] = lookAhead;
            if (blocked || wet || Math.abs(lookAhead) >= LOOK_AHEAD_BLOCKS) lookAhead = lookAhead < 0 ? 24 : 0;
            else lookAhead += lookAhead < 0 ? -8 : 8;
            return false;
        }
        // 一处建筑优先级高于整条湿带，一处中线入水高于全部侧列。
        if (blocked) cost += OBSTACLE_COST;
        if (wet) cost += probe % ACROSS.length == 0 ? CENTER_COST : 1;
        probe++;
        if (cost < bestCost && probe < ACROSS.length * stationCount) return false;
        if (cost < bestCost) {
            bestCost = cost;
            best = offset();
        }
        probe = cost = 0;
        return bestCost == 0 || ++candidate == DISTANCES.length * 2 - 1;
    }
}
