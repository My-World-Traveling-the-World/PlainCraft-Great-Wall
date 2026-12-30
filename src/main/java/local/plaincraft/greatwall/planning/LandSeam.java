package local.plaincraft.greatwall.planning;

/** 相邻段按绝对坐标定缝。提前看两侧谷底和岸线，不能让共享端点钉在孤峰顶上。 */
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

    private final int[] stations = {0, -8, 8, -16, 16, 0, 0, 0, 0, 0, 0, 0, 0};
    private int stationCount = 5;
    private final boolean crossSeam;
    private final boolean prune;
    private final int oceanLimit;
    private int offshore;
    private int crest = Integer.MIN_VALUE;
    private boolean mountain;
    private int lookAhead = -24;
    private int candidate, probe, cost, bestCost = Integer.MAX_VALUE, best;
    private long heightCost, bestTerrainCost = Long.MAX_VALUE;
    private int valley = Integer.MAX_VALUE;
    private int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE;
    private int highAhead = Integer.MIN_VALUE, highAt;
    private int centerGround;
    private boolean wetAhead;

    LandSeam() { this(false, false); }

    LandSeam(boolean crossSeam, boolean prune) {
        this(crossSeam, prune, 0);
    }

    LandSeam(boolean crossSeam, boolean prune, int oceanLimit) {
        this.crossSeam = crossSeam;
        this.prune = prune;
        this.oceanLimit = oceanLimit;
    }

    int along() {
        if (offshore != 0) return offshore;
        return lookAhead != 0 ? lookAhead : stations[probe / ACROSS.length];
    }
    int across() { return lookAhead != 0 ? 0 : offset() + ACROSS[probe % ACROSS.length]; }
    int result() { return best; }

    private int offset() {
        int distance = DISTANCES[(candidate + 1) / 2];
        return candidate % 2 == 0 ? distance : -distance;
    }

    boolean accept(int ground, boolean blocked, boolean wet) {
        return accept(ground, blocked, wet, false);
    }

    boolean accept(int ground, boolean blocked, boolean wet, boolean ocean) {
        // 缝心在海上时才各看半个阈值之外的一列。仅用于择岸，最终长度由逐列水文裁决。
        if (offshore != 0) {
            if (offshore < 0 && ocean) offshore = -offshore;
            else {
                if (offshore > 0 && ocean) heightCost += 1024;
                offshore = 0;
                probe++;
            }
            return false;
        }
        if (lookAhead != 0) {
            // 每侧只记最近的一处。候选再多也不用把整条远端中线重复采样。
            wetAhead |= wet;
            if (!blocked && !wet) {
                valley = Math.min(valley, ground);
                crest = Math.max(crest, ground);
                if (ground > highAhead) { highAhead = ground; highAt = lookAhead; }
            }
            if (blocked || wet || Math.abs(lookAhead) >= LOOK_AHEAD_BLOCKS) {
                if (blocked || wet) stations[stationCount++] = lookAhead;
                else if (highAhead - valley > 20) stations[stationCount++] = highAt;
                highAhead = Integer.MIN_VALUE;
                lookAhead = lookAhead < 0 ? 24 : 0;
                if (lookAhead == 0 && crossSeam && (long) crest - valley > 20) {
                    // 水线可能紧贴峰后。即使两侧都先遇水，也要量到横跨接缝的坡脚、半山和肩部。
                    mountain = true;
                    for (int d = 32; d <= 96; d += 32) {
                        stations[stationCount++] = -d;
                        stations[stationCount++] = d;
                    }
                }
            } else lookAhead += lookAhead < 0 ? -8 : 8;
            return false;
        }
        // 硬障碍单独比较。短水段与抬升、侧移同价竞争，避免一个湿点强迫两段一起爬山。
        if (blocked) cost += OBSTACLE_COST;
        if (wet) {
            if (oceanLimit > 0 || mountain && probe >= 5 * ACROSS.length)
                heightCost += probe % ACROSS.length == 0 ? 6 : 1;
            else cost += probe % ACROSS.length == 0 ? CENTER_COST : 1;
        }
        // 两侧岸线都干燥时，以同一绝对锚点的中心地形为基准，保证邻段方向选择一致。
        if (candidate == 0 && probe == 0) centerGround = ground;
        if (wetAhead && !mountain && probe % ACROSS.length == 0) {
            long rise = (long) ground - centerGround;
            heightCost += oceanLimit > 0 ? Math.max(0, rise) : Math.abs(rise);
        }
        if (!blocked && (!wet || oceanLimit > 0)) {
            low = Math.min(low, ground);
            high = Math.max(high, ground);
        }
        if (probe == 0 && oceanLimit > 0 && ocean) {
            offshore = -(oceanLimit / 2 + 1);
            return false;
        }
        probe++;
        // 水体和障碍仍先比较。干岸之间把高差与侧移一起计价，避免为几格高程收益绕出千格。
        long relief = high < low ? 0 : Math.max(0, (long) high - low - 8);
        long summit = high < low || wetAhead && !mountain ? 0 : Math.max(0, (long) high - valley - 20);
        long terrainCost = heightCost * 8 + Math.abs(offset()) + 16 * relief + 8 * summit;
        // 高度代价各项只增不减。部分证据只能淘汰已不可能胜出的候选，获胜者仍须取完整截面。
        if (probe < ACROSS.length * stationCount && (cost < bestCost
                || cost == bestCost && (!prune || terrainCost < bestTerrainCost))) return false;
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
        low = Integer.MAX_VALUE;
        high = Integer.MIN_VALUE;
        // 陆上找山口限定在已保护的侧向走廊内。绕水与避障沿用更宽的岸线取证范围。
        if (bestCost == 0 && (bestTerrainCost == 0 || (!wetAhead || mountain) && offset() >= 496)) return true;
        if (prune && bestCost == 0 && Math.abs(offset()) >= bestTerrainCost) return true;
        return ++candidate == DISTANCES.length * 2 - 1;
    }
}
