package local.plaincraft.greatwall.planning;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import local.plaincraft.greatwall.config.GreatWallConfig;
import local.plaincraft.greatwall.geometry.FixedMath;

/**
 * 每八格复查中线和两翼，有水才向外找岸。把两侧岸线各向前后展开成可达的坡道，
 * 再沿主轴附近和两条岸线逐截面择路。每个截面至多十一个候选，无需扫满千格宽的走廊。
 */
final class LandCorridor {
    private static final int STEP = 8;
    private static final int LAST = 2048 / STEP;
    private static final int TURN = 6;
    // 让路线在水面前按已证实的岸线提前横移。每格奖励保持低于硬障碍冲突，
    // 只改变候选顺序，不放宽转向上限和水体判定。
    private static final int BANK_PULL_WEIGHT = 128;
    private static final int WING = 8;
    // 宽水绕行允许走出旧的 512 格侧向边界。这里只扩大可证据化的采样走廊，
    // 不改变水体判定，也不把缺证列直接当作可施工陆地。
    private static final int[] BANKS = {16, 24, 32, 48, 64, 96, 128, 160, 192, 224, 256, 320, 384, 448, 504,
            640, 696, 768, 832, 896, 960, 1024, 1152, 1280, 1536};
    private static final int[] NEAR = {0, -4, 4, -8, 8, -12, 12};
    private static final int[] CROSS = {0, -WING, WING, -4, 4};
    private static final int[] SURVEY = {0, -WING, WING};
    private static final int EDGE = 1600;
    private final GreatWallConfig.Semantic parameters;
    private final int startQ8, endQ8, turnQ8;
    private final int[] left = new int[LAST + 1], right = new int[LAST + 1];
    private final int[] offsetsQ8 = new int[LAST + 1], ground = new int[LAST + 1];
    private final int[] candidates = new int[NEAR.length + 4];
    private Path[] previous = new Path[candidates.length], current = new Path[candidates.length];
    // 缓存键保留真实Q8横坐标，同一采样点才合并，不能把相邻小数列借作同一份地形。
    private final int[] columns = new int[candidates.length * CROSS.length];
    private final Int2IntOpenHashMap columnIndexes = new Int2IntOpenHashMap();
    private final int[] heights = new int[columns.length];
    private final boolean[] obstacles = new boolean[columns.length], water = new boolean[columns.length];
    private int station, probe, side, bank, count, columnCount;
    private int maximumCertifiedShore;
    private boolean wetCenter, wetLeft, wetRight, routing;
    private final int firstStation, stationStride;
    private final boolean surveyOnly;

    LandCorridor(GreatWallConfig.Semantic parameters, int start, int end) {
        this(parameters, start, end, 0, 1);
    }

    /** 分片按截面交错取证。岸线向相邻截面延伸、引导候选和到达代价仍由整段顺序计算。 */
    LandCorridor(GreatWallConfig.Semantic parameters, int start, int end, int firstStation, int stationStride) {
        this.parameters = parameters;
        this.firstStation = firstStation;
        this.stationStride = stationStride;
        this.surveyOnly = stationStride > 1;
        station = firstStation;
        if (Math.abs((long) end - start) > SharedLandSeam.MAX_CHANGE) {
            throw new IllegalArgumentException("shared seam exceeds the production heading envelope");
        }
        this.startQ8 = start * 256;
        this.endQ8 = end * 256;
        // 两端可分别绕到相反岸线。按实际横差分摊转向，保留两端各十六格的直线接口。
        // 六格是近岸择路的通常步幅，较远的接缝已由共享包络保证满足正式40度航向。
        // 按Q8分摊1664格横差约为每站6.605格，整格向上取7会误越过正式40度航向门。
        this.turnQ8 = Math.max(TURN * 256, Math.ceilDiv(Math.abs(endQ8 - startQ8), LAST - 4));
        columnIndexes.defaultReturnValue(-1);
    }

    int along() { return station * STEP; }
    int across() {
        if (routing) return Math.floorDiv(columns[probe], 256);
        return side == 0 ? SURVEY[probe] : side * BANKS[bank];
    }

    long acrossQ8() { return routing ? columns[probe] : across() * 256L; }

    boolean accept(int height, boolean obstacle, boolean wet) {
        if (!routing) {
            survey(obstacle || wet);
            return false;
        }
        heights[probe] = height;
        obstacles[probe] = obstacle;
        water[probe] = wet;
        if (++probe < columnCount) return false;
        probe = 0;
        if (surveyOnly) {
            station += stationStride;
            if (station > LAST) return true;
            prepareCandidates();
            return false;
        }
        for (int i = 0; i < count; i++) current[i] = bestArrival(candidates[i]);
        if (station == LAST) {
            // 首个候选始终是双方约定的接缝。岸线质量在可接入该端点的路线中比较，
            // 单段自行换岸会让下一段从另一位置开始，水文扫描随后跨越一条虚假的长边。
            Path path = current[0];
            if (path == null) throw new IllegalStateException("land corridor cannot reach shared seam: start="
                    + startQ8 / 256 + " end=" + endQ8 / 256);
            for (int i = LAST; i >= 0; i--, path = path.previous) {
                offsetsQ8[i] = path.offsetQ8;
                ground[i] = path.ground;
            }
            return true;
        }
        var swap = previous;
        previous = current;
        current = swap;
        java.util.Arrays.fill(current, null);
        station++;
        prepareCandidates();
        return false;
    }

    private void survey(boolean unsafe) {
        if (side == 0) {
            switch (probe) {
                case 0 -> wetCenter = unsafe;
                case 1 -> wetLeft = unsafe;
                case 2 -> wetRight = unsafe;
            }
            if (++probe < SURVEY.length) return;
            probe = 0;
            if (wetCenter || wetLeft || wetRight) {
                if (!wetLeft) left[station] = WING * 2;
                if (!wetRight) right[station] = WING * 2;
                if (wetLeft) side = -1;
                else if (wetRight) side = 1;
            }
        } else {
            if (!unsafe) {
                int[] shore = side < 0 ? left : right;
                // 曲线插值会在抵岸前消耗转向空间，预留六个控制点的安全余量。
                shore[station] = Math.min(EDGE - WING, BANKS[bank] + WING + 48);
                maximumCertifiedShore = Math.max(maximumCertifiedShore, shore[station]);
            } else if (++bank < BANKS.length) return;
            bank = 0;
            side = side < 0 && wetRight ? 1 : 0;
        }
        if (side != 0) return;
        station += stationStride;
        if (station <= LAST) return;
        if (!surveyOnly) {
            spread(left);
            spread(right);
        }
        routing = true;
        station = firstStation;
        prepareCandidates();
    }

    /** 岸线提示向整格外侧展开，实际候选仍按Q8额度逐站取证和判定可达。 */
    private void spread(int[] shore) {
        int turn = Math.ceilDiv(turnQ8, 256);
        for (int i = 1; i <= LAST; i++) shore[i] = Math.max(shore[i], shore[i - 1] - turn);
        for (int i = LAST - 1; i >= 0; i--) shore[i] = Math.max(shore[i], shore[i + 1] - turn);
    }

    private void prepareCandidates() {
        // 两端各保留十六格直段，锁定端楼朝向和相邻段切线。
        int from = Math.max(0, station - 2) * turnQ8;
        int to = Math.max(0, LAST - 2 - station) * turnQ8;
        int low = Math.max(startQ8 - from, endQ8 - to);
        int high = Math.min(startQ8 + from, endQ8 + to);
        // 干岸可超出旧的横移范围，但每站仍需能接回共享接缝。接缝本身已按两侧地形选址。
        count = columnCount = 0;
        columnIndexes.clear();
        add(Math.clamp(endQ8, low, high));
        for (int near : NEAR) add(Math.clamp(near * 256, low, high));
        // 接缝已冻结，以上候选一定会用到。其余列依赖整段岸线或上一站的最优路径。
        if (surveyOnly) return;
        Path guide = guidingPath();
        if (maximumCertifiedShore > 512 && guide != null) {
            int target = preferredDryOffset(guide.offsetQ8);
            if (target != 0) {
                int delta = Math.clamp(target - guide.offsetQ8, -turnQ8, turnQ8);
                add(Math.clamp(guide.offsetQ8 + delta, low, high));
            }
        }
        add(Math.clamp(-left[station] * 256, low, high));
        add(Math.clamp(right[station] * 256, low, high));
    }

    private void add(int offset) {
        for (int i = 0; i < count; i++) if (candidates[i] == offset) return;
        candidates[count++] = offset;
        for (int across : CROSS) {
            int column = offset + across * 256;
            if (columnIndexes.containsKey(column)) continue;
            columnIndexes.put(column, columnCount);
            columns[columnCount++] = column;
        }
    }

    private Path bestArrival(int offset) {
        int center = columnIndexes.get(offset);
        int ground = heights[center];
        if (station == 0) return new Path(null, startQ8, ground, 0, 0, 0, 0, 0, 0);
        int wetWings = 0;
        for (int i = 1; i < CROSS.length; i++) if (water[columnIndexes.get(offset + CROSS[i] * 256)]) wetWings++;
        Path best = null;
        for (var prior : previous) {
            if (prior == null || Math.abs(prior.offsetQ8 - offset) > turnQ8) continue;
            int run = water[center] ? prior.run + 1 : 0;
            int bankTarget = maximumCertifiedShore > 512 ? preferredDryOffset(prior.offsetQ8) : 0;
            long bankPull = bankTarget == 0 ? 0 : -Math.abs((long) offset - bankTarget) * BANK_PULL_WEIGHT / 256;
            var path = new Path(prior, offset, ground, prior.conflicts + (obstacles[center] ? 1 : 0),
                    prior.wet + (water[center] ? 1 : 0), run, Math.max(prior.longest, run),
                    prior.wings + wetWings, prior.score + terrainScore(prior, offset, ground) + bankPull);
            if (best == null || path.betterThan(best)) best = path;
        }
        return best;
    }

    private int preferredDryOffset(int priorOffset) {
        int leftTarget = left[station] > 0 ? -left[station] * 256 : 0;
        int rightTarget = right[station] > 0 ? right[station] * 256 : 0;
        if (leftTarget == 0) return rightTarget;
        if (rightTarget == 0) return leftTarget;
        return Math.abs(priorOffset - leftTarget) <= Math.abs(priorOffset - rightTarget)
                ? leftTarget : rightTarget;
    }

    private Path guidingPath() {
        Path best = null;
        for (Path path : previous) {
            if (path != null && (best == null || path.betterThan(best))) best = path;
        }
        return best;
    }

    private long terrainScore(Path prior, int offset, int ground) {
        long rise = (long) ground - prior.ground;
        int turn = Math.abs(offset - 2 * prior.offsetQ8
                + (prior.previous == null ? prior.offsetQ8 : prior.previous.offsetQ8));
        return parameters.ridgeSlopeWeight() * Math.min(1024L, Math.abs(rise) * 256 / STEP)
                + parameters.ridgeAccumulatedSlopeWeight() * Math.max(0, rise) * 256 / STEP
                + parameters.ridgeTurnWeight() * (long) turn / STEP
                + parameters.ridgeDepartureWeight() * (long) Math.abs(offset) / 512;
    }

    private record Path(Path previous, int offsetQ8, int ground, int conflicts, int wet,
                        int run, int longest, int wings, long score) {
        boolean betterThan(Path other) {
            if (conflicts != other.conflicts) return conflicts < other.conflicts;
            if (wet != other.wet) return wet < other.wet;
            if (longest != other.longest) return longest < other.longest;
            if (wings != other.wings) return wings < other.wings;
            return score > other.score;
        }
    }

    /** 用最近已采样的地面高度复核插值点是否与建筑同层。 */
    int groundAt(int u) { return ground[(u + STEP / 2) / STEP]; }

    /** 同向缓弯保留切线，较大的控制点间距改用线性插值以限制横坡。 */
    long offsetQ8(int u) {
        if (u <= 0) return offsetsQ8[0];
        if (u >= LAST * STEP) return offsetsQ8[LAST];
        int i = u / STEP, t = u % STEP;
        long base = offsetsQ8[i];
        if (t == 0) return base;
        int delta = offsetsQ8[i + 1] - offsetsQ8[i];
        if (delta == 0) return base;
        if (i == 0 || i >= LAST - 1) {
            return base + FixedMath.roundDiv((long) delta * t, STEP);
        }
        if (Math.abs(delta) > 4 * 256) return base + FixedMath.roundDiv((long) delta * t, STEP);
        int first = offsetsQ8[i] - offsetsQ8[i - 1] == delta ? delta : 0;
        int last = offsetsQ8[i + 2] - offsetsQ8[i + 1] == delta ? delta : 0;
        int rest = STEP - t;
        long cubic = (long) delta * t * t * (STEP + 2 * rest)
                + (long) first * t * rest * rest - (long) last * rest * t * t;
        return base + FixedMath.roundDiv(cubic, STEP * STEP * STEP);
    }
}
