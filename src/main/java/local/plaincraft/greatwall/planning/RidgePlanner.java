package local.plaincraft.greatwall.planning;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import local.plaincraft.greatwall.config.GreatWallConfig;
import local.plaincraft.greatwall.geometry.ArcLength;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;
import local.plaincraft.greatwall.terrain.WaterBiome;
import local.plaincraft.greatwall.terrain.MountainTerrain;

/** 沿冻结主轴与相邻岸线证据确定可达接缝，各段的采样分片只控制让出执行权的时机。 */
public final class RidgePlanner {
    private static final List<Integer> DELTAS = List.of(-12, -8, -4, 0, 4, 8, 12);
    private static final List<Point2q> OFFSETS = List.of(new Point2q(0, 0), new Point2q(48, 0),
            new Point2q(-48, 0), new Point2q(0, 48), new Point2q(0, -48),
            new Point2q(32, 32), new Point2q(32, -32), new Point2q(-32, 32), new Point2q(-32, -32));
    private static final String ZERO = "0".repeat(64);
    private static final double MAX_LATERAL_RATIO = StrictMath.tan(StrictMath.toRadians(40));
    private static final int[] SEAM_OFFSETS = {0, -16, 16, -32, 32, -64, 64};
    private final WorldRecipe recipe;
    private final GreatWallConfig.Semantic parameters;
    private final AnchorField anchors;
    private final ReferenceColumnMemo referenceColumns;
    private final boolean gentle;
    private final boolean landFirst;
    private final boolean grounded;
    private final int oceanLimit;
    private volatile StructureObstacleIndex obstacles;

    public RidgePlanner(WorldRecipe recipe, AnchorField anchors) {
        this(recipe, anchors, GreatWallConfig.parameters());
    }

    public RidgePlanner(WorldRecipe recipe, AnchorField anchors, GreatWallConfig.Semantic parameters) {
        this(recipe, anchors, parameters, null);
    }

    RidgePlanner(WorldRecipe recipe, AnchorField anchors, GreatWallConfig.Semantic parameters,
                 ReferenceColumnMemo referenceColumns) {
        this.referenceColumns = referenceColumns;
        this.recipe = Objects.requireNonNull(recipe, "recipe");
        this.parameters = Objects.requireNonNull(parameters, "parameters");
        this.obstacles = StructureObstacleIndex.empty(StructureObstacleIndex.ENDPOINT_MARGIN);
        this.anchors = Objects.requireNonNull(anchors, "anchors");
        this.gentle = recipe.config().templateVersion() >= WallRecipeRules.INTACT;
        this.landFirst = WallRecipeRules.landFirst(recipe.config());
        this.grounded = WallRecipeRules.groundedApproaches(recipe.config());
        this.oceanLimit = WallRecipeRules.waterPassRouting(recipe.config()) ? parameters.oceanBreakLengthBlocks() : 0;
        if (recipe.config().columnBudget() != 150000 || recipe.config().corridorHalfWidth() != 512) {
            throw new IllegalArgumentException("requires frozen 150000/512 budget and corridor");
        }
    }

    /** 整体发布走廊结构扫描结果，段内复用同一份索引。 */
    public void setObstacles(StructureObstacleIndex index) {
        this.obstacles = Objects.requireNonNull(index, "index");
    }

    public Cursor begin(SegmentKey key, NaturalTerrainOracle oracle) {
        if (!key.recipeHash().equals(recipe.recipeHash()) || !key.dimension().equals(recipe.dimension())) {
            throw new WallFailure(FailureCode.RECIPE_MISMATCH, "route key differs from frozen recipe");
        }
        if (!oracle.fingerprint().equals(recipe.terrainHash())) {
            throw new WallFailure(FailureCode.RECIPE_MISMATCH, "oracle fingerprint differs from recipe");
        }
        var cursor = new Cursor(key, oracle, obstacles);
        cursor.first = anchors.at(key.index()); cursor.last = anchors.at(Math.addExact(key.index(), 1));
        cursor.controls.add(0L);
        return cursor;
    }

    public WorkState advance(Cursor c, int primitiveLimit) {
        return advance(c, primitiveLimit, 5);
    }

    /** 到达阶段边界后归还通道。只有不可变的天然列和接缝可以跨通道，游标始终原地结束。 */
    private WorkState advance(Cursor c, int primitiveLimit, int untilPhase) {
        if (primitiveLimit < 1 || primitiveLimit > 4096) throw new IllegalArgumentException("primitive limit 1..4096");
        c.claimOwner();
        for (int op = 0; op < primitiveLimit && !c.done() && c.phase < untilPhase; op++) {
            if (Thread.currentThread().isInterrupted()) throw new WallFailure(FailureCode.CLOSED, "route interrupted");
            switch (c.phase) {
                case 0 -> boundaryStep(c);
                case 1 -> { if (landFirst) landStep(c); else searchStep(c); }
                case 2 -> prepareCurve(c);
                case 3 -> emitPoint(c);
                case 4 -> publish(c);
                default -> throw new IllegalStateException("unknown route phase");
            }
        }
        return c.done() || c.phase >= untilPhase ? WorkState.DONE : WorkState.MORE;
    }

    record SurveyStart(SegmentKey key, StructureObstacleIndex obstacles, Boundary start, Boundary end,
            int startOffset, int endOffset, int searchColumns, int boundaryColumns,
            Map<ColumnKey, ColumnSample> evidence, LandCorridor.Guides guides) {
        SurveyStart withSurvey(List<Map<ColumnKey, ColumnSample>> stripes) {
            var merged = new HashMap<>(evidence);
            for (var stripe : stripes) merged.putAll(stripe);
            return new SurveyStart(key, obstacles, start, end, startOffset, endOffset, searchColumns,
                    boundaryColumns, java.util.Collections.unmodifiableMap(merged), guides);
        }
    }

    boolean advanceBoundary(Cursor c, int limit) { return advance(c, limit, 1) == WorkState.DONE; }
    boolean advanceSurvey(Cursor c, int limit) { return advance(c, limit, 3) == WorkState.DONE; }

    SurveyStart boundary(Cursor c) {
        return new SurveyStart(c.key, c.obstacles, c.start, c.end, c.startOffset, c.seamOffset,
                c.searchColumns, c.boundaryColumns, Map.copyOf(c.ownerCache), null);
    }

    /** 复用首轮实测列推导整段岸线，只有中线起伏明显时需要低成本山口粗网。 */
    boolean advanceGuides(Cursor c, int limit) {
        c.claimOwner();
        for (int i = 0; i < limit && !c.corridor.routing() && !c.corridor.coarse(); i++) {
            if (Thread.currentThread().isInterrupted()) throw new WallFailure(FailureCode.CLOSED, "route interrupted");
            landStep(c);
        }
        return c.corridor.routing() || c.corridor.coarse();
    }

    /** 山口只并发读取固定坐标。原通道交出不含采样游标的走廊，归并线程独占逐排选路。 */
    record PassGrid(SurveyStart start, LandCorridor corridor, int searchColumns,
                    List<Point2q> points, PassSample[] samples) {
        SurveyStart finish() {
            int columns = searchColumns;
            for (PassSample sample : samples) {
                if (sample != PassSample.OUTSIDE) columns++;
                sample.apply(corridor);
            }
            return new SurveyStart(start.key, start.obstacles, start.start, start.end, start.startOffset,
                    start.endOffset, columns, start.boundaryColumns, start.evidence, corridor.guides());
        }
    }

    PassGrid passGrid(SurveyStart start, Cursor c) {
        var points = new ArrayList<Point2q>();
        c.corridor.forEachPassProbe((along, across) -> points.add(position(c, along * 256, across * 256L)));
        return new PassGrid(start, c.corridor, c.searchColumns, List.copyOf(points), new PassSample[points.size()]);
    }

    record PassSample(int surface, boolean blocked, boolean wet, boolean summit) {
        static final PassSample OUTSIDE = new PassSample(0, true, true, false);

        void apply(LandCorridor corridor) { corridor.accept(surface, blocked, wet, false, summit); }
    }

    /** 密度网只提名山口，不进入后续墙幅的实测列缓存。串行和分片使用相同的群系、水面和障碍判断。 */
    PassSample passSample(Cursor c, Point2q point) {
        c.claimOwner();
        if (!inside(point)) return PassSample.OUTSIDE;
        if (c.column == null) {
            c.searchColumns++;
            c.logicalColumns++;
            c.column = c.oracle.begin(FixedMath.floorBlock(point.xQ8()), FixedMath.floorBlock(point.zQ8()),
                    SampleKind.COARSE);
            return null;
        }
        if (!c.column.done()) { c.oracle.advance(c.column, 1); return null; }
        var sample = c.oracle.finish(c.column);
        c.column = null;
        int ground = sample.groundTopY();
        boolean wet = sample.waterTopY().isPresent() || WaterBiome.from(sample.biomeKey()) != WaterBiome.LAND;
        int surface = oceanLimit > 0 && wet ? c.oracle.estimatedWaterSurface(sample) : ground;
        return new PassSample(surface, sample.upperCensored() || blocked(c, point, ground), wet,
                WallRecipeRules.shoreRouting(recipe.config()) && MountainTerrain.exposed(sample.biomeKey()));
    }

    /** 分片只查确定会用到的列。合并后再从站零逐步评分，保留原接缝、逻辑列计数和相同的选线顺序。 */
    Cursor resume(SurveyStart start, NaturalTerrainOracle oracle, int firstStation, int stride) {
        Cursor c = new Cursor(start.key, oracle, start.obstacles);
        c.phase = 1;
        c.start = start.start;
        c.end = start.end;
        c.corridor = corridor(c, start.startOffset, start.endOffset, firstStation, stride);
        if (start.guides != null) c.corridor.resumeRouting(start.guides);
        c.searchColumns = start.searchColumns;
        c.boundaryColumns = start.boundaryColumns;
        c.logicalColumns = c.searchColumns + c.boundaryColumns;
        c.seamColumns = start.evidence;
        return c;
    }

    private LandCorridor corridor(Cursor c, int start, int end, int firstStation, int stride) {
        return new LandCorridor(parameters, start, end, firstStation, stride, recipe.config(), c.key.index() == 0);
    }

    public RouteShape finish(Cursor cursor) {
        if (!cursor.done()) throw new IllegalStateException("route is incomplete");
        return cursor.completed;
    }

    /** 失败任务在原通道归还未完成列，后续路段可以继续使用该通道。 */
    public void abandon(Cursor cursor) {
        if (cursor != null && cursor.column != null) {
            cursor.oracle.abandon(cursor.column);
            cursor.column = null;
        }
    }

    private void boundaryStep(Cursor c) {
        var anchor = c.boundaryIndex == 0 ? c.first : c.last;
        if (landFirst && anchor.index() > 0 && c.seamProbe == 0 && !c.seamChosen) {
            chooseSeam(c, anchor);
            return;
        }
        int offset = gentle ? SEAM_OFFSETS[c.seamProbe] : 0;
        Point2q point = anchor.point();
        if (c.column == null && offset != 0) {
            // 左右段都从同一轴上取缝两侧的高点，各自独立调度也会得到同一个接缝高度。
            long u = anchor.index() * 2048L + offset;
            if (u < 0) {
                c.seamProbe++;
                return;
            }
            try {
                point = shift(anchors.carrier(u / 2048, (int) (u % 2048) * 256), c.seamOffset * 256L);
            } catch (WallFailure outside) {
                if (outside.code() != FailureCode.OUT_OF_BOUNDS) throw outside;
                if (++c.seamProbe == SEAM_OFFSETS.length) finishBoundary(c, anchor);
                return;
            }
        }
        ColumnSample sample = c.column == null ? beginSample(c, point, offset == 0) : continueSample(c);
        if (sample == null) return;
        if (offset == 0) {
            c.seamGround = sample.groundTopY();
            c.seamWalkY = WallRecipeRules.terrainFollowing(recipe.config())
                    ? WallGrade.center(sample, grounded) : Math.addExact(c.seamGround, 20);
        } else if (WallRecipeRules.terrainFollowing(recipe.config())) {
            c.seamWalkY = Math.max(c.seamWalkY, WallGrade.center(sample, grounded) - Math.abs(offset) / 2);
        } else {
            // 接缝和段内使用同一缓坡，避免边界预留的抬升距离只有实际所需的一半。
            c.seamWalkY = Math.max(c.seamWalkY, sample.groundTopY() + 20 - Math.abs(offset) / 4);
        }
        if (!gentle || ++c.seamProbe == SEAM_OFFSETS.length) finishBoundary(c, anchor);
    }

    private void finishBoundary(Cursor c, Anchor anchor) {
        int y = gentle ? Math.min(c.seamWalkY, recipe.bounds().maxYExclusive() - 3) : c.seamWalkY;
        String identity = DeterministicHash.sha256((recipe.recipeHash() + ":boundary:" + anchor.index()
                + ":" + anchor.point().xQ8() + ":" + anchor.point().zQ8() + ":" + y).getBytes(StandardCharsets.UTF_8));
        var boundary = new Boundary(anchor.index(), anchor.point(), y, identity);
        c.seamProbe = 0;
        if (c.boundaryIndex++ == 0) {
            c.start = boundary;
            c.previousHeight = c.seamGround;
            c.startOffset = c.seamOffset;
            c.seamOffset = 0;
            c.seamChosen = false;
        } else {
            c.end = boundary;
            if (landFirst) c.corridor = corridor(c, c.startOffset, c.seamOffset, 0, 1);
            c.phase = 1;
            c.step = 1;
        }
    }

    private void chooseSeam(Cursor c, Anchor anchor) {
        if (c.seam == null) c.seam = new SharedLandSeam(anchor.index(), c.seamEvidence, index -> {
            try {
                anchors.at(index);
                return true;
            } catch (WallFailure outside) {
                if (outside.code() != FailureCode.OUT_OF_BOUNDS) throw outside;
                return false;
            }
        }, grounded, WallRecipeRules.contourRouting(recipe.config()), oceanLimit);
        if (c.seam.done()) {
            finishSeam(c, anchor);
            return;
        }
        long u = c.seam.boundary() * 2048 + c.seam.along();
        var point = AnchorField.onAxis(recipe.axis(), u * 256, c.seam.across() * 256L);
        boolean blocked = !inside(point);
        boolean wet = false;
        boolean ocean = false;
        int ground = c.previousHeight;
        if (!blocked) {
            var sample = c.column == null ? beginSample(c, point, false) : continueSample(c);
            if (sample == null) return;
            ground = sample.waterTopY().orElse(sample.groundTopY());
            blocked = blocked(c, point, sample.groundTopY());
            wet = wet(sample);
            if (oceanLimit > 0) {
                blocked |= sample.upperCensored() || sample.quality() != Quality.REFERENCE;
                ocean = wet && WaterBiome.from(sample.biomeKey()) == WaterBiome.OCEAN;
            }
        }
        c.seam.accept(ground, blocked, wet, ocean);
        if (c.seam.done()) finishSeam(c, anchor);
    }

    private void finishSeam(Cursor c, Anchor anchor) {
        c.seamOffset = c.seam.result();
        var chosen = new Anchor(anchor.index(), shift(anchor.point(), c.seamOffset * 256L), c.seamOffset * 256L, 0);
        if (c.boundaryIndex == 0) c.first = chosen;
        else c.last = chosen;
        c.seam = null;
        c.seamChosen = true;
    }

    private void landStep(Cursor c) {
        if (c.column == null) c.sampleCenter = position(c, c.corridor.along() * 256, c.corridor.acrossQ8());
        var point = c.sampleCenter;
        if (c.corridor.coarse()) {
            var sample = passSample(c, point);
            if (sample != null) sample.apply(c.corridor);
            return;
        }
        if (!inside(point)) {
            if (c.corridor.accept(0, true, true)) c.phase = 3;
            return;
        }
        var sample = c.column == null ? beginSample(c, point, false) : continueSample(c);
        if (sample == null) return;
        int height = sample.groundTopY();
        boolean ocean = oceanLimit > 0 && sample.waterTopY().isPresent()
                && WaterBiome.from(sample.biomeKey()) == WaterBiome.OCEAN;
        if (c.corridor.accept(sample.waterTopY().orElse(height), sample.upperCensored()
                || sample.quality() != Quality.REFERENCE || blocked(c, point, height), wet(sample), ocean,
                WallRecipeRules.shoreRouting(recipe.config()) && MountainTerrain.exposed(sample.biomeKey()))) {
            c.phase = 3;
        }
    }

    private static boolean wet(ColumnSample sample) {
        return sample.waterTopY().isPresent() || sample.upperCensored() || sample.quality() != Quality.REFERENCE;
    }

    private static boolean blocked(Cursor c, Point2q point, int height) {
        return c.obstacles.blocked(point.xQ8(), point.zQ8(), height - 30, height + 30);
    }

    /** 逐截面比较山脊走向，随剩余预算缩短前瞻。 */
    private void searchStep(Cursor c) {
        if (c.step > 128) { c.phase = 2; return; }
        if (c.searchColumns >= 120000 && c.column == null) {
            c.controls.add(0L); c.previousOffsetQ8 = 0; c.previousDeltaQ8 = 0; c.degradation = 3; c.step++; return;
        }
        if (!c.candidateActive) {
            if (c.candidate == DELTAS.size()) { finishStep(c); return; }
            int delta = DELTAS.get(c.candidate);
            if (c.searchColumns >= 100000 && Math.abs(delta) > 4 || Math.abs(delta * 256L - c.previousDeltaQ8) > 8 * 256L) {
                c.candidate++; return;
            }
            // 单列截面成本较低，可向前多比较三个截面。
            c.lookaheadLimit = c.searchColumns < 60000 ? (gentle ? 6 : 3) : 1;
            c.degradation = Math.max(c.degradation, c.searchColumns < 60000 ? 0 : c.searchColumns < 100000 ? 1 : 2);
            c.lookaheadLimit = Math.min(c.lookaheadLimit, 129 - c.step);
            c.candidateOffset = c.previousOffsetQ8 + delta * 256L;
            if (Math.abs(c.candidateOffset) > 512 * 256L
                    || Math.abs(c.candidateOffset) > (2048 - c.step * 16) * 512L
                    || Math.abs(delta) > (129 - c.step) * 8) { c.candidate++; return; }
            c.lookahead = 0; c.sampleIndex = 0; c.candidateScore = 0; c.candidatePreviousHeight = c.previousHeight;
            c.candidateClimb = 0;
            c.candidateActive = true;
        }
        int u = (c.step + c.lookahead) * 16;
        long rawOffset = c.candidateOffset + c.lookahead * DELTAS.get(c.candidate) * 256L;
        if (Math.abs(rawOffset) > 512 * 256L) { rejectCandidate(c); return; }
        try {
            ColumnSample value;
            if (c.column != null) {
                value = continueSample(c);
            } else {
                // 同一截面的中线、朝向及建筑净距只算一次。侧列和后续采样分片沿用该截面。
                if (c.sampleIndex == 0) {
                    var center = position(c, u * 256, tapered(rawOffset, u));
                    Point2q prior = c.lookahead == 0
                            ? position(c, (c.step - 1) * 16 * 256, c.controls.getLast()) : c.lookaheadPoint;
                    if (!heading(prior, center) || blocked(c, center, c.previousHeight)) { rejectCandidate(c); return; }
                    c.sampleCenter = center;
                }
                var point = probePoint(c.sampleCenter, c.sampleIndex);
                if (!inside(point)) { rejectCandidate(c); return; }
                value = beginSample(c, point, false);
            }
            if (value == null) return;
            c.samples[c.sampleIndex++] = value;
        } catch (WallFailure failure) {
            if (failure.code() != FailureCode.OUT_OF_BOUNDS) throw failure;
            if (c.column != null) {
                c.oracle.abandon(c.column);
                c.column = null;
            }
            rejectCandidate(c); return;
        }
        int sampleCount = gentle ? 1 : 9;
        if (c.sampleIndex != sampleCount) return;
        var h = c.samples[0];
        long slope = Math.min(1024, Math.abs((long) h.groundTopY() - c.candidatePreviousHeight) * 256 / 16);
        // 前瞻累计爬升只计上坡，单步高差同时计入上坡和下坡。
        long climbDelta = h.groundTopY() - c.candidatePreviousHeight;
        if (climbDelta > 0) c.candidateClimb += climbDelta * 256 / 16;
        long turn = Math.abs(DELTAS.get(c.candidate) * 256L - c.previousDeltaQ8) / 16;
        long wet = h.waterTopY().isPresent() || h.upperCensored() ? 256 : 0;
        long departure = Math.abs(rawOffset) / 512;
        var cfg = parameters;
        long score = cfg.ridgeSlopeWeight() * slope
                + cfg.ridgeAccumulatedSlopeWeight() * c.candidateClimb
                + cfg.ridgeTurnWeight() * turn
                - 8L * wet * (gentle ? 2 : 1)
                + cfg.ridgeDepartureWeight() * departure;
        if (!gentle) score += legacySummitScore(c, h);
        c.candidateScore += score * (c.lookahead == 0 ? 4 : c.lookahead == 1 ? 2 : 1);
        if (c.lookahead == 0) c.candidateFirstHeight = h.groundTopY();
        c.candidatePreviousHeight = h.groundTopY(); c.lookaheadPoint = c.sampleCenter;
        if (++c.lookahead < c.lookaheadLimit) { c.sampleIndex = 0; return; }
        if (c.candidateScore > c.bestScore) {
            c.bestScore = c.candidateScore; c.bestCandidate = c.candidate;
            c.bestHeight = c.candidateFirstHeight; c.bestOffset = c.candidateOffset;
        }
        rejectCandidate(c);
    }

    /** 第一版对照路线沿用原先的山顶宽度、突出度和不对称评分。 */
    private static long legacySummitScore(Cursor c, ColumnSample h) {
        long ridge = Math.clamp(Math.floorDiv((2L * h.groundTopY() - c.samples[3].groundTopY() - c.samples[4].groundTopY()) * 256, 96), -256, 256);
        long sum = 0; for (int i = 1; i < 9; i++) sum += c.samples[i].groundTopY();
        long prominence = Math.clamp(Math.floorDiv((8L * h.groundTopY() - sum) * 256, 8 * 48), -256, 256);
        long centreLift = Math.abs(ridge);
        long summit = (centreLift <= 2 ? 3 : -6) * centreLift;
        long asymmetry = Math.abs(c.samples[3].groundTopY() - c.samples[4].groundTopY());
        return 4 * ridge + 2 * prominence + summit - 3 * asymmetry;
    }

    private static void rejectCandidate(Cursor c) { c.candidateActive = false; c.candidate++; }

    private static void finishStep(Cursor c) {
        if (c.bestCandidate < 0) { c.previousOffsetQ8 = 0; c.previousDeltaQ8 = 0; c.degradation = Math.max(c.degradation, 1); }
        else {
            c.previousOffsetQ8 = c.bestOffset; c.previousDeltaQ8 = DELTAS.get(c.bestCandidate) * 256L;
            c.previousHeight = c.bestHeight;
        }
        c.controls.add(tapered(c.previousOffsetQ8, c.step * 16));
        c.step++; c.candidate = 0; c.bestCandidate = -1; c.bestScore = Long.MIN_VALUE;
    }

    private Point2q probePoint(Point2q center, int index) {
        if (index == 0) return center;
        var offset = OFFSETS.get(index);
        var axis = recipe.axis();
        long dx = FixedMath.mulDiv(offset.xQ8() * 256, axis.exQ30(), 1L << 30)
                - FixedMath.mulDiv(offset.zQ8() * 256, axis.ezQ30(), 1L << 30);
        long dz = FixedMath.mulDiv(offset.xQ8() * 256, axis.ezQ30(), 1L << 30)
                + FixedMath.mulDiv(offset.zQ8() * 256, axis.exQ30(), 1L << 30);
        return new Point2q(center.xQ8() + dx, center.zQ8() + dz);
    }

    record ColumnKey(int x, int z) {}

    /** 优先用本分片和接缝证据，再借相邻窗口的完整列。命中仍计入逻辑列数，避免改变选线预算。 */
    private ColumnSample beginSample(Cursor c, Point2q point, boolean boundary) {
        if (boundary) c.boundaryColumns++; else c.searchColumns++;
        c.logicalColumns++;
        var key = new ColumnKey(FixedMath.floorBlock(point.xQ8()), FixedMath.floorBlock(point.zQ8()));
        ColumnSample cached = c.ownerCache.get(key);
        if (cached == null) cached = c.seamColumns.get(key);
        if (cached != null) return cached;
        if (referenceColumns != null) {
            cached = referenceColumns.surveyed(FineSampleCache.pack(key.x(), key.z()));
            if (cached != null) {
                c.ownerCache.put(key, cached);
                return cached;
            }
        }
        c.columnKey = key;
        c.column = c.oracle.beginRoute(key.x(), key.z());
        return null;
    }

    private ColumnSample continueSample(Cursor c) {
        if (!c.column.done()) { c.oracle.advance(c.column, 1); return null; }
        var result = c.oracle.finish(c.column);
        c.column = null;
        c.ownerCache.put(c.columnKey, result);
        if (referenceColumns != null) {
            referenceColumns.rememberSurvey(FineSampleCache.pack(c.columnKey.x(), c.columnKey.z()), result);
        }
        return result;
    }

    private static long tapered(long residual, int u) {
        if (u <= 16 || u >= 2032) return 0;
        if (u <= 1792) return residual;
        return FixedMath.mulDiv(residual, 65536 - FixedMath.smoothQ16((u - 1792) * 256), 65536);
    }

    private Point2q position(Cursor c, int uQ8, long residual) {
        var p = c.carrierCache.computeIfAbsent(uQ8, u -> anchors.carrier(c.key.index(), u));
        return shift(p, residual);
    }

    private Point2q shift(Point2q p, long residual) {
        if (residual == 0) return p;
        return new Point2q(p.xQ8() - FixedMath.mulDiv(residual, recipe.axis().ezQ30(), 1L << 30),
                p.zQ8() + FixedMath.mulDiv(residual, recipe.axis().exQ30(), 1L << 30));
    }

    private boolean inside(Point2q p) {
        long bound = recipe.bounds().horizontalLimit() * 256L;
        return p.xQ8() >= -bound && p.xQ8() <= bound && p.zQ8() >= -bound && p.zQ8() <= bound;
    }

    private boolean heading(Point2q a, Point2q b) {
        long dx = b.xQ8() - a.xQ8(), dz = b.zQ8() - a.zQ8();
        double forward = dx * (double) recipe.axis().exQ30() + dz * (double) recipe.axis().ezQ30();
        double side = -dx * (double) recipe.axis().ezQ30() + dz * (double) recipe.axis().exQ30();
        return forward > 0 && StrictMath.abs(side) <= forward * MAX_LATERAL_RATIO;
    }

    private void prepareCurve(Cursor c) {
        // 切线按一个 16 格区间的横向位移表示。
        if (c.curveIndex == 0) {
            c.tangents = new long[129];
            for (int i = 1; i < 128; i++) c.tangents[i] = FixedMath.roundDiv(c.controls.get(i + 1) - c.controls.get(i - 1), 2);
            c.tangents[1] = 0;
            c.tangents[127] = 0;
        }
        int i = c.curveIndex;
        double a = 2 * c.controls.get(i) - 2 * c.controls.get(i + 1) + c.tangents[i] + c.tangents[i + 1];
        double b = -3 * c.controls.get(i) + 3 * c.controls.get(i + 1) - 2 * c.tangents[i] - c.tangents[i + 1];
        if (extreme(a, b, c.tangents[i], c.controls.get(i)) > 512 * 256) {
            c.tangents[i] = 0; c.tangents[i + 1] = 0;
        }
        if (++c.curveIndex == 128) {
            // 相邻区间共享切线，全部限幅后再复查朝向。
            for (int e = 0; e < 128; e++) {
                if (!analyticHeading(c, e)) { c.fallback = true; c.degradation = 3; break; }
            }
            c.phase = 3;
        }
    }

    private static double extreme(double a, double b, double d, double e) {
        double max = StrictMath.max(StrictMath.abs(e), StrictMath.abs(a + b + d + e));
        if (a == 0) return b == 0 ? max : extremeAt(max, -d / (2 * b), a, b, d, e);
        double discriminant = 4 * b * b - 12 * a * d;
        if (discriminant < 0) return max;
        double root = StrictMath.sqrt(discriminant);
        return extremeAt(extremeAt(max, (-2 * b - root) / (6 * a), a, b, d, e), (-2 * b + root) / (6 * a), a, b, d, e);
    }

    private static double extremeAt(double max, double t, double a, double b, double d, double e) {
        return t > 0 && t < 1 ? StrictMath.max(max, StrictMath.abs(((a * t + b) * t + d) * t + e)) : max;
    }

    private boolean analyticHeading(Cursor c, int edge) {
        double b0 = c.first.lateralQ8(), b1 = c.last.lateralQ8();
        double m0 = c.first.tangentQ24() * (2048.0 * 256 / (1 << 24));
        double m1 = c.last.tangentQ24() * (2048.0 * 256 / (1 << 24));
        double a = 2 * b0 - 2 * b1 + m0 + m1, b = -3 * b0 + 3 * b1 - 2 * m0 - m1;
        double t = edge / 128.0;
        double ra = 2 * c.controls.get(edge) - 2 * c.controls.get(edge + 1) + c.tangents[edge] + c.tangents[edge + 1];
        double rb = -3 * c.controls.get(edge) + 3 * c.controls.get(edge + 1) - 2 * c.tangents[edge] - c.tangents[edge + 1];
        double qa = 3 * a / (128 * 128 * 2048.0) + 3 * ra / 16;
        double qb = (6 * a * t + 2 * b) / (128 * 2048.0) + 2 * rb / 16;
        double qc = (3 * a * t * t + 2 * b * t + m0) / 2048 + c.tangents[edge] / 16.0;
        double max = StrictMath.max(StrictMath.abs(qc), StrictMath.abs(qa + qb + qc));
        double root = qa == 0 ? -1 : -qb / (2 * qa);
        if (root > 0 && root < 1) max = StrictMath.max(max, StrictMath.abs((qa * root + qb) * root + qc));
        return max <= 256 * MAX_LATERAL_RATIO;
    }

    private void emitPoint(Cursor c) {
        int u = c.points.size();
        long residual = 0;
        if (landFirst) residual = c.corridor.offsetQ8(u);
        else if (!c.fallback && u > 0 && u < 2048) {
            int edge = u / 16, t = u % 16;
            long t2 = (long) t * t, t3 = t2 * t;
            residual = FixedMath.roundDiv((2 * t3 - 48 * t2 + 4096) * c.controls.get(edge)
                    + (t3 - 32 * t2 + 256 * t) * c.tangents[edge]
                    + (-2 * t3 + 48 * t2) * c.controls.get(edge + 1)
                    + (t3 - 16 * t2) * c.tangents[edge + 1], 4096);
        }
        if (!landFirst && Math.abs(residual) > 512L * 256) {
            c.fallback = true; c.degradation = 3; c.points.clear(); return;
        }
        Point2q point = position(c, u * 256, residual);
        if (!inside(point)) throw new WallFailure(FailureCode.OUT_OF_BOUNDS, "route leaves frozen bounds");
        int ground = landFirst ? c.corridor.groundAt(u) : c.previousHeight;
        if (!c.fallback && blocked(c, point, ground)) {
            // 控制点间仍可能擦到建筑。已挑出的最少冲突路线保留接缝，交给落地阶段逐格裁决。
            if (landFirst) c.degradation = 1;
            else {
                c.fallback = true; c.degradation = 3; c.points.clear(); return;
            }
        }
        if (!c.points.isEmpty() && !heading(c.points.getLast(), point)) {
            if (landFirst || c.fallback) throw new WallFailure(FailureCode.INVALID_RESOURCE, "carrier chord violates heading");
            c.fallback = true; c.degradation = 3; c.points.clear(); return;
        }
        c.points.add(point);
        if (u == 2048) c.phase = 4;
    }

    private static void publish(Cursor c) {
        var lengths = ArcLength.accumulate(c.points);
        var value = new RouteShape(c.key, c.points, lengths, c.start, c.end, c.searchColumns, c.boundaryColumns, c.degradation, ZERO);
        c.completed = new RouteShape(c.key, c.points, lengths, c.start, c.end, c.searchColumns, c.boundaryColumns,
                c.degradation, DeterministicHash.sha256(CanonicalCodec.route(value)));
        c.ownerCache.clear();
        c.carrierCache.clear();
    }

    public static final class Cursor {
        private final SegmentKey key;
        private final NaturalTerrainOracle oracle;
        private final StructureObstacleIndex obstacles;
        private SharedLandSeam seam;
        private LandCorridor corridor;
        private int startOffset, seamOffset;
        private boolean seamChosen;
        private Thread owner;
        private int phase, step, candidate, lookahead, sampleIndex, logicalColumns, searchColumns, boundaryColumns;
        private int boundaryIndex, seamProbe, seamGround, seamWalkY;
        private int degradation, lookaheadLimit, bestCandidate = -1, previousHeight, candidatePreviousHeight;
        private int candidateFirstHeight, bestHeight, curveIndex;
        private long previousOffsetQ8, previousDeltaQ8, bestScore = Long.MIN_VALUE, candidateScore, candidateOffset, bestOffset;
        /** 当前候选前瞻范围内的累计爬升，每格计 16。 */
        private long candidateClimb;
        private boolean candidateActive, fallback;
        private Anchor first, last;
        private Boundary start, end;
        private Point2q lookaheadPoint, sampleCenter;
        private ColumnKey columnKey;
        private NaturalTerrainOracle.ColumnCursor column;
        private final List<Long> controls = new ArrayList<>();
        private final List<Point2q> points = new ArrayList<>();
        private final Map<ColumnKey, ColumnSample> ownerCache = new HashMap<>();
        private Map<ColumnKey, ColumnSample> seamColumns = Map.of();
        Map<ColumnKey, ColumnSample> surveyColumns() { return ownerCache; }
        private final Map<Long, Integer> seamEvidence = new HashMap<>();
        private final Map<Integer, Point2q> carrierCache = new HashMap<>();
        private final ColumnSample[] samples = new ColumnSample[9];
        private long[] tangents;
        private RouteShape completed;

        private Cursor(SegmentKey key, NaturalTerrainOracle oracle, StructureObstacleIndex obstacles) {
            this.key = key;
            this.oracle = Objects.requireNonNull(oracle);
            this.obstacles = obstacles;
        }
        private void claimOwner() {
            if (owner == null) owner = Thread.currentThread();
            else if (owner != Thread.currentThread()) throw new IllegalStateException("route cursor has a different owner");
        }
        public boolean done() { return completed != null; }
        public int logicalColumns() { return logicalColumns; }
    }
}
