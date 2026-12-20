package local.plaincraft.greatwall.planning;

import local.plaincraft.greatwall.config.GreatWallConfig;
import local.plaincraft.greatwall.geometry.FixedMath;

/**
 * 每八格复查中线和两翼，有水才向外找岸。把两侧岸线各向前后展开成可达的坡道，
 * 再沿主轴附近和两条岸线逐截面择路。每个截面至多九个候选，无需扫满千格宽的走廊。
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
    private static final int ROW_SIZE = EDGE * 2 + 1;

    private final GreatWallConfig.Semantic parameters;
    private final int start, end;
    private final int[] left = new int[LAST + 1], right = new int[LAST + 1];
    private final int[] offsets = new int[LAST + 1], ground = new int[LAST + 1];
    private final int[] candidates = new int[NEAR.length + 2];
    private Path[] previous = new Path[candidates.length], current = new Path[candidates.length];
    // 相邻候选相隔四格，侧列大量重合。按截面合并请求，避免重复算坐标、查缓存和记账。
    private final int[] columns = new int[candidates.length * CROSS.length];
    private final int[] requested = new int[ROW_SIZE];
    private final int[] heights = new int[ROW_SIZE];
    private final boolean[] obstacles = new boolean[ROW_SIZE], water = new boolean[ROW_SIZE];
    private int station, probe, side, bank, count, columnCount;
    private int maximumCertifiedShore;
    private boolean seamFlat;
    private boolean wetCenter, wetLeft, wetRight, routing;

    LandCorridor(GreatWallConfig.Semantic parameters, int start, int end) {
        this.parameters = parameters;
        this.start = start;
        this.end = end;
    }

    int along() { return station * STEP; }
    int across() {
        if (routing) return columns[probe];
        return side == 0 ? SURVEY[probe] : side * BANKS[bank];
    }

    boolean accept(int height, boolean obstacle, boolean wet) {
        if (!routing) {
            survey(obstacle || wet);
            return false;
        }
        int index = slot(columns[probe]);
        heights[index] = height;
        obstacles[index] = obstacle;
        water[index] = wet;
        if (++probe < columnCount) return false;
        probe = 0;
        for (int i = 0; i < count; i++) current[i] = bestArrival(candidates[i]);
        if (station == LAST) {
            // 末截面优先选择可行的干岸路径，再在同等结果中贴近接缝。
            // 宽水可能需要把接缝带到下一段，不能再假设候选零号就是唯一终点。
            Path path = maximumCertifiedShore > 512 ? null : current[0];
            if (maximumCertifiedShore > 512) {
                for (int i = 0; i < count; i++) {
                    if (current[i] != null && terminalBetter(current[i], path)) path = current[i];
                }
            }
            if (path == null) return false;
            for (int i = LAST; i >= 0; i--, path = path.previous) {
                offsets[i] = path.offset;
                ground[i] = path.ground;
            }
            int terminal = Math.clamp(end, -EDGE, EDGE);
            if (maximumCertifiedShore > 512 && Math.abs(offsets[LAST] - terminal) <= TURN) {
                offsets[LAST] = terminal;
                ground[LAST] = heights[slot(terminal)];
                if (Math.abs(offsets[LAST - 1] - terminal) <= TURN
                        && Math.abs(offsets[LAST - 2] - terminal) <= TURN) {
                    seamFlat = true;
                    offsets[LAST - 1] = terminal;
                    offsets[LAST - 2] = terminal;
                }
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

    private boolean terminalBetter(Path candidate, Path current) {
        if (current == null) return true;
        if (candidate.conflicts != current.conflicts) return candidate.conflicts < current.conflicts;
        if (candidate.wet != current.wet) return candidate.wet < current.wet;
        if (candidate.longest != current.longest) return candidate.longest < current.longest;
        if (candidate.wings != current.wings) return candidate.wings < current.wings;
        int candidateDistance = Math.abs(candidate.offset - end);
        int currentDistance = Math.abs(current.offset - end);
        if (candidateDistance != currentDistance) return candidateDistance < currentDistance;
        return candidate.score > current.score;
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
        if (side != 0 || ++station <= LAST) return;
        spread(left);
        spread(right);
        routing = true;
        station = 0;
        prepareCandidates();
    }

    /** 每前进八格最多横移六格，保证转向斜率保持在墙体方向限制内。 */
    private static void spread(int[] shore) {
        for (int i = 1; i <= LAST; i++) shore[i] = Math.max(shore[i], shore[i - 1] - TURN);
        for (int i = LAST - 1; i >= 0; i--) shore[i] = Math.max(shore[i], shore[i + 1] - TURN);
    }

    private void prepareCandidates() {
        // 两端各保留十六格直段，锁定端楼朝向和相邻段切线。
        int from = Math.max(0, station - 2) * TURN;
        int to = Math.max(0, LAST - 2 - station) * TURN;
        int low = Math.max(start - from, end - to);
        int high = Math.min(start + from, end + to);
        // 已经找到干岸但段尾剩余距离不足以回到中轴时，不能把可行岸线裁掉，
        // 否则路线会在宽水边界被迫入水。允许已证实的横移带到下一段接缝，
        // 下一段会以这个实际接缝继续规划；没有干岸证据时仍使用原端点边界。
        int certifiedShore = Math.max(left[station], right[station]);
        if (maximumCertifiedShore > 512 && certifiedShore > 0) {
            certifiedShore = Math.max(certifiedShore, maximumCertifiedShore);
        }
        if (maximumCertifiedShore > 512 && certifiedShore > 0) {
            low = Math.min(low, -certifiedShore);
            high = Math.max(high, certifiedShore);
        }
        count = columnCount = 0;
        add(Math.clamp(end, low, high));
        for (int near : NEAR) add(Math.clamp(near, low, high));
        Path guide = guidingPath();
        if (maximumCertifiedShore > 512 && guide != null) {
            int target = preferredDryOffset(guide.offset);
            if (target != 0) {
                int delta = Math.clamp(target - guide.offset, -TURN, TURN);
                add(Math.clamp(guide.offset + delta, low, high));
            }
        }
        add(Math.clamp(-left[station], low, high));
        add(Math.clamp(right[station], low, high));
    }

    // 逐格区分横坐标；侧翼相隔四格，不能按六格转向额度压缩到同一个缓存槽。
    private static int slot(int offset) { return offset + EDGE; }

    private void add(int offset) {
        for (int i = 0; i < count; i++) if (candidates[i] == offset) return;
        if (count == candidates.length) return;
        candidates[count++] = offset;
        for (int across : CROSS) {
            int index = slot(offset + across);
            if (requested[index] == station + 1) continue;
            requested[index] = station + 1;
            columns[columnCount++] = offset + across;
        }
    }

    private Path bestArrival(int offset) {
        int center = slot(offset);
        int ground = heights[center];
        if (station == 0) return new Path(null, start, ground, 0, 0, 0, 0, 0, 0);
        int wetWings = 0;
        for (int i = 1; i < CROSS.length; i++) if (water[slot(offset + CROSS[i])]) wetWings++;
        Path best = null;
        for (var prior : previous) {
            if (prior == null || Math.abs(prior.offset - offset) > TURN) continue;
            int run = water[center] ? prior.run + 1 : 0;
            int bankTarget = maximumCertifiedShore > 512 ? preferredDryOffset(prior.offset) : 0;
            long bankPull = bankTarget == 0 ? 0 : -Math.abs((long) offset - bankTarget) * BANK_PULL_WEIGHT;
            var path = new Path(prior, offset, ground, prior.conflicts + (obstacles[center] ? 1 : 0),
                    prior.wet + (water[center] ? 1 : 0), run, Math.max(prior.longest, run),
                    prior.wings + wetWings, prior.score + terrainScore(prior, offset, ground) + bankPull);
            if (best == null || path.betterThan(best)) best = path;
        }
        return best;
    }

    private int preferredDryOffset(int priorOffset) {
        int leftTarget = left[station] > 0 ? -left[station] : 0;
        int rightTarget = right[station] > 0 ? right[station] : 0;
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
        int turn = Math.abs(offset - 2 * prior.offset + (prior.previous == null ? prior.offset : prior.previous.offset));
        return parameters.ridgeSlopeWeight() * Math.min(1024L, Math.abs(rise) * 256 / STEP)
                + parameters.ridgeAccumulatedSlopeWeight() * Math.max(0, rise) * 256 / STEP
                + parameters.ridgeTurnWeight() * (long) turn * 256 / STEP
                + parameters.ridgeDepartureWeight() * (long) Math.abs(offset) / 2;
    }

    private record Path(Path previous, int offset, int ground, int conflicts, int wet,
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
        if (u <= 0) return offsets[0] * 256L;
        if (u >= LAST * STEP) return offsets[LAST] * 256L;
        if (seamFlat && u >= LAST * STEP - 16) return offsets[LAST] * 256L;
        int i = u / STEP, t = u % STEP;
        long base = offsets[i] * 256L;
        if (t == 0) return base;
        int delta = offsets[i + 1] - offsets[i];
        if (delta == 0) return base;
        if (i == 0 || i >= LAST - 1) {
            return base + FixedMath.roundDiv((long) delta * t * 256, STEP);
        }
        if (Math.abs(delta) > 4) return base + FixedMath.roundDiv((long) delta * t * 256, STEP);
        int first = offsets[i] - offsets[i - 1] == delta ? delta : 0;
        int last = offsets[i + 2] - offsets[i + 1] == delta ? delta : 0;
        int rest = STEP - t;
        long cubic = (long) delta * t * t * (STEP + 2 * rest)
                + (long) first * t * rest * rest - (long) last * rest * t * t;
        return base + FixedMath.roundDiv(cubic * 256, STEP * STEP * STEP);
    }
}
