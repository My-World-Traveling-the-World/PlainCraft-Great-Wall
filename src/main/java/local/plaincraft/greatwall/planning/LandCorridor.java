package local.plaincraft.greatwall.planning;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.config.GreatWallConfig;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.GenerationConfig;

/**
 * 每八格复查中线和两翼。根据岸线及山口粗网提前横移，再用逐列实测的五点截面
 * 比较坡长、完整墙幅的填高和水域，沿可达路径回溯到两段共用的接缝。
 */
final class LandCorridor {
    private static final int STEP = 8;
    private static final int LAST = 2048 / STEP;
    private static final int TURN = 6;
    // 起点两翼各试一条山肩，最远横移 48 格，保持一段直线再收回，避免满舵直接反向。
    private static final int START_SHOULDER = 48;
    private static final int START_RETURN = 2 + 2 * (START_SHOULDER / TURN) + ImportedSiteGeometry.STRAIGHT / STEP;
    // 让路线在水面前按已证实的岸线提前横移。每格奖励保持低于硬障碍冲突，
    // 只改变候选顺序，不放宽转向上限和水体判定。
    private static final int BANK_PULL_WEIGHT = 128;
    private static final int WING = 8;
    static final int WALL_EDGE = 5;
    // 宽水绕行允许走出旧的 512 格侧向边界。这里只扩大可证据化的采样走廊，
    // 不改变水体判定，也不把缺证列直接当作可施工陆地。
    private static final int[] BANKS = {16, 24, 32, 48, 64, 96, 128, 160, 192, 224, 256, 320, 384, 448, 504,
            640, 696, 768, 832, 896, 960, 1024, 1152, 1280, 1536};
    private static final int[] NEAR = {0, -4, 4, -8, 8, -12, 12};
    private static final int[] GENTLE = {0, -4, 4};
    private static final int[] CROSS = {0, -WING, WING, -4, 4};
    private static final int[] SURVEY = {0, -WING, WING};
    private static final int EDGE = 1600;
    private final GreatWallConfig.Semantic parameters;
    private final int startQ8, endQ8, turnQ8;
    private final int[] left = new int[LAST + 1], right = new int[LAST + 1];
    private final int[] offsetsQ8 = new int[LAST + 1], ground = new int[LAST + 1];
    private final int[] candidates = new int[NEAR.length + 8];
    private Path[] previous = new Path[candidates.length], current = new Path[candidates.length];
    // 缓存键保留真实Q8横坐标，同一采样点才合并，不能把相邻小数列借作同一份地形。
    private final int[] columns = new int[candidates.length * (CROSS.length + 2)];
    private final Int2IntOpenHashMap columnIndexes = new Int2IntOpenHashMap();
    private final int[] heights = new int[columns.length];
    private final boolean[] obstacles = new boolean[columns.length], water = new boolean[columns.length];
    private final boolean[] ocean = new boolean[columns.length];
    private int station, probe, side, bank, count, columnCount;
    private int primaryColumns;
    private int maximumCertifiedShore;
    private boolean wetCenter, wetLeft, wetRight, routing;
    private int lowest = Integer.MAX_VALUE, highest = Integer.MIN_VALUE;
    private int lowerSlope = Integer.MAX_VALUE, upperSlope = Integer.MIN_VALUE;
    private boolean highFill;
    private TerrainBypass bypass;
    private final int firstStation, stationStride;
    private final boolean surveyOnly;
    private final boolean crossSeam;
    private final boolean contour;
    private final boolean narrowPasses;
    private final boolean levelStart;
    private final boolean preferLowlands;
    private final boolean[] mountain = new boolean[columns.length];
    private boolean exposed, openPlain;
    private int sweep;
    private boolean steepStart;
    private final int oceanLimitQ8;
    private final boolean[] gentle = new boolean[LAST + 1];

    LandCorridor(GreatWallConfig.Semantic parameters, int start, int end) {
        this(parameters, start, end, 0, 1);
    }

    /** 分片按截面交错取证，首轮确认岸线，次轮复核已确定的绕山和绕水候选。 */
    LandCorridor(GreatWallConfig.Semantic parameters, int start, int end, int firstStation, int stationStride) {
        this(parameters, start, end, firstStation, stationStride, false);
    }

    LandCorridor(GreatWallConfig.Semantic parameters, int start, int end, int firstStation, int stationStride,
            boolean crossSeam) {
        this(parameters, start, end, firstStation, stationStride, crossSeam, null, false);
    }

    LandCorridor(GreatWallConfig.Semantic parameters, int start, int end, int firstStation, int stationStride,
            GenerationConfig config, boolean firstSegment) {
        this(parameters, start, end, firstStation, stationStride, WallRecipeRules.groundedApproaches(config),
                config, firstSegment);
    }

    private LandCorridor(GreatWallConfig.Semantic parameters, int start, int end, int firstStation, int stationStride,
            boolean crossSeam, GenerationConfig config, boolean firstSegment) {
        this.parameters = parameters;
        this.crossSeam = crossSeam;
        this.contour = config != null && WallRecipeRules.contourRouting(config);
        this.narrowPasses = config != null && WallRecipeRules.narrowPassRouting(config);
        this.preferLowlands = config != null && WallRecipeRules.shoreRouting(config);
        this.levelStart = firstSegment && preferLowlands
                && WallRecipeRules.usesAuthoredTemplates(config.templateVersion());
        this.oceanLimitQ8 = config != null && WallRecipeRules.waterPassRouting(config)
                ? parameters.oceanBreakLengthBlocks() * 256 : 0;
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

    /** 岸线和山口一经确定就只读。分片各自保存游标，不能带走上一站的路径状态。 */
    static final class Guides {
        private final int[] left, right, bypass;
        private final boolean[] gentle;
        private final boolean steepStart, openPlain;
        private final int maximumCertifiedShore;

        private Guides(LandCorridor corridor) {
            left = corridor.left.clone();
            right = corridor.right.clone();
            gentle = corridor.gentle.clone();
            steepStart = corridor.steepStart;
            openPlain = corridor.openPlain;
            maximumCertifiedShore = corridor.maximumCertifiedShore;
            bypass = corridor.bypass == null ? null : new int[LAST + 1];
            if (bypass != null) {
                for (int i = 0; i <= LAST; i++) bypass[i] = corridor.bypass.guideQ8(i * STEP);
            }
        }
    }

    private Guides guides;

    boolean routing() { return routing; }
    Guides guides() { return new Guides(this); }

    void resumeRouting(Guides guides) {
        this.guides = guides;
        System.arraycopy(guides.left, 0, left, 0, left.length);
        System.arraycopy(guides.right, 0, right, 0, right.length);
        System.arraycopy(guides.gentle, 0, gentle, 0, gentle.length);
        steepStart = guides.steepStart;
        openPlain = guides.openPlain;
        maximumCertifiedShore = guides.maximumCertifiedShore;
        beginRouting();
    }

    boolean coarse() { return !routing && bypass != null; }
    void forEachPassProbe(java.util.function.BiConsumer<Integer, Integer> consumer) {
        if (coarse()) bypass.forEachProbe(consumer);
    }
    int along() { return coarse() ? bypass.along() : station * STEP; }
    int across() {
        if (coarse()) return bypass.across();
        if (routing) return Math.floorDiv(columns[probe], 256);
        return side == 0 ? SURVEY[probe] : side * BANKS[bank];
    }

    long acrossQ8() { return routing ? columns[probe] : across() * 256L; }

    boolean accept(int height, boolean obstacle, boolean wet) {
        return accept(height, obstacle, wet, false);
    }

    boolean accept(int height, boolean obstacle, boolean wet, boolean marine) {
        return accept(height, obstacle, wet, marine, false);
    }

    boolean accept(int height, boolean obstacle, boolean wet, boolean marine, boolean summit) {
        if (coarse()) {
            if (bypass.accept(height, obstacle, wet, summit)) beginRouting();
            return false;
        }
        if (!routing) {
            if (contour && !surveyOnly && side == 0) {
                // 首轮已查中线和两翼。平缓地带和同高水面只复核近线，岸线、断崖及转向处保留全部横移。
                if (probe == 0) {
                    exposed |= summit;
                    ground[station] = height;
                    gentle[station] = !obstacle;
                    if (levelStart && station < START_RETURN && !obstacle) {
                        int descent = Math.max(0, station * STEP - ImportedSiteGeometry.STRAIGHT) / 2;
                        steepStart |= ground[0] - height > descent + WallGrade.BASE_ALLOWANCE;
                    }
                } else {
                    gentle[station] &= !obstacle && wet == wetCenter && Math.abs(height - ground[station]) <= 2;
                }
            }
            if (!obstacle && !wet && side == 0) {
                lowest = Math.min(lowest, height);
                highest = Math.max(highest, height);
                lowerSlope = Math.min(lowerSlope, height);
                upperSlope = Math.max(upperSlope, height);
                highFill |= upperSlope - lowerSlope > 8;
            }
            survey(obstacle || wet);
            return surveyOnly && station > LAST;
        }
        heights[probe] = height;
        obstacles[probe] = obstacle;
        water[probe] = wet;
        ocean[probe] = marine;
        mountain[probe] = summit;
        if (++probe < columnCount) return false;
        if (crossSeam && probe == primaryColumns) {
            // 分片和顺序评分使用完全相同的追加条件。两侧分别检查，平地沿用原有五点。
            for (int i = 0; i < count; i++) {
                addColumn(wingColumn(candidates[i], -1));
                addColumn(wingColumn(candidates[i], 1));
            }
            if (probe < columnCount) return false;
        }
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
        // 每站扣除缓坡本可消化的两格高差，平缓起伏不会触发整段横向扩搜。
        if (lowest <= highest) {
            lowerSlope += STEP / 4;
            upperSlope -= STEP / 4;
        }
        station += stationStride;
        if (station <= LAST) return;
        if (surveyOnly) return;
        spread(left);
        spread(right);
        if (contour) {
            var stable = gentle.clone();
            for (int i = 0; i <= LAST; i++) {
                for (int j = Math.max(0, i - 3); j <= Math.min(LAST, i + 3); j++) {
                    if (!stable[j] || Math.abs(ground[j] - ground[i]) > Math.abs(j - i) * (STEP / 4)) {
                        gentle[i] = false;
                        break;
                    }
                }
            }
        }
        // 缓慢爬上宽阔山顶可能完全不触发填方。此时也比较轴线两侧的低地和鞍部。
        long relief = (long) highest - lowest;
        if ((highFill || relief > 64 || preferLowlands && (exposed || relief > 8))
                && Math.max(Math.abs(startQ8), Math.abs(endQ8)) <= 512 * 256) {
            bypass = new TerrainBypass(startQ8 / 256, endQ8 / 256, contour ? ground : null, narrowPasses, preferLowlands);
            return;
        }
        openPlain = preferLowlands && startQ8 == 0 && endQ8 == 0 && lowest <= highest && maximumCertifiedShore == 0;
        beginRouting();
    }

    private void beginRouting() {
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
        for (int near : gentle[station] ? GENTLE : NEAR) add(Math.clamp(near * 256, low, high));
        if (openPlain) {
            // 同等平缓时给长直段一条缓弧，起终点的 16 格平接线保持原切向。任何填高或碰撞照常扣分。
            double t = Math.clamp((station - 2) / (double) (LAST - 4), 0, 1);
            sweep = (int) Math.round(24 * 256 * (1 - StrictMath.cos(2 * StrictMath.PI * t)));
            add(sweep);
            add(-sweep);
        }
        if (steepStart && station < START_RETURN) {
            int shoulder = Math.min(START_SHOULDER * 256, Math.min(from, (START_RETURN - station) * turnQ8));
            add(Math.clamp(-shoulder, low, high));
            add(Math.clamp(shoulder, low, high));
        }
        if (crossSeam) {
            // 接缝两侧已核准的低地候选留到山肩之外。和原线同时打分，避免出缝十六格即被迫切回山体。
            int offset = station <= LAST / 2 ? startQ8 : endQ8;
            int distance = Math.min(station, LAST - station);
            int remaining = Math.abs(offset) - Math.max(0, distance - 96 / STEP) * turnQ8;
            if (remaining > 0 && Math.abs(offset) <= 512 * 256)
                add(Math.clamp(Integer.signum(offset) * remaining, low, high));
        }
        if (bypass != null) add(Math.clamp(bypass.guideQ8(along()), low, high));
        if (guides != null && guides.bypass != null) add(Math.clamp(guides.bypass[station], low, high));
        // 只有宽水引导依赖上一站的到达代价，保留到顺序评分时再精采。
        Path guide = !surveyOnly && maximumCertifiedShore > 512 ? guidingPath() : null;
        if (guide != null) {
            int target = preferredDryOffset(guide.offsetQ8);
            if (target != 0) {
                int delta = Math.clamp(target - guide.offsetQ8, -turnQ8, turnQ8);
                add(Math.clamp(guide.offsetQ8 + delta, low, high));
            }
        }
        add(Math.clamp(-left[station] * 256, low, high));
        add(Math.clamp(right[station] * 256, low, high));
        primaryColumns = columnCount;
    }

    private void add(int offset) {
        for (int i = 0; i < count; i++) if (candidates[i] == offset) return;
        candidates[count++] = offset;
        for (int across : CROSS) addColumn(offset + across * 256);
    }

    private void addColumn(int column) {
        if (columnIndexes.containsKey(column)) return;
        columnIndexes.put(column, columnCount);
        columns[columnCount++] = column;
    }

    /** 四格处仍是干地，但八格处已见水或台地时，实测第五格墙缘，区分岸上与半幅压水。 */
    private int wingColumn(int offset, int direction) {
        int inner = columnIndexes.get(offset + direction * 4 * 256);
        int outer = columnIndexes.get(offset + direction * WING * 256);
        if (!water[inner] && (water[outer]
                || Math.abs(heights[inner] - heights[outer]) > WallGrade.NORMAL_HEIGHT - WallGrade.BODY_HEIGHT))
            return offset + direction * WALL_EDGE * 256;
        return columns[outer];
    }

    private Path bestArrival(int offset) {
        int center = columnIndexes.get(offset);
        int ground = heights[center];
        int wetWings = 0, high = ground, low = ground;
        for (int i = 1; i < CROSS.length; i++) {
            int column = crossSeam && Math.abs(CROSS[i]) == WING
                    ? wingColumn(offset, Integer.signum(CROSS[i])) : offset + CROSS[i] * 256;
            int index = columnIndexes.get(column);
            if (water[index]) wetWings++;
            high = Math.max(high, heights[index]);
            low = Math.min(low, heights[index]);
        }
        int target = Math.max(ground, high - (WallGrade.NORMAL_HEIGHT - WallGrade.BODY_HEIGHT));
        long crest = 0;
        if (preferLowlands && !water[center]) {
            int shoulder = Math.max(heights[columnIndexes.get(offset - WING * 256)],
                    heights[columnIndexes.get(offset + WING * 256)]);
            crest = (mountain[center] ? 384 : 0) + Math.max(0L, (long) ground - shoulder - 1) * 192;
        }
        if (station == 0) return new Path(null, startQ8, ground, 0, 0, 0,
                ocean[center] ? STEP * 256 : 0, 0, target, 0);
        Path best = null;
        for (var prior : previous) {
            if (prior == null || Math.abs(prior.offsetQ8 - offset) > turnQ8) continue;
            int run = water[center] ? prior.run + 1 : 0;
            int bankTarget = oceanLimitQ8 == 0 && maximumCertifiedShore > 512 ? preferredDryOffset(prior.offsetQ8) : 0;
            long bankPull = bankTarget == 0 ? 0 : -Math.abs((long) offset - bankTarget) * BANK_PULL_WEIGHT / 256;
            int lengthQ8 = Math.toIntExact(FixedMath.hypotQ8(STEP * 256L, offset - prior.offsetQ8));
            int reach = lengthQ8 / (2 * 256);
            // 澄海楼出口的水平直墙不能用来消化高差。第三步斜出时，超出直墙的弧长仍可接坡。
            if (levelStart && station * STEP <= ImportedSiteGeometry.STRAIGHT) reach -= STEP / 2;
            int oceanRun = ocean[center] ? prior.oceanQ8 + lengthQ8 : 0;
            long waterCost = waterCost(prior, run, wetWings, oceanRun);
            int raised = Math.max(target, prior.raised - reach);
            long fill = fillCost(prior, raised, ground, reach) + platformCost(prior, target)
                    + (long) (high - low) * 96;
            var path = new Path(prior, offset, ground, prior.conflicts + (obstacles[center] ? 1 : 0),
                    run, Math.max(prior.longest, run), oceanRun,
                    prior.score + terrainScore(prior, offset, ground) + bankPull - fill - waterCost - crest,
                    raised, reach);
            if (best == null || path.betterThan(best)) best = path;
        }
        return best;
    }

    /** 只扣最长湿段本步新增的代价。八格水面约等于两格起伏，海面超过配置才重罚。 */
    private long waterCost(Path prior, int run, int wings, int oceanRun) {
        long growth = run > prior.longest ? (long) run * run - (long) prior.longest * prior.longest : 0;
        if (oceanLimitQ8 == 0) return (run > 0 ? 24_000 : 0) + 1_500L * wings + 8_000L * growth;
        long cost = (run > 0 ? 512 : 0) + 64L * wings + 8 * growth;
        if (oceanRun > oceanLimitQ8) cost += prior.oceanQ8 <= oceanLimitQ8 ? 1_000_000 : 24_000;
        return cost;
    }

    /** 楼址尚未冻结，逐窗估算两侧直墙压到同高所需的额外填高，优先保留可平接的缓坡。 */
    private static long platformCost(Path prior, int target) {
        int high = target, low = target;
        for (int length = STEP; prior != null && length <= 2 * ImportedSiteGeometry.STRAIGHT; length += STEP) {
            high = Math.max(high, prior.ground);
            low = Math.min(low, prior.ground);
            prior = prior.previous;
        }
        long extra = Math.max(0, high - low - (WallGrade.NORMAL_HEIGHT - WallGrade.BODY_HEIGHT));
        return 4 * extra * extra;
    }

    /** 新山峰会回抬谷地，除填方外逐段计入新连成的高墙，直到与原有包络相交。 */
    private static long fillCost(Path prior, int raised, int ground, int reach) {
        long cost = fillPenalty(raised - ground);
        int before = prior.raised;
        int after = raised - reach;
        boolean nextWasHigh = false, nextHigh = raised - ground > WallGrade.NORMAL_HEIGHT;
        for (Path p = prior; p != null; p = p.previous) {
            boolean wasHigh = before - p.ground > WallGrade.NORMAL_HEIGHT;
            boolean high = wasHigh || after - p.ground > WallGrade.NORMAL_HEIGHT;
            if (nextHigh && high && !(nextWasHigh && wasHigh)) cost += 4096;
            if (after <= before) break;
            cost += fillPenalty(after - p.ground) - fillPenalty(before - p.ground);
            if (p.previous == null) break;
            nextWasHigh = wasHigh;
            nextHigh = high;
            before = Math.max(before - p.reach, p.previous.raised);
            after -= p.reach;
        }
        return cost;
    }

    private static long fillPenalty(long excess) {
        return 256 * excess + 16 * excess * excess;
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
                + parameters.ridgeDepartureWeight() * (long) Math.abs(Math.abs(offset) - sweep) / 512;
    }

    private record Path(Path previous, int offsetQ8, int ground, int conflicts,
                        int run, int longest, int oceanQ8, long score, int raised, int reach) {
        boolean betterThan(Path other) {
            if (conflicts != other.conflicts) return conflicts < other.conflicts;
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
