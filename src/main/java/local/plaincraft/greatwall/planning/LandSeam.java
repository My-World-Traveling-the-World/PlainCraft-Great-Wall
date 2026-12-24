package local.plaincraft.greatwall.planning;

/** 相邻段按绝对坐标定缝。宽水两侧都可走时，再比较岸线相对中线的高程变化。 */
final class LandSeam {
    static final int MAX_OFFSET = 1512;
    private static final int[] ACROSS = {0, -8, 8};
    private static final int MAX_STATIONS = 7;
    private static final int LOOK_AHEAD_BLOCKS = 512;
    private static final int CENTER_COST = 1 + MAX_STATIONS * (ACROSS.length - 1);
    private static final int OBSTACLE_COST = (MAX_STATIONS + 1) * CENTER_COST;
    // 大湖可认证较远的共享岸线，段内可达包络按两个实际端点计算。
    private static final int[] DISTANCES = {0, 16, 32, 48, 64, 96, 128, 160, 192, 256, 320, 384, 448, 496,
            544, 592, 640, 696, 704, 768, 832, 896, 960, 1024, 1152, 1280, MAX_OFFSET};

    private final int[] stations = {0, -8, 8, -16, 16, 0, 0};
    private int stationCount = stations.length - 2;
    private int lookAhead = -24;
    private int candidate, probe, cost, bestCost = Integer.MAX_VALUE, best;
    private long heightCost, bestTerrainCost = Long.MAX_VALUE;
    private int centerGround;
    private boolean wetAhead;

    int along() { return lookAhead != 0 ? lookAhead : stations[probe / ACROSS.length]; }
    int across() { return lookAhead != 0 ? 0 : offset() + ACROSS[probe % ACROSS.length]; }
    int result() { return best; }

    private int offset() {
        int distance = DISTANCES[(candidate + 1) / 2];
        return candidate % 2 == 0 ? distance : -distance;
    }

    boolean accept(int ground, boolean blocked, boolean wet) {
        if (lookAhead != 0) {
            // 每侧只记最近的一处。候选再多也不用把整条远端中线重复采样。
            wetAhead |= wet;
            if (blocked || wet) stations[stationCount++] = lookAhead;
            if (blocked || wet || Math.abs(lookAhead) >= LOOK_AHEAD_BLOCKS) lookAhead = lookAhead < 0 ? 24 : 0;
            else lookAhead += lookAhead < 0 ? -8 : 8;
            return false;
        }
        // 一处建筑优先级高于整条湿带，一处中线入水高于全部侧列。
        if (blocked) cost += OBSTACLE_COST;
        if (wet) cost += probe % ACROSS.length == 0 ? CENTER_COST : 1;
        // 两侧岸线都干燥时，以同一绝对锚点的中心地形为基准，保证邻段方向选择一致。
        if (candidate == 0 && probe == 0) centerGround = ground;
        if (wetAhead && probe % ACROSS.length == 0) heightCost += Math.abs((long) ground - centerGround);
        probe++;
        // 同分候选也要完成全部取样，不能用首列累计高度与上一候选的整组高度比较。
        if (cost <= bestCost && probe < ACROSS.length * stationCount) return false;
        // 水体和障碍仍先比较。干岸之间把高差与侧移一起计价，避免为几格高程收益绕出千格。
        long terrainCost = heightCost * 8 + Math.abs(offset());
        if (cost < bestCost) {
            bestCost = cost;
            bestTerrainCost = terrainCost;
            best = offset();
        } else if (cost == bestCost && terrainCost < bestTerrainCost) {
            bestTerrainCost = terrainCost;
            best = offset();
        }
        probe = cost = 0;
        heightCost = 0;
        return bestCost == 0 && (!wetAhead || bestTerrainCost == 0)
                || ++candidate == DISTANCES.length * 2 - 1;
    }
}
