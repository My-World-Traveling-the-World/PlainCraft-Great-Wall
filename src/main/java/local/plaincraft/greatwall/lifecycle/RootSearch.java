package local.plaincraft.greatwall.lifecycle;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.function.BiPredicate;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.component.GroundEntranceContract;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;

/** 从出生区附近选择主轴和端楼。主采样线程独占选址游标，其他线程按列预取。 */
public final class RootSearch {
    private static final long BATCH_GUARD_NANOS = 5_000_000L;
    // 48×48 楼台的缺支撑和涉水上限分别为 20% 和 30%。
    static final int MAX_UNSUPPORTED_FOOTPRINT_CELLS = 460;
    private static final int MAX_WET_FOOTPRINT_CELLS = 691;
    private static final int MAX_FOOTPRINT_RELIEF = 32;
    // 环上粗筛和楼台复核分别限制地面高差。
    private static final int MAX_COARSE_RELIEF = 32;
    private static final int FOOTPRINT_CANDIDATE_LIMIT = 24;
    // 门口预检按中心地面上方 20 格估计马道高度，施工时按实际站线复核。
    private static final int PRESCREEN_WALK_ABOVE_GROUND = 20;
    private static final String PRESCREEN_OFFSET_DIAGNOSTIC = "greatwall.root.prescreenDiagnostics";
    public record Selection(Axis axis, int radiusIndex, int angleIndex, int axisIndex, long ridgeScore,
            int columns, long maxBatchNanos, long over40msBatches) {}
    public record Progress(int phase, int candidate, int shortlisted, int footprintColumn,
            int axisIndex, int columns, long maxBatchNanos, long over40msBatches, int workDone, int workTotal) {
        // 只记录采样列数的诊断批次没有细分工作量。
        public Progress(int phase, int candidate, int shortlisted, int footprintColumn,
                int axisIndex, int columns, long maxBatchNanos, long over40msBatches) {
            this(phase, candidate, shortlisted, footprintColumn, axisIndex, columns, maxBatchNanos, over40msBatches, 0, 0);
        }
    }
    public record Audit(String stage, Point3i origin, int radiusIndex, int angleIndex, int axisIndex,
            int wetColumns, int invalidSamples, int failedFoundations, int minY, int maxY, String result) {}
    private record Candidate(Point3i origin, int radius, int angle, int wet, int slope, long ridge) {}
    // 各环由近及远，每环 36 个方位，半径索引也用于结构投票。
    private static final int[] RADII = {200, 400, 600, 800, 1000, 1250, 1500, 2000, 2500};
    public static final int RADIUS_COUNT = RADII.length;
    private static final int[] AXIS_DEGREES = {-40, -20, 0, 20, 40};
    private static final int[] AXIS_DISTANCES = {256, 512, 1024};
    private static final int[] AXIS_ACROSS = {0, -48, 48};
    private final boolean landFirst;
    private final long finiteLength;
    private final List<RootEndpointSite> endpointTrials = new ArrayList<>();
    private int endpointIndex;

    private final MacroLandSurvey macroSurvey;
    private final RootAxisWindow window;
    private final MacroRiverWater riverWater;
    private final int oceanBreakBlocks;
    private final boolean preferLowlands;
    private RootCorridorSurvey corridor;
    private final Point3i spawn;
    private final DimensionBounds bounds;
    // 高差上限随维度高度调整，限制在 32 至 96 格。
    private final int coarseRelief;
    private final int footprintRelief;
    private static final int MAX_ADAPTIVE_RELIEF = 96;
    private final List<ChunkKey> early;
    private final BiPredicate<NaturalTerrainOracle, NaturalTerrainOracle.ColumnCursor> foundation;
    private final ArrayList<Candidate> candidates = new ArrayList<>();
    private final ArrayList<Audit> audit = new ArrayList<>();
    private List<Candidate> shortlisted = List.of();
    // 诊断按地形坐标去重，缓存还需区分是否核验地基。
    private final java.util.Set<Long> askedColumns = new java.util.HashSet<>();
    private long distinctColumnCount;
    private long totalColumnReads;
    private final java.util.Map<Long, Prefetched> columnMemo = new java.util.HashMap<>();

    private List<Candidate> structureCandidates = List.of();
    // 上批候选全部淘汰后，继续按原排序分批送审。
    private List<Candidate> structureRemainder = List.of();
    private static final int STRUCTURE_SCREEN_LIMIT =
            Math.max(8, Integer.getInteger("greatwall.structureScreenCandidates", 64));
    private List<Candidate> remainingScreened = List.of();
    private int screenedOffset;
    private List<Candidate> fallbackCenters;
    private int nextFallbackCenter;
    private Map<Integer,List<Integer>> allowedAxes = Map.of();
    private final boolean screenStructures;
    private final local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance sanctuaryAvoidance;
    private NaturalTerrainOracle.ColumnCursor column;
    private Thread owner;
    private int phase, candidateIndex, sampleIndex, selectedIndex, axisIndex, columns;
    private int wet, min = Integer.MAX_VALUE, max = Integer.MIN_VALUE, centerHeight;
    private int invalidSamples, failedFoundations;
    private int prefetchHits, inlineSamples;
    // 记录首个无法确认地面的采样点，便于定位楼址淘汰原因。
    private int firstCensoredX = Integer.MIN_VALUE, firstCensoredZ, firstCensoredIndex = -1;
    private String firstCensoredQuality;
    private int lastSampleX, lastSampleZ;
    private long sum, axisScore, maxBatchNanos, over40msBatches;
    private boolean lastSupport;
    private Axis axis;
    private Selection best;
    private Frame entranceFrame;
    private List<Point3i> entrancePositions=List.of();
    private final Map<Point3i,ProbeResult> entranceSupports=new java.util.HashMap<>();
    private final Map<Point3i,local.plaincraft.greatwall.generation.SurfaceProbe.ColumnView> entranceColumns=new java.util.HashMap<>();
    private int entranceIndex,entranceMin,entranceMax;
    // 分阶段统计淘汰原因，仅用于诊断。
    private int coarseInvalid, coarseHistoric, coarseAdmitted, coarseRejected;
    private int coarseRejectedCensored, coarseRejectedSupport, coarseRejectedWater, coarseRejectedRelief,
            coarseRejectedOther;
    private int lastRanked;
    // 常规候选全被淘汰时，从已记录的样本中挑选备用楼址。
    private final java.util.List<Candidate> fallbackPool = new java.util.ArrayList<>();
    private boolean relaxed;
    private int coarseWetMin = Integer.MAX_VALUE, coarseWetMax = Integer.MIN_VALUE;
    private int coarseSpreadMin = Integer.MAX_VALUE, coarseSpreadMax = Integer.MIN_VALUE;
    private long coarseWetSum, coarseSpreadSum;

    public RootSearch(Point3i spawn, DimensionBounds bounds, List<ChunkKey> early,
            BiPredicate<NaturalTerrainOracle, NaturalTerrainOracle.ColumnCursor> foundation) {
        this(spawn,bounds,early,foundation,false,
                local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance.none());
    }
    public RootSearch(Point3i spawn, DimensionBounds bounds, List<ChunkKey> early,
            BiPredicate<NaturalTerrainOracle, NaturalTerrainOracle.ColumnCursor> foundation,boolean screenStructures) {
        this(spawn,bounds,early,foundation,screenStructures,
                local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance.none());
    }
    public RootSearch(Point3i spawn, DimensionBounds bounds, List<ChunkKey> early,
            BiPredicate<NaturalTerrainOracle, NaturalTerrainOracle.ColumnCursor> foundation,boolean screenStructures,
            local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance sanctuaryAvoidance) {
        this(spawn, bounds, early, foundation, screenStructures, sanctuaryAvoidance, false);
    }

    RootSearch(Point3i spawn, DimensionBounds bounds, List<ChunkKey> early,
            BiPredicate<NaturalTerrainOracle, NaturalTerrainOracle.ColumnCursor> foundation, boolean screenStructures,
            local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance sanctuaryAvoidance, boolean landFirst) {
        this(spawn,bounds,early,foundation,screenStructures,sanctuaryAvoidance,landFirst,
                local.plaincraft.greatwall.config.GreatWallConfig.parameters().wallLengthBlocks());
    }
    RootSearch(Point3i spawn, DimensionBounds bounds, List<ChunkKey> early,
            BiPredicate<NaturalTerrainOracle, NaturalTerrainOracle.ColumnCursor> foundation, boolean screenStructures,
            local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance sanctuaryAvoidance, boolean landFirst,
            long frozenLength) {
        this(spawn, bounds, early, foundation, screenStructures, sanctuaryAvoidance, landFirst,
                RootAxisWindow.of(frozenLength, local.plaincraft.greatwall.config.GreatWallConfig.get().unlimitedPrewarmBlocks()), MacroRiverWater.NONE);
    }
    RootSearch(Point3i spawn, DimensionBounds bounds, List<ChunkKey> early,
            BiPredicate<NaturalTerrainOracle, NaturalTerrainOracle.ColumnCursor> foundation, boolean screenStructures,
            local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance sanctuaryAvoidance, boolean landFirst,
            RootAxisWindow window, MacroRiverWater riverWater) {
        this(spawn, bounds, early, foundation, screenStructures, sanctuaryAvoidance, landFirst, window, riverWater, 0);
    }
    RootSearch(Point3i spawn, DimensionBounds bounds, List<ChunkKey> early,
            BiPredicate<NaturalTerrainOracle, NaturalTerrainOracle.ColumnCursor> foundation, boolean screenStructures,
            local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance sanctuaryAvoidance, boolean landFirst,
            RootAxisWindow window, MacroRiverWater riverWater, int oceanBreakBlocks) {
        this(spawn, bounds, early, foundation, screenStructures, sanctuaryAvoidance, landFirst, window, riverWater,
                oceanBreakBlocks, false);
    }
    RootSearch(Point3i spawn, DimensionBounds bounds, List<ChunkKey> early,
            BiPredicate<NaturalTerrainOracle, NaturalTerrainOracle.ColumnCursor> foundation, boolean screenStructures,
            local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance sanctuaryAvoidance, boolean landFirst,
            RootAxisWindow window, MacroRiverWater riverWater, int oceanBreakBlocks, boolean preferLowlands) {
        this.preferLowlands = preferLowlands;
        this.window = window;
        this.riverWater = riverWater;
        this.oceanBreakBlocks = oceanBreakBlocks;
        this.landFirst = landFirst;
        finiteLength = landFirst ? window.wallLength() : 0;
        macroSurvey = landFirst ? new MacroLandSurvey(spawn, bounds, window, riverWater,
                RADII[RADII.length - 1], oceanBreakBlocks, preferLowlands) : null;
        this.spawn = Objects.requireNonNull(spawn);
        this.bounds = Objects.requireNonNull(bounds);
        int heightSpan = Math.max(1, bounds.maxYExclusive() - bounds.minY());
        int adaptiveRelief = Math.max(MAX_COARSE_RELIEF,
                Math.min(MAX_ADAPTIVE_RELIEF, heightSpan / 24));
        this.coarseRelief = adaptiveRelief;
        this.footprintRelief = Math.max(MAX_FOOTPRINT_RELIEF, adaptiveRelief);
        this.early = List.copyOf(early);
        this.foundation = Objects.requireNonNull(foundation);
        this.screenStructures=screenStructures;
        this.sanctuaryAvoidance = sanctuaryAvoidance == null
                ? local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance.none() : sanctuaryAvoidance;
        if (early.isEmpty()) throw new IllegalArgumentException("native spawn domain must be recorded");
    }

    public WorkState advance(NaturalTerrainOracle oracle, int primitiveLimit) {
        claimOwner();
        if (primitiveLimit < 1 || primitiveLimit > 256) throw new IllegalArgumentException("root batch limit 1..256");
        long started = System.nanoTime(), deadline = started + 100_000_000L;
        try {
            for (int operation = 0; operation < primitiveLimit && phase != 3 && phase != 4; operation++) {
                if (Thread.currentThread().isInterrupted()) throw new WallFailure(FailureCode.CLOSED, "root search interrupted");
                // 在下一列开始前让出线程，已开始的单次采样仍按实际耗时记账。
                if (System.nanoTime() >= deadline - BATCH_GUARD_NANOS) break;
                if (macroSurvey != null && !macroSurvey.done()) {
                    macroSurvey.advance(oracle, this::takeMacroPrefetched);
                    continue;
                }
                switch (phase) {
                    case 0 -> { if (landFirst) rankRootDirections(); else coarseStep(oracle); }
                    case 1 -> { if (landFirst) checkEndpoint(oracle); else footprintStep(oracle); }
                    case 2 -> { if (landFirst) checkCorridor(oracle); else axisStep(oracle); }
                    case 5 -> entranceStep(oracle);
                    default -> throw new IllegalStateException("unknown root phase");
                }
                if (System.nanoTime() >= deadline) break;
            }
            return phase == 3 ? WorkState.DONE : WorkState.MORE;
        } finally {
            long elapsed = System.nanoTime() - started;
            maxBatchNanos = Math.max(maxBatchNanos, elapsed);
            batchNanosTotal.addAndGet(elapsed);
            if (elapsed > 40_000_000L) over40msBatches++;
        }
    }

    public Selection finish() {
        claimOwner();
        if (phase != 3 || best == null) throw new IllegalStateException("root search is incomplete");
        logPadRejects();
        // 单批超过 40 毫秒只记入统计，选址结果由地形与结构证据决定。
        return new Selection(best.axis(), best.radiusIndex(), best.angleIndex(), best.axisIndex(), best.ridgeScore(),
                columns + (macroSurvey == null ? 0 : macroSurvey.sampleCount()), maxBatchNanos, over40msBatches);
    }

    public Progress progress() {
        claimOwner();
        // 宏观调查按网格计进度，随后才按候选方向计数。
        boolean surveying = macroSurvey != null && !macroSurvey.done();
        int displayPhase = surveying ? PrewarmProgress.ROOT_MACRO_SURVEY : phase;
        if (landFirst && phase == 2) {
            return new Progress(phase, candidateIndex, endpointTrials.size(), 0, axisIndex,
                    columns + macroSurvey.sampleCount(), maxBatchNanos, over40msBatches,
                    corridor.examined(), corridor.budget());
        }
        if (landFirst && (phase == 1 || phase == 4) && endpointIndex < endpointTrials.size()) {
            var trial = endpointTrials.get(endpointIndex);
            int shown = phase == 1 ? PrewarmProgress.ROOT_ENDPOINT_GROUND : PrewarmProgress.ROOT_ENDPOINT_STRUCTURES;
            // 端楼首个合格即停止，进度只统计当前楼底。
            return new Progress(shown,candidateIndex,endpointTrials.size(),trial.examined(),trial.direction,
                    columns+macroSurvey.sampleCount(),maxBatchNanos,over40msBatches,trial.examined(),trial.size());
        }
        int units = switch (displayPhase) {
            case PrewarmProgress.ROOT_MACRO_SURVEY -> macroSurvey.visitedCells();
            case 0 -> candidateIndex;
            case 1, 2, 5 -> verificationUnits();
            default -> 0;
        };
        int total = switch (displayPhase) {
            case PrewarmProgress.ROOT_MACRO_SURVEY -> macroSurvey.gridCells();
            case 0 -> RADIUS_COUNT * 36;
            case 1, 2, 5 -> screenedOffset * 10_000;
            default -> 0;
        };
        return new Progress(displayPhase, candidateIndex, shortlisted.size(), sampleIndex, axisIndex,
                columns + (macroSurvey == null ? 0 : macroSurvey.sampleCount()),
                maxBatchNanos, over40msBatches, units, total);
    }

    private int verificationUnits() {
        // 一个候选内先核 48×48 占地，再核各走向与入口。前一走向结束后继续累加。
        int finished = screenedOffset - shortlisted.size() + selectedIndex;
        if (phase == 1) return finished * 10_000 + 5_000 * sampleIndex / (48 * 48);
        int axisWork = phase == 5 ? 500 + 500 * entranceIndex / Math.max(1, entrancePositions.size())
                : 500 * sampleIndex / 9;
        return finished * 10_000 + 5_000 + (axisIndex * 1_000 + axisWork) * 5 / AXIS_DEGREES.length;
    }
    /** 复制已完成的审查记录，仅供诊断。 */
    public List<Audit> audit() { claimOwner(); return List.copyOf(audit); }
    public boolean needsStructureScreen(){claimOwner();return phase==4;}
    /** 进入按列采样流程的不同坐标数。 */
    public long distinctColumns(){return distinctColumnCount;}

    /** 未命中本次选址缓存的读取次数，含尚未完成的列。 */
    public long columnReads(){return totalColumnReads;}

    public boolean hasStructureRemainder(){claimOwner();return !structureRemainder.isEmpty();}

    /** 按原顺序提交下一批候选，等待逐方向投票。 */
    public boolean screenNextStructureBatch(){
        claimOwner();
        if(structureRemainder.isEmpty())return false;
        var next=structureRemainder;
        structureRemainder=next.stream().skip(STRUCTURE_SCREEN_LIMIT).toList();
        structureCandidates=next.stream().limit(STRUCTURE_SCREEN_LIMIT).toList();
        phase=4;
        resetSamples();
        return true;
    }

    public List<RootStructureScreen.Candidate> pendingStructureCandidates(){
        claimOwner();
        if(phase!=4)throw new IllegalStateException("root is not waiting for structure votes");
        if (landFirst) {
            var trial = endpointTrials.get(endpointIndex);
            return List.of(new RootStructureScreen.Candidate(trial.midpoint.origin(), trial.radius, trial.angle,
                    java.util.stream.IntStream.range(0,5).mapToObj(i->axis(trial.midpoint.origin(),i)).toList(),
                    trial.direction,trial.protection(local.plaincraft.greatwall.planning.StructureObstacleIndex.ENDPOINT_MARGIN)));
        }
        return structureCandidates.stream().map(c->new RootStructureScreen.Candidate(c.origin(),c.radius(),c.angle(),
                java.util.stream.IntStream.range(0,5).mapToObj(i->axis(c.origin(),i)).toList())).toList();
    }
    public void acceptStructureVotes(List<RootStructureScreen.Vote> votes){
        claimOwner();
        if (landFirst) {
            if (phase!=4 || votes.size()!=1) throw new IllegalArgumentException("缺少端楼的结构投票");
            var trial = endpointTrials.get(endpointIndex); var vote = votes.getFirst();
            if (vote.radiusIndex()!=trial.radius || vote.angleIndex()!=trial.angle)
                throw new IllegalArgumentException("投票和待验端楼不匹配");
            if (vote.allowedAxes().contains(trial.direction)) acceptEndpoint(trial);
            else rejectEndpoint(trial,vote.reasons().get(trial.direction));
            return;
        }
        if(phase!=4||votes.size()!=structureCandidates.size())throw new IllegalArgumentException("complete pending root votes required");
        var map=new java.util.HashMap<Integer,List<Integer>>();
        for(int n=0;n<votes.size();n++){
            var candidate=structureCandidates.get(n);var vote=votes.get(n);
            if(vote.radiusIndex()!=candidate.radius()||vote.angleIndex()!=candidate.angle())
                throw new IllegalArgumentException("structure votes must preserve deterministic candidate order");
            map.put(candidate.radius()*36+candidate.angle(),vote.allowedAxes());
            for(int i=0;i<5;i++)audit.add(new Audit("structure",candidate.origin(),candidate.radius(),candidate.angle(),i,
                    0,0,0,candidate.origin().y(),candidate.origin().y(),
                    vote.allowedAxes().contains(i)?"STRUCTURE_CLEAR":vote.reasons().get(i)));
        }
        allowedAxes=Map.copyOf(map);
        remainingScreened=structureCandidates.stream().filter(c->!allowedAxes.get(c.radius()*36+c.angle()).isEmpty()).toList();
        shortlisted=remainingScreened.stream().limit(8).toList();screenedOffset=shortlisted.size();
        structureCandidates=List.of();
        if(shortlisted.isEmpty())throw notFound();
        phase=1;resetSamples();
    }

    private void coarseStep(NaturalTerrainOracle oracle) {
        if (candidateIndex == RADII.length * 36) {
            if (fallbackCenters != null) {
                resolveFallbackCenters(oracle);
                return;
            }
            var ordered = candidates.stream().sorted(Comparator.comparingInt(Candidate::wet)
                    .thenComparingInt(Candidate::slope).thenComparingLong(v -> -v.ridge())
                    .thenComparingInt(Candidate::radius).thenComparingInt(Candidate::angle)).toList();
            logCoarseSummary(ordered.size());
            // 备用楼址同样排除涉水过半的候选。
            var fallbackPool = this.fallbackPool.stream().filter(c -> c.wet() * 2 <= 81).toList();
            if (ordered.isEmpty() && !fallbackPool.isEmpty()) {
                var fallback = fallbackPool.stream().sorted(Comparator.comparingInt(Candidate::wet)
                        .thenComparingInt(Candidate::slope).thenComparingInt(Candidate::radius)
                        .thenComparingInt(Candidate::angle))
                        .filter(c -> java.util.stream.IntStream.range(0, AXIS_DEGREES.length)
                                .anyMatch(i -> legalDirection(axis(c.origin(), i)))).limit(screenStructures ? FOOTPRINT_CANDIDATE_LIMIT : 8).toList();
                if (fallback.isEmpty()) throw notFound();
                relaxed = true;
                local.plaincraft.greatwall.GreatWallMod.LOGGER.warn(
                        "[GreatWall:S1C] ROOT_FALLBACK no candidate meets the siting contract (relief bound {} blocks, "+
                                "{} candidates measured); using the best of {} - the wall is built on the best ground the ring offers",                        coarseRelief, candidateIndex, fallbackPool.size());
                // 提前淘汰时可能尚未采到中心，只为入围的备用点补采高度。
                fallbackCenters = new ArrayList<>(fallback);
                return;
            }
            if(screenStructures){
                if(ordered.isEmpty())throw notFound();
                structureRemainder=ordered.stream().skip(STRUCTURE_SCREEN_LIMIT).toList();
                structureCandidates=ordered.stream().limit(STRUCTURE_SCREEN_LIMIT).toList();
                phase=4;return;
            }
            if (ordered.isEmpty()) throw notFound();
            shortlisted=ordered.stream().limit(8).toList();
            // 每批查八处楼址，依次用完预算内的候选。
            remainingScreened=ordered.stream().limit(FOOTPRINT_CANDIDATE_LIMIT).toList();
            screenedOffset=shortlisted.size();
            phase = 1; resetSamples(); return;
        }
        Point3i origin = ringPoint(candidateIndex / 36, candidateIndex % 36);
        if (!inRing(origin) || !inside(origin.x(), origin.z(), 32)) {
            candidateIndex++; resetSamples(); return;
        }
        int x = origin.x() + (sampleIndex / 9 - 4) * 8;
        int z = origin.z() + (sampleIndex % 9 - 4) * 8;
        ColumnSample value = read(oracle, x, z, false);
        if (value == null) return;
        lastSampleX = x; lastSampleZ = z;
        acceptHeight(value);
        if (sampleIndex == 40) centerHeight = value.groundTopY();
        sampleIndex++;
        // 失效列数、湿列数及高差只增不减，越过阈值即可结束本轮。
        if (invalidSamples * 8 > 81) {
            coarseInvalid++;
            noteFallback(origin);
            audit.add(new Audit("coarse", origin, candidateIndex / 36, candidateIndex % 36, -1,
                    wet, invalidSamples, 0, min, max, "REJECTED_INVALID"));
            candidateIndex++; resetSamples(); return;
        }
        if (sampleIndex < 81) {
            if (wet * 2 > 81 || max - min > coarseRelief) {
                coarseRejected++;
                noteCoarse(wet, max - min);
                noteFallback(origin);
                audit.add(new Audit("coarse", origin, candidateIndex / 36, candidateIndex % 36, -1,
                        wet, invalidSamples, 0, min, max, "REJECTED_EARLY_WATER_OR_RELIEF"));
                candidateIndex++; resetSamples(); return;
            }
            return;
        }
        // 严格阈值只用于审查统计，真正入围按水量和高差判断。
        boolean historic = invalidSamples == 0 && wet * 10 <= 81 && max - min <= 12;
        boolean admitted = wet * 2 <= 81 && max - min <= coarseRelief;
        noteCoarse(wet, max - min);
        if (admitted) {
            candidates.add(new Candidate(new Point3i(origin.x(), centerHeight, origin.z()), candidateIndex / 36,
                    candidateIndex % 36, wet, max - min, 81L * centerHeight - sum));
        } else {
            coarseRejected++;
            noteFallback(origin);
        }
        if (historic) coarseHistoric++;
        audit.add(new Audit("coarse", origin, candidateIndex / 36, candidateIndex % 36, -1,
                wet, invalidSamples, 0, min, max,
                historic ? "SHORTLIST_ELIGIBLE" : admitted ? "RANKED_ONLY" : "REJECTED"));
        candidateIndex++; resetSamples();
    }

    private void resolveFallbackCenters(NaturalTerrainOracle oracle) {
        if (nextFallbackCenter < fallbackCenters.size()) {
            var c = fallbackCenters.get(nextFallbackCenter);
            var sample = read(oracle, c.origin().x(), c.origin().z(), false);
            if (sample == null) return;
            var origin = new Point3i(c.origin().x(), sample.groundTopY(), c.origin().z());
            fallbackCenters.set(nextFallbackCenter++, new Candidate(origin, c.radius(), c.angle(), c.wet(), c.slope(), c.ridge()));
            return;
        }
        // 备用楼址仍要满足结构、圣域和出生区的约束。
        if (screenStructures) {
            structureCandidates = fallbackCenters.stream().limit(STRUCTURE_SCREEN_LIMIT).toList();
            structureRemainder = fallbackCenters.stream().skip(STRUCTURE_SCREEN_LIMIT).toList();
            phase = 4;
        } else {
            shortlisted = List.copyOf(fallbackCenters);
            remainingScreened = shortlisted;
            screenedOffset = shortlisted.size();
            phase = 1;
        }
        fallbackCenters = null;
        resetSamples();
    }

    private boolean legalDirection(Axis trial) {
        long dx = (long) trial.origin().x() - spawn.x(), dz = (long) trial.origin().z() - spawn.z();
        return dx * trial.exQ30() + dz * trial.ezQ30() > 0 && SpawnDomain.disjointFuture(trial, early)
                && !crossesSanctuary(trial);
    }

    /** 有限墙以环上候选为中点，无限墙以候选为端口。每点比较五个方向。 */
    private void rankRootDirections() {
        if (candidateIndex == RADII.length * 36) {
            // 稳定排序让同分方向保留原有环、方位和方向次序。
            endpointTrials.sort(Comparator.comparingLong((RootEndpointSite t) -> t.score).reversed());
            if (endpointTrials.isEmpty()) throw notFound();
            corridor = new RootCorridorSurvey(endpointTrials, window, spawn, bounds, riverWater, oceanBreakBlocks, preferLowlands);
            phase = 2;
            return;
        }
        int radius = candidateIndex / 36, angle = candidateIndex++ % 36;
        var center = ringPoint(radius, angle);
        for (int i = 0; i < AXIS_DEGREES.length; i++) {
            var mid = axis(center, i);
            if (RootEndpointSite.allowed(mid, finiteLength, spawn, early, bounds, sanctuaryAvoidance))
                endpointTrials.add(new RootEndpointSite(mid, finiteLength, radius, angle, i, macroSurvey.score(mid)));
        }
    }

    private void checkCorridor(NaturalTerrainOracle oracle) {
        var key = corridor.next();
        var value = key == null ? null : read(oracle, key);
        if (key != null && value == null) return;
        if (corridor.accept(key, value)) {
            if (corridor.done()) corridor = null;
            phase = 1;
        }
    }

    private void checkEndpoint(NaturalTerrainOracle oracle) {
        if (endpointIndex >= endpointTrials.size()) throw notFound();
        var t = endpointTrials.get(endpointIndex);
        // 选址总预算包含宏观粗采、走廊复查和端楼实采。
        if (columns + macroSurvey.sampleCount() >= 150_000 && column == null)
            throw new WallFailure(FailureCode.ROOT_NOT_FOUND, "端楼选址已达采样预算，已淘汰方向=" + endpointIndex + "，候选方向=" + endpointTrials.size());
        var key = t.column(t.examined());
        var sample = read(oracle, key);
        if (sample == null) return;
        String reason = t.record(sample,bounds);
        if (reason != null) { rejectEndpoint(t,reason); return; }
        if (t.examined() == t.size()) {
            if (screenStructures) phase=4; else acceptEndpoint(t);
        }
    }

    private void rejectEndpoint(RootEndpointSite trial,String reason) {
        audit.add(new Audit("endpoint",trial.midpoint.origin(),trial.radius,trial.angle,trial.direction,
                0,0,0,0,0,reason));
        endpointIndex++;
        // 首选干地的端楼被拒后，继续复查其余方向。
        phase = corridor == null ? 1 : 2;
    }

    private void acceptEndpoint(RootEndpointSite t) {
        audit.add(new Audit("endpoint",t.midpoint.origin(),t.radius,t.angle,t.direction,0,0,0,
                t.protection().minY(), t.protection().maxYExclusive(), "ENDPOINT_ELIGIBLE"));
        local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                "[GreatWall:root] 端楼自然地面及高度复核通过，实际承重面由施工前方块证据核验：端口={} 楼体保护盒={}",
                local.plaincraft.greatwall.model.WallRecipeRules.centerFiniteAxis(t.selectedMidpoint(),finiteLength,
                        local.plaincraft.greatwall.model.WallRecipeRules.INTACT).origin(),t.protection());
        best = new Selection(t.selectedMidpoint(),t.radius,t.angle,t.direction,t.score,0,0,0); phase=3;
    }

    private void footprintStep(NaturalTerrainOracle oracle) {
        if (selectedIndex == shortlisted.size()) {
            if(best==null&&screenedOffset<remainingScreened.size()){
                int end=Math.min(remainingScreened.size(),screenedOffset+8);
                shortlisted=List.copyOf(remainingScreened.subList(screenedOffset,end));
                screenedOffset=end;selectedIndex=0;resetSamples();return;
            }
            if (best == null) {
                // 本批方向可能全部验地失败，继续检查尚未投票的候选。
                if (screenNextStructureBatch()) { selectedIndex = 0; return; }
                logAxisSummary();
                throw notFound();
            }
            phase = 3; return;
        }
        var current = shortlisted.get(selectedIndex);
        int x = current.origin().x() + sampleIndex / 48 - 24;
        int z = current.origin().z() + sampleIndex % 48 - 24;
        ColumnSample value = read(oracle, x, z, true);
        if (value == null) return;
        lastSampleX = x; lastSampleZ = z;
        acceptHeight(value);
        if (!lastSupport) failedFoundations++;
        sampleIndex++;
        // 水量和承重始终受限，备用楼址可放宽截断和高差要求。
        boolean tooWet = wet > MAX_WET_FOOTPRINT_CELLS;
        boolean unsupported = failedFoundations > MAX_UNSUPPORTED_FOOTPRINT_CELLS;
        boolean terrainLimit = max - min > footprintRelief || invalidSamples * 20 > 48 * 48;
        if (tooWet || unsupported || !relaxed && terrainLimit) {
            rejectFootprint(current, tooWet, unsupported, terrainLimit);
            return;
        }
        if (sampleIndex < 48 * 48) return;
        noteFootprintLongWalk();
        audit.add(new Audit("footprint", current.origin(), current.radius(), current.angle(), -1,
                wet, invalidSamples, failedFoundations, min, max, "FOUNDATION_ELIGIBLE"));
        local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                "[GreatWall:S1C] ROOT_FOOTPRINT_ACCEPTED radius={} angle={} unsupported={}/{} wet={} spread={} height={}",
                current.radius(), current.angle(), failedFoundations, 48 * 48, wet, max - min, current.origin().y());
        phase = 2; axisIndex = 0; resetSamples();
    }

    /** 按实际已采列数记录淘汰原因，并据此调整下一批预取范围。 */
    private void rejectFootprint(Candidate current, boolean waterFired, boolean supportFired, boolean reliefFired) {
        noteFootprintReject(sampleIndex);
        String reason = rejectReason(invalidSamples > 0, supportFired, waterFired, reliefFired);
        switch (reason) {
            case "censored" -> coarseRejectedCensored++;
            case "support" -> coarseRejectedSupport++;
            case "water" -> coarseRejectedWater++;
            case "relief" -> coarseRejectedRelief++;
            default -> coarseRejectedOther++;
        }
        // 审查记录用统一的淘汰标识，具体原因见日志。
        audit.add(new Audit("footprint", current.origin(), current.radius(), current.angle(), -1,
                wet, invalidSamples, failedFoundations, min, max, "REJECTED"));
        local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                "[GreatWall:S1C] ROOT_FOOTPRINT_REJECTED radius={} angle={} reason={} unsupported={}/{} "
                        + "wet={}/{} spread={}/{} height={} water={} support={} relief={} censored={}/{} "
                        + "firstCensored={}",
                current.radius(), current.angle(), reason, failedFoundations, 48 * 48, wet, 48 * 48,
                max - min, footprintRelief, current.origin().y(),
                waterFired, supportFired, reliefFired, invalidSamples, sampleIndex,
                firstCensoredX == Integer.MIN_VALUE ? "none"
                        : firstCensoredX + "," + firstCensoredZ + " q=" + firstCensoredQuality
                        + " @" + firstCensoredIndex);
        selectedIndex++; resetSamples();
    }

    /** 多项同时触发时优先报告地面无法确认，避免把截断误诊为承重不足。 */
    static String rejectReason(boolean censored, boolean support, boolean water, boolean relief) {
        if (censored) return "censored";
        if (support) return "support";
        if (water) return "water";
        if (relief) return "relief";
        return "other";
    }

    private void axisStep(NaturalTerrainOracle oracle) {
        var current = shortlisted.get(selectedIndex);
        if (axisIndex == AXIS_DEGREES.length) {
            selectedIndex++; phase = 1; resetSamples(); return;
        }
        if (sampleIndex == 0 && column == null) {
            if(screenStructures&&!allowedAxes.get(current.radius()*36+current.angle()).contains(axisIndex)){
                axisIndex++;resetSamples();return;
            }
            axis = axis(current.origin(), axisIndex);
            long dx = (long) current.origin().x() - spawn.x(), dz = (long) current.origin().z() - spawn.z();
            if (dx * axis.exQ30() + dz * axis.ezQ30() <= 0 || !SpawnDomain.disjointFuture(axis, early)) {
                audit.add(new Audit("axis", current.origin(), current.radius(), current.angle(), axisIndex,
                        0, 0, 0, 0, 0, "REJECTED_EARLY_DOMAIN_OR_HEADING"));
                axisIndex++; resetSamples(); return;
            }
            if (crossesSanctuary(axis)) {
                audit.add(new Audit("axis", current.origin(), current.radius(), current.angle(), axisIndex,
                        0, 0, 0, 0, 0, "REJECTED_SANCTUARY"));
                axisIndex++; resetSamples(); return;
            }
        }
        int distance = AXIS_DISTANCES[sampleIndex / 3];
        // 三个纵向位置各取中线和两侧，比较横向高差。
        int across = AXIS_ACROSS[sampleIndex % 3];
        int x = Math.toIntExact(current.origin().x() + FixedMath.roundDiv(
                (long) distance * axis.exQ30() - (long) across * axis.ezQ30(), 1L << 30));
        int z = Math.toIntExact(current.origin().z() + FixedMath.roundDiv(
                (long) distance * axis.ezQ30() + (long) across * axis.exQ30(), 1L << 30));
        if (!inside(x, z, 0)) {
            audit.add(new Audit("axis", current.origin(), current.radius(), current.angle(), axisIndex, wet,
                    invalidSamples, 0, min, max, "REJECTED_WORLD_BOUNDS"));
            axisIndex++; resetSamples(); return;
        }
        ColumnSample value = read(oracle, x, z, false);
        if (value == null) return;
        lastSampleX = x; lastSampleZ = z;
        acceptHeight(value);
        if (sampleIndex % 3 == 0) centerHeight = value.groundTopY();
        else axisScore += centerHeight - (long) value.groundTopY();
        sampleIndex++;
        // 九列中湿列和失效列分别最多三列，超限即可换方向。
        if (invalidSamples * 3 > 9 || wet > 3) {
            audit.add(new Audit("axis", current.origin(), current.radius(), current.angle(), axisIndex, wet,
                    invalidSamples, 0, min, max, "REJECTED"));
            axisIndex++; resetSamples(); return;
        }
        if (sampleIndex < 9) return;
        audit.add(new Audit("axis", current.origin(), current.radius(), current.angle(), axisIndex, wet,
                invalidSamples, 0, min, max, "DRY_AXIS_ELIGIBLE"));
        // 按真实朝向展开门口占地，再用自然地面证据查通路。
        var origin = new Point2q(axis.origin().x() * 256L, axis.origin().z() * 256L);
        int walkY = Math.addExact(axis.origin().y(), PRESCREEN_WALK_ABOVE_GROUND);
        entranceFrame = new Frame(origin, axis.exQ30(), axis.ezQ30(), walkY, false);
        entrancePositions = GroundEntranceContract.columns(entranceFrame, GroundEntranceContract.Corridor.fort());
        entranceSupports.clear();
        entranceColumns.clear();
        entranceIndex = 0;
        entranceMin = Integer.MAX_VALUE;
        entranceMax = Integer.MIN_VALUE;
        phase = 5;
    }

    private void entranceStep(NaturalTerrainOracle oracle){
        var current=shortlisted.get(selectedIndex);
        var p=entrancePositions.get(entranceIndex);
        if(!inside(p.x(),p.z(),0)){
            finishEntrance(current,OptionalInt.empty());return;
        }
        var value=read(oracle,p.x(),p.z(),true);
        if(value==null)return;
        int drop=Math.max(0,entranceFrame.walkY()-20-value.groundTopY());
        ProbeKind kind=value.upperCensored()||value.quality()!=Quality.REFERENCE?ProbeKind.UPPER_CENSORED:
                !lastSupport||drop>12?ProbeKind.NO_SUPPORT:value.waterTopY().isPresent()?ProbeKind.WATER:ProbeKind.SUPPORTED;
        String hash=DeterministicHash.sha256((oracle.fingerprint()+"\n"+p+"\n"+value+"\n"+lastSupport)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var probe=new ProbeResult(kind,value.groundTopY(),value.waterTopY(),value.bedTopY(),drop,hash);
        entranceSupports.put(p,probe);
        entranceColumns.put(new Point3i(p.x(),0,p.z()),new GroundEntranceContract.ClearSkyColumn(probe));
        entranceMin=Math.min(entranceMin,value.groundTopY());entranceMax=Math.max(entranceMax,value.groundTopY());
        if(++entranceIndex<entrancePositions.size())return;
        var evidence=new GroundEntranceContract.Evidence(GroundEntranceContract.Source.NATURAL_REFERENCE,bounds,entranceColumns);
        var certificate=GroundEntranceContract.inspect(entranceFrame,GroundEntranceContract.Corridor.fort(),entranceSupports,evidence);
        finishEntrance(current,certificate.isPresent()?OptionalInt.of(certificate.get().lowerFeetY()):OptionalInt.empty());
    }
    private void finishEntrance(Candidate current,OptionalInt lower){
        audit.add(new Audit("entrance-rotated-reference",current.origin(),current.radius(),current.angle(),axisIndex,
                0,0,0,entranceMin,entranceMax,lower.isPresent()?"ENTRY_ELIGIBLE:lower="+lower.getAsInt():"REJECTED"));
        if(Boolean.getBoolean(PRESCREEN_OFFSET_DIAGNOSTIC)){
            local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                    "[GreatWall:S1C] FORT0_ENTRANCE_PRESCREEN axis={} origin={} assumedWalkY={} groundMin={} "
                            + "groundMax={} offset={} lower={} accepted={}",
                    axis,current.origin(),entranceFrame==null?null:entranceFrame.walkY(),
                    entranceMin==Integer.MAX_VALUE?null:entranceMin,
                    entranceMax==Integer.MIN_VALUE?null:entranceMax,PRESCREEN_WALK_ABOVE_GROUND,
                    lower.isPresent()?lower.getAsInt():null,lower.isPresent());
        }
        if(lower.isPresent()&&(best==null||axisScore>best.ridgeScore()))
            best=new Selection(axis,current.radius(),current.angle(),axisIndex,axisScore,0,0,0);
        if(lower.isEmpty()&&relaxed&&best==null){
            // 备用方向缺少入口证据时记录降级，后续仍可选取已核实的入口。
            local.plaincraft.greatwall.GreatWallMod.LOGGER.warn(
                    "[GreatWall:S1C] ROOT_FALLBACK_AXIS no certified entrance on axis={} radius={} angle={}; "
                            + "accepting it degraded so the wall is built",
                    axisIndex,current.radius(),current.angle());
            best=new Selection(axis,current.radius(),current.angle(),axisIndex,axisScore,0,0,0);
        }
        entranceSupports.clear();entranceColumns.clear();entrancePositions=List.of();
        axisIndex++;phase=2;resetSamples();
    }

    /** 本轮按坐标和地基核验需求缓存，样本与承重判断必须一起复用。 */
    private ColumnSample read(NaturalTerrainOracle oracle, int x, int z, boolean requireFoundation) {
        return read(oracle, new ColumnKey(x, z, requireFoundation));
    }

    private ColumnSample read(NaturalTerrainOracle oracle, ColumnKey request) {
        long key = memoKey(request.x(), request.z(), request.requireFoundation());
        Prefetched memoised = columnMemo.get(key);
        if (memoised != null) {
            lastSupport = memoised.lastSupport();
            return memoised.sample();
        }
        ColumnSample fresh = readUnmemoised(oracle, request);
        if (fresh != null) columnMemo.put(key, new Prefetched(fresh, lastSupport));
        return fresh;
    }

    private static long memoKey(int x, int z, boolean requireFoundation) {
        return (((long) x) << 32) ^ (z & 0xffffffffL) ^ (requireFoundation ? 0x4000000000000000L : 0L);
    }

    private boolean alreadyRequested(ColumnKey key) {
        return claimed.contains(key) || prefetched.containsKey(key)
                || key.kind() == SampleKind.REFERENCE
                    && columnMemo.containsKey(memoKey(key.x(), key.z(), key.requireFoundation()));
    }

    private ColumnSample takeMacroPrefetched(ColumnKey key) {
        var ready = prefetched.remove(key);
        if (ready == null) {
            inlineSamples++;
            return null;
        }
        prefetchHits++;
        return ready.sample();
    }

    private ColumnSample readUnmemoised(NaturalTerrainOracle oracle, ColumnKey request) {
        totalColumnReads++;
        if (askedColumns.add(memoKey(request.x(), request.z(), false))) distinctColumnCount++;
        if (column == null) {
            // 每列只从预取和串行采样中选一次。已经打开游标后，迟到的预取结果留在缓存中。
            Prefetched hit = prefetched.remove(request);
            if (++columns > 150000) throw new WallFailure(FailureCode.BUDGET_EXHAUSTED, "root column budget exceeds 150000");
            if (hit != null) {
                prefetchHits++;
                lastSupport = hit.lastSupport();
                return hit.sample();
            }
            inlineSamples++;
            column = request.begin(oracle);
            return null;
        }
        if (!column.done()) { oracle.advance(column, 1); return null; }
        lastSupport = !request.requireFoundation() || foundation.test(oracle, column);
        ColumnSample result = oracle.finish(column);
        column = null;
        return result;
    }

    private record Prefetched(ColumnSample sample, boolean lastSupport) {}

    /** 粗采、精采与地基证据分别认领，防止同坐标不同精度互相覆盖。 */
    public record ColumnKey(int x, int z, boolean requireFoundation, SampleKind kind, boolean sparse) {
        public ColumnKey(int x, int z, boolean requireFoundation) {
            this(x, z, requireFoundation, SampleKind.REFERENCE);
        }

        public ColumnKey(int x, int z, boolean requireFoundation, SampleKind kind) {
            this(x, z, requireFoundation, kind, false);
        }

        static ColumnKey route(int x, int z) {
            return new ColumnKey(x, z, false, SampleKind.REFERENCE, true);
        }

        // 同为完整天然证据，间隔较远的选线点只扫描本列，端楼继续共享整片扫描。
        NaturalTerrainOracle.ColumnCursor begin(NaturalTerrainOracle oracle) {
            return sparse && kind == SampleKind.REFERENCE && !requireFoundation
                    ? oracle.beginRoute(x, z) : oracle.begin(x, z, kind);
        }
    }

    // 认领中的列也要排除在下一轮预取之外，采样结束或任务被拒时释放。
    private final java.util.concurrent.ConcurrentHashMap.KeySetView<ColumnKey, Boolean> claimed =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ConcurrentHashMap<ColumnKey, Prefetched> prefetched =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 调度线程在主采样之前枚举下一批坐标，跳过已有串行游标的列。 */
    public List<ColumnKey> pendingFootprintReads() {
        if (landFirst && phase == 2) {
            var pending = corridor.pending(column != null);
            pending.removeIf(this::alreadyRequested);
            return pending;
        }
        if (landFirst) {
            if (phase!=1 || endpointIndex>=endpointTrials.size()) return List.of();
            var t=endpointTrials.get(endpointIndex);
            int first=t.examined()+(column==null?0:1);
            // 只为当前端楼预取有限列，靠岸楼址可能在前几列就被淘汰。
            var pending=new ArrayList<ColumnKey>();
            for(int i=first;i<Math.min(first+192,t.size());i++) {
                var key = t.column(i);
                if (!alreadyRequested(key)) pending.add(key);
            }
            return pending;
        }
        if (phase != 1 || shortlisted.isEmpty()) return List.of();
        int ahead = footprintPrefetchAhead;
        var result = new ArrayList<ColumnKey>(Math.max(0, 48 * 48 * ahead));
        for (int k = 0; k < ahead; k++) {
            int index = selectedIndex + k;
            if (index >= shortlisted.size()) break;
            var current = shortlisted.get(index);
            int from = k == 0 ? (column == null ? sampleIndex : sampleIndex + 1) : 0;
            for (int i = from; i < 48 * 48; i++) {
                var key = new ColumnKey(current.origin().x() + i / 48 - 24,
                        current.origin().z() + i % 48 - 24, true);
                if (!alreadyRequested(key)) result.add(key);
            }
        }
        return List.copyOf(result);
    }

    /** 按环上粗筛顺序预取至多四个候选。走廊选线单独复用宏观网格。 */
    public List<ColumnKey> pendingCoarseReads() {
        if (macroSurvey != null && !macroSurvey.done()) {
            var pending = macroSurvey.pending();
            pending.removeIf(this::alreadyRequested);
            return pending;
        }
        if (phase != 0 || landFirst) return List.of();
        var result = new ArrayList<ColumnKey>(81 * 4);
        for (int ahead = 0; ahead < 4; ahead++) {
            int ci = candidateIndex + ahead;
            if (ci >= RADII.length * 36) break;
            var origin = ringPoint(ci / 36, ci % 36);
            if (!inRing(origin) || !inside(origin.x(), origin.z(), 32)) continue;
            int from = (ahead == 0 && column == null) ? sampleIndex : (ahead == 0 ? sampleIndex + 1 : 0);
            for (int s = from; s < 81; s++) {
                var key = new ColumnKey(origin.x() + (s / 9 - 4) * 8,
                        origin.z() + (s % 9 - 4) * 8, false);
                if (!alreadyRequested(key)) result.add(key);
            }
        }
        return List.copyOf(result);
    }

    /** 返回本次是否完成采样；已有结果只释放认领，失败游标仍由原通道归还。 */
    public boolean prefetch(ColumnKey key, NaturalTerrainOracle oracle) {
        if (prefetched.containsKey(key)) {
            claimed.remove(key);
            return false;
        }
        NaturalTerrainOracle.ColumnCursor cursor = null;
        try {
            cursor = key.begin(oracle);
            while (!cursor.done()) oracle.advance(cursor, 64);
            // 结束采样会释放支撑证据，先完成地基核验。
            boolean support = !key.requireFoundation() || foundation.test(oracle, cursor);
            var sample = oracle.finish(cursor);
            cursor = null;
            prefetched.put(key, new Prefetched(sample, support));
            return true;
        } catch (Throwable failure) {
            if (cursor != null) {
                try { oracle.abandon(cursor); }
                catch (Throwable cleanup) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        } finally {
            claimed.remove(key);
        }
    }

    public boolean claimPrefetch(ColumnKey key) {
        return claimed.add(key);
    }

    /** 任务被拒或提前结束时，释放本批尚未处理的列。 */
    public void releasePrefetch(java.util.Collection<ColumnKey> keys) {
        for (var key : keys) claimed.remove(key);
    }

    /** 清理未被消费的预取结果，返回丢弃列数。 */
    public int discardPrefetched() {
        int count = prefetched.size();
        prefetched.clear();
        claimed.clear();
        return count;
    }

    private void noteFallback(Point3i origin) {
        // 保存淘汰时的水量和高差，入围后才读取中心高度。
        fallbackPool.add(new Candidate(origin, candidateIndex / 36, candidateIndex % 36, wet, max - min, 0));
    }

    private void acceptHeight(ColumnSample value) {
        if (value.upperCensored() || value.quality() != Quality.REFERENCE) {
            invalidSamples++;
            if (firstCensoredX == Integer.MIN_VALUE) {
                firstCensoredX = lastSampleX;
                firstCensoredZ = lastSampleZ;
                firstCensoredIndex = sampleIndex;
                firstCensoredQuality = value.quality() + (value.upperCensored() ? "/upperCensored" : "");
            }
        }
        if (value.waterTopY().isPresent()) wet++;
        min = Math.min(min, value.groundTopY()); max = Math.max(max, value.groundTopY());
        sum += value.groundTopY();
    }

    private void noteCoarse(int wet, int spread) {
        coarseAdmitted++;
        coarseWetMin = Math.min(coarseWetMin, wet); coarseWetMax = Math.max(coarseWetMax, wet);
        coarseWetSum += wet;
        coarseSpreadMin = Math.min(coarseSpreadMin, spread); coarseSpreadMax = Math.max(coarseSpreadMax, spread);
        coarseSpreadSum += spread;
    }

    private void logCoarseSummary(int ranked) {
        lastRanked = ranked;
        if (ranked == 0) {
            local.plaincraft.greatwall.GreatWallMod.LOGGER.error(
                    "[GreatWall:S1C] ROOT_SCREEN_SUMMARY ring={} ranked=0 invalid={} gateRejected={} historicPass={} -- no ring point produced usable samples",
                    RADII.length * 36, coarseInvalid, coarseRejected, coarseHistoric);
            return;
        }
        local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                "[GreatWall:S1C] ROOT_SCREEN_SUMMARY ring={} ranked={} invalid={} gateRejected={} historicPass={} wet[min={} avg={} max={}] spread[min={} avg={} max={}]",
                RADII.length * 36, ranked, coarseInvalid, coarseRejected, coarseHistoric,
                coarseWetMin, coarseWetSum / rank(coarseAdmitted), coarseWetMax,
                coarseSpreadMin, coarseSpreadSum / rank(coarseAdmitted), coarseSpreadMax);
    }

    private void logPadRejects() {
        int total = coarseRejectedCensored + coarseRejectedSupport + coarseRejectedWater
                + coarseRejectedRelief + coarseRejectedOther;
        if (total == 0) return;
        local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                "[GreatWall:S1C] ROOT_PAD_REJECTS pads={} censored={} support={} water={} relief={} other={}",
                total, coarseRejectedCensored, coarseRejectedSupport, coarseRejectedWater,
                coarseRejectedRelief, coarseRejectedOther);
    }

    private int rank(int measured) { return measured == 0 ? 1 : measured; }

    private void logAxisSummary() {
        java.util.Map<String,Integer> reasons = new java.util.TreeMap<>();
        for (Audit row : audit) {
            if ("axis".equals(row.stage())) reasons.merge(row.result(), 1, Integer::sum);
        }
        if (reasons.isEmpty()) return;
        local.plaincraft.greatwall.GreatWallMod.LOGGER.error(
                "[GreatWall:S1C] ROOT_AXIS_SUMMARY screened={} reasons={}", screenedOffset, reasons);
    }

    private void resetSamples() {
        invalidSamples = 0; failedFoundations = 0;
        sampleIndex = 0; wet = 0; min = Integer.MAX_VALUE; max = Integer.MIN_VALUE;
        sum = 0; axisScore = 0;
        firstCensoredX = Integer.MIN_VALUE; firstCensoredZ = 0; firstCensoredIndex = -1;
        firstCensoredQuality = null;
        // 相邻候选常有重叠。缓存超限才回收至上限的八分之七，其他线程的认领继续有效。
        if (prefetched.size() > PREFETCH_CACHE) {
            int target = PREFETCH_CACHE - PREFETCH_CACHE / 8;
            int dropped = 0;
            var keys = prefetched.keySet().iterator();
            while (prefetched.size() > target && keys.hasNext()) {
                keys.next();
                keys.remove();
                dropped++;
            }
            if (dropped > 0) discardedPrefetched.addAndGet(dropped);
        }
    }

    private static final int PREFETCH_CACHE = Math.max(1024,
            Integer.getInteger("greatwall.prefetchCache", 262144));

    private final java.util.concurrent.atomic.AtomicLong discardedPrefetched =
            new java.util.concurrent.atomic.AtomicLong();

    public long discardedPrefetchedCount() { return discardedPrefetched.get(); }

    /** 主采样线程各批次耗时之和，包含调用地形采样器的时间。 */
    public long batchNanosTotal() { return batchNanosTotal.get(); }
    private final java.util.concurrent.atomic.AtomicLong batchNanosTotal =
            new java.util.concurrent.atomic.AtomicLong();

    private static final int PREFETCH_AHEAD_MAX = 4;
    private static final int PREFETCH_AHEAD_CONFIGURED = Math.max(1, Math.min(PREFETCH_AHEAD_MAX,
            Integer.getInteger("greatwall.rootPrefetchAhead", 4)));
    private static final int EARLY_REJECT_COLUMNS = 8;
    private static final int EARLY_REJECT_STREAK_LIMIT = 2;
    private int footprintPrefetchAhead = PREFETCH_AHEAD_CONFIGURED;
    private int earlyRejectStreak;

    /** 连续两处楼址在前八列内被淘汰时，预取范围收窄到当前楼址。 */
    private void noteFootprintReject(int sampledColumns) {
        if (sampledColumns > EARLY_REJECT_COLUMNS) { earlyRejectStreak = 0; return; }
        earlyRejectStreak++;
        footprintPrefetchAhead = earlyRejectStreak >= EARLY_REJECT_STREAK_LIMIT
                ? 1 : PREFETCH_AHEAD_CONFIGURED;
    }

    private void noteFootprintLongWalk() {
        earlyRejectStreak = 0;
        footprintPrefetchAhead = PREFETCH_AHEAD_CONFIGURED;
    }

    public int prefetchHitCount() { return prefetchHits; }

    public int inlineSampleCount() { return inlineSamples; }

    /** 主采样线程直接采集尚未返回的列，等待次数始终为零。 */
    public long prefetchWaitCount() { return 0; }

    public int prefetchedCount() { return prefetched.size(); }

    public Point3i ringPoint(int radiusIndex, int angleIndex) {
        if (radiusIndex < 0 || radiusIndex >= RADII.length || angleIndex < 0 || angleIndex >= 36) throw new IllegalArgumentException("root ring index");
        double angle = StrictMath.toRadians(angleIndex * 10);
        int x = Math.addExact(spawn.x(), Math.toIntExact(StrictMath.round(RADII[radiusIndex] * StrictMath.cos(angle))));
        int z = Math.addExact(spawn.z(), Math.toIntExact(StrictMath.round(RADII[radiusIndex] * StrictMath.sin(angle))));
        return new Point3i(x, spawn.y(), z);
    }

    private Axis axis(Point3i origin, int index) {
        double angle = StrictMath.atan2((long) origin.z() - spawn.z(), (long) origin.x() - spawn.x())
                + StrictMath.toRadians(AXIS_DEGREES[index]);
        return new Axis(origin, Math.toIntExact(StrictMath.round(StrictMath.cos(angle) * (1L << 30))),
                Math.toIntExact(StrictMath.round(StrictMath.sin(angle) * (1L << 30))));
    }

    /** 旧版端口和备用方向同样只向前施工，远在背后的巨构不能淘汰可用方向。 */
    private boolean crossesSanctuary(Axis candidate) {
        return RootEndpointSite.crossesSanctuary(candidate, 0, sanctuaryAvoidance);
    }

    private boolean inside(int x, int z, int margin) {
        return Math.abs((long) x) + margin <= bounds.horizontalLimit() && Math.abs((long) z) + margin <= bounds.horizontalLimit();
    }

    private boolean inRing(Point3i origin) {
        long distance = FixedMath.distanceSquared(origin.x(), origin.z(), spawn.x(), spawn.z());
        // 取整后按实际距离复核，边界取自最内环和最外环。
        long inner = (long) RADII[0] * RADII[0];
        long outer = (long) RADII[RADII.length - 1] * RADII[RADII.length - 1];
        return distance >= inner && distance <= outer;
    }

    private void claimOwner() {
        if (owner == null) owner = Thread.currentThread();
        if (owner != Thread.currentThread()) throw new IllegalStateException("root continuation belongs to another lane");
    }

    private WallFailure notFound() {
        logPadRejects();
        return new WallFailure(FailureCode.ROOT_NOT_FOUND, "all frozen " + RADII[0] + ".."
                + RADII[RADII.length - 1] + " ring/footprint/axis candidates rejected (phase=" + phase
                + " candidates=" + candidateIndex + " ranked=" + lastRanked
                + " coarseInvalid=" + coarseInvalid + " coarseRejected=" + coarseRejected
                + " historicPass=" + coarseHistoric + " pads={" + padTally() + "})");
    }

    private String padTally() {
        return "censored=" + coarseRejectedCensored + " support=" + coarseRejectedSupport
                + " water=" + coarseRejectedWater + " relief=" + coarseRejectedRelief
                + " other=" + coarseRejectedOther;
    }
}
