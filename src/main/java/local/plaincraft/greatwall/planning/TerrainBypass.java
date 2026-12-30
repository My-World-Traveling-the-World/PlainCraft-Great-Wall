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
    private static final int SURVEY_STEP = 8;
    private static final int LAST = (2048 - 2 * FIRST) / STEP;
    private static final int HALF = 512 / SHIFT;
    private static final int WIDTH = 2 * HALF + 1;
    private final int[] offsets = new int[LAST + 1];
    private final int[] probes = new int[LAST + 1];
    private final int[] reach = new int[LAST + 1];
    private final boolean contour;
    private final boolean narrowPasses;
    private final boolean preferLowlands;
    private final int[][] previous = new int[LAST + 1][WIDTH];
    private final int start, end;
    private final int[] heights = new int[WIDTH];
    private final int[] oldHeights = new int[WIDTH];
    private final long[] costs = new long[WIDTH], priorCosts = new long[WIDTH];
    private int row, col;

    TerrainBypass(int start, int end, int[] survey, boolean narrowPasses) {
        this(start, end, survey, narrowPasses, false);
    }

    TerrainBypass(int start, int end, int[] survey, boolean narrowPasses, boolean preferLowlands) {
        this.preferLowlands = preferLowlands;
        this.start = start;
        this.end = end;
        this.contour = survey != null;
        this.narrowPasses = narrowPasses;
        for (int i = 0; i <= LAST; i++) probes[i] = FIRST + i * STEP;
        if (contour) alignCliffs(survey);
        // 短行走不满一个横向网格时可沿等高线直行。保证两端仍有足够的完整横移步才能采用移位网格。
        for (int i = 1; i <= LAST; i++)
            reach[i] = reach[i - 1] + (probes[i] - probes[i - 1] >= STEP ? SHIFT : 0);
        if (reach[LAST] < Math.abs(end - start)) {
            for (int i = 0; i <= LAST; i++) {
                probes[i] = FIRST + i * STEP;
                reach[i] = i * SHIFT;
            }
        }
    }

    /** 两行之间突起或陡落的窄脊会被等距网格跨过。把更近一行的探针移到实测极值，行数不变。 */
    private void alignCliffs(int[] survey) {
        int[] relief = new int[probes.length];
        for (int i = 0; i < LAST; i++) {
            int from = (FIRST + i * STEP) / SURVEY_STEP, to = from + STEP / SURVEY_STEP;
            int low = Math.min(survey[from], survey[to]), high = Math.max(survey[from], survey[to]);
            for (int j = from + 1; j < to; j++) {
                int excess = Math.max(low - survey[j], survey[j] - high);
                int index = j - from <= to - j ? i : i + 1;
                if (index > 0 && index < LAST && excess > Math.max(8, relief[index])) {
                    relief[index] = excess;
                    probes[index] = j * SURVEY_STEP;
                }
            }
        }
    }

    int along() { return probes[row]; }
    int across() { return offset(row, col); }

    /** 两端位置和陡坎对齐决定全部采样点，按 accept 消费顺序列出每排互异的横坐标。 */
    void forEachProbe(java.util.function.BiConsumer<Integer, Integer> consumer) {
        for (int r = 0; r <= LAST; r++) {
            int previousOffset = Integer.MIN_VALUE;
            for (int c = 0; c < WIDTH; c++) {
                int across = offset(r, c);
                if (across != previousOffset) consumer.accept(probes[r], across);
                previousOffset = across;
            }
        }
    }

    private int offset(int row, int column) {
        int from = reach[row], to = reach[LAST] - reach[row];
        return Math.clamp((column - HALF) * SHIFT, Math.max(start - from, end - to),
                Math.min(start + from, end + to));
    }

    /** 被端点约束到同一横坐标的格点只请求一次。保留回溯索引，评分只需两行。 */
    boolean accept(int height, boolean blocked, boolean wet) {
        return accept(height, blocked, wet, false);
    }

    boolean accept(int height, boolean blocked, boolean wet, boolean mountain) {
        int v = across();
        long cost = Math.abs(v) / 8 + (blocked ? 1_000_000 : wet ? 128 : 0);
        if (preferLowlands && mountain && !wet) cost += 96;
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
        int run = probes[row] - probes[row - 1];
        int lateral = Math.min(SHIFT, run * SHIFT / STEP);
        int first = 0;
        for (int j = 0; j < WIDTH; j++) {
            int v = offset(row, j);
            long best = Long.MAX_VALUE;
            if (contour) {
                long left = (long) heights[Math.max(0, j - 1)] - heights[j];
                long right = (long) heights[Math.min(WIDTH - 1, j + 1)] - heights[j];
                long shoulder = Math.max(Math.abs(left), Math.abs(right));
                if (preferLowlands) {
                    // 山脊两侧都向下时优先走山腰。按相对高程比较整条路线，避免把缓坡顶的平台当作平原。
                    costs[j] += 8L * heights[j] + 24L * Math.max(0, -Math.max(left, right));
                }
                // 山口两侧共同抬高的部分按五格墙缘估算，单侧陡坎仍计全额。实际墙幅由八格截面复核。
                long valley = Math.min(left, right);
                if (narrowPasses && valley > 0) {
                    int span = Math.min(v - offset(row, j - 1), offset(row, j + 1) - v);
                    if (span > LandCorridor.WALL_EDGE)
                        shoulder = shoulder - valley + Math.ceilDiv(valley * LandCorridor.WALL_EDGE, span);
                }
                costs[j] += 8 * shoulder * shoulder;
            }
            // 两行横坐标都单调，左端只向前移。接缝夹紧后同列仍按原顺序逐一比较山角。
            while (first < WIDTH && offset(row - 1, first) < v - lateral) first++;
            for (int i = first; i < WIDTH; i++) {
                int delta = v - offset(row - 1, i);
                if (delta < -lateral) break;
                if (priorCosts[i] == Long.MAX_VALUE) continue;
                long rise = Math.abs((long) heights[j] - oldHeights[i]);
                long excess = Math.max(0, rise - run / 4);
                // 斜越网格时也查另外两个角，防止两端平地的连线切过山角。
                long corner = Math.max(0, Math.max(heights[i], oldHeights[j])
                        - Math.max(heights[j], oldHeights[i]));
                long candidate = priorCosts[i] + 4 * rise + (contour ? 16 : 1) * excess * excess
                        + Math.abs(delta) + corner * corner;
                if (candidate < best) {
                    best = candidate;
                    previous[row][j] = i;
                }
            }
            costs[j] = best == Long.MAX_VALUE ? best : costs[j] + best;
        }
    }

    int guideQ8(int along) {
        if (along <= FIRST) return start * 256;
        if (along >= probes[LAST]) return end * 256;
        int index = java.util.Arrays.binarySearch(probes, along);
        if (index >= 0) return offsets[index] * 256;
        index = -index - 2;
        int t = along - probes[index];
        return offsets[index] * 256 + Math.toIntExact(FixedMath.roundDiv(
                (offsets[index + 1] - offsets[index]) * 256L * t, probes[index + 1] - probes[index]));
    }
}
