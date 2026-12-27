package local.plaincraft.greatwall.planning;

import local.plaincraft.greatwall.geometry.FixedMath;

/**
 * 中线出现陡坡后，以低成本密度网格找一条可连续到达的等高线或低山口。
 * 每前进三十二格可横移二十四格，展开到八格截面后逐列实测，粗网不充当施工证据。
 */
final class TerrainBypass {
    private static final int STEP = 32;
    private static final int SHIFT = 24;
    private static final int FIRST = 16;
    private static final int LAST = (2048 - 2 * FIRST) / STEP;
    private static final int HALF = 512 / SHIFT;
    private static final int WIDTH = 2 * HALF + 1;
    private final int[] offsets = new int[LAST + 1];
    private final int[][] previous = new int[LAST + 1][WIDTH];
    private final int start, end;
    private final int[] heights = new int[WIDTH];
    private final int[] oldHeights = new int[WIDTH];
    private final long[] costs = new long[WIDTH], priorCosts = new long[WIDTH];
    private int row, col;

    TerrainBypass(int start, int end) {
        this.start = start;
        this.end = end;
    }

    int along() { return FIRST + row * STEP; }
    int across() { return offset(row, col); }

    private int offset(int row, int column) {
        int from = row * SHIFT, to = (LAST - row) * SHIFT;
        return Math.clamp((column - HALF) * SHIFT, Math.max(start - from, end - to),
                Math.min(start + from, end + to));
    }

    /** 被端点约束到同一横坐标的格点只请求一次。保留回溯索引，评分只需两行。 */
    boolean accept(int height, boolean blocked, boolean wet) {
        int v = across();
        long cost = Math.abs(v) / 8 + (blocked ? 1_000_000 : wet ? 128 : 0);
        do {
            heights[col] = height;
            costs[col] = cost;
        } while (++col < WIDTH && across() == v);
        if (col < WIDTH) return false;
        if (row > 0) connectRows();
        if (row == LAST) {
            int index = 0;
            // 终点虽已合拢，各条斜入路径经过的山角仍可能不同。
            for (int i = 1; i < WIDTH; i++) if (costs[i] < costs[index]) index = i;
            for (int i = LAST; i >= 0; i--) {
                offsets[i] = offset(i, index);
                index = previous[i][index];
            }
            return true;
        }
        System.arraycopy(heights, 0, oldHeights, 0, WIDTH);
        System.arraycopy(costs, 0, priorCosts, 0, WIDTH);
        row++;
        col = 0;
        return false;
    }

    private void connectRows() {
        for (int j = 0; j < WIDTH; j++) {
            int v = offset(row, j);
            long best = Long.MAX_VALUE;
            for (int i = 0; i < WIDTH; i++) {
                int delta = v - offset(row - 1, i);
                if (Math.abs(delta) > SHIFT) continue;
                long rise = Math.abs((long) heights[j] - oldHeights[i]);
                long excess = Math.max(0, rise - STEP / 4);
                // 斜越网格时也查另外两个角，防止两端平地的连线切过山角。
                long corner = Math.max(0, Math.max(heights[i], oldHeights[j])
                        - Math.max(heights[j], oldHeights[i]));
                long candidate = priorCosts[i] + 4 * rise + excess * excess + Math.abs(delta) + corner * corner;
                if (candidate < best) {
                    best = candidate;
                    previous[row][j] = i;
                }
            }
            costs[j] += best;
        }
    }

    int guideQ8(int along) {
        if (along <= FIRST) return start * 256;
        int index = (along - FIRST) / STEP;
        if (index >= LAST) return end * 256;
        int t = (along - FIRST) % STEP;
        return offsets[index] * 256 + Math.toIntExact(FixedMath.roundDiv(
                (offsets[index + 1] - offsets[index]) * 256L * t, STEP));
    }
}
