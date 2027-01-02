package local.plaincraft.greatwall.component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongFunction;
import local.plaincraft.greatwall.decay.DecayField;
import local.plaincraft.greatwall.diagnostics.CompiledAllocation;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.minecraft.core.Direction;

/** 沿最终墙线反向栅格化配套剖面，整段生成后再按区块裁切，不以区块坐标重置垛口。 */
public final class ImportedRibbonSection implements IntervalWallTemplate {
    private static final BlockSpec AIR = new BlockSpec("minecraft:air", Map.of());
    private final DecayField decay;

    public ImportedRibbonSection(long seed) { decay = new DecayField(seed); }

    @Override public Bounds localBounds(ComponentInput input) { return new Bounds(-32, -15, -5, 32, 3, 6); }

    @Override public ComponentVoxels compile(ComponentInput input) {
        long s = input.site().globalSQ8();
        var interval = new ArcInterval(Math.max(0, s - 32L * 256), s + 32L * 256);
        return compileIntervals(input, List.of(interval), List.of(interval), ignored -> input.decay(), List.of(), List.of());
    }

    @Override public ComponentVoxels compileIntervals(ComponentInput input, List<ArcInterval> intervals,
            List<ArcInterval> walkable, LongFunction<DecaySample> samples, List<Frame> gates, List<SiteRecord> sites) {
        return compileIntervals(input, intervals, walkable, samples, gates, sites,
                new ImportedRibbonProjection(input.stations(), sites));
    }

    /** 同一次实现复用精确投影，避免取证后再为落块重复建树。 */
    public ComponentVoxels compileIntervals(ComponentInput input, List<ArcInterval> intervals,
            List<ArcInterval> walkable, LongFunction<DecaySample> samples, List<Frame> gates,
            List<SiteRecord> sites, ImportedRibbonProjection projection) {
        return compileIntervals(input, intervals, walkable, samples, gates, sites, projection, Set.of());
    }

    public ComponentVoxels compileIntervals(ComponentInput input, List<ArcInterval> intervals,
            List<ArcInterval> walkable, LongFunction<DecaySample> samples, List<Frame> gates,
            List<SiteRecord> sites, ImportedRibbonProjection projection, Set<Point3i> bridgeColumns) {
        var stations = input.stations();
        long from = Math.max(stations.getFirst().globalSQ8(), Math.max(0, input.site().globalSQ8() - 32L * 256));
        long to = Math.min(stations.getLast().globalSQ8(), input.site().globalSQ8() + 32L * 256);
        var phases = new ImportedRibbonPhase(sites, from, to);
        var footprint = new ImportedRibbonFootprint(stations, sites, projection);
        var scanBounds = footprint.bounds(from, to);
        int x0 = scanBounds.minX(), z0 = scanBounds.minZ(), x1 = scanBounds.maxXExclusive(), z1 = scanBounds.maxZExclusive();
        int y0 = scanBounds.minY(), y1 = scanBounds.maxYExclusive();
        var voxels = new ArrayList<VoxelIntent>();
        var columns = input.entranceEvidence().columns();
        long identity = ComponentAssembly.identityHash(input.site().id());
        for (int z = z0; z < z1; z++) for (int x = x0; x < x1; x++) {
            var contract = footprint.contract(x, z, from, to);
            if (contract == null) continue;
            long s = contract.globalSQ8();
            int lateral = contract.lateralCell(), w = contract.walkY();
            if (!contains(intervals, s)) continue;
            var key = new Point3i(x, 0, z);
            var column = columns.get(key);
            if (column == null) throw new WallFailure(FailureCode.T0_MISSING, "配套墙缺少终态列证据: " + x + "," + z);
            int surface = column.highestNonPlantFeet();
            boolean bridge = bridgeColumns.contains(key);
            if (bridge) {
                // 双侧墙基承担短跨。水面下保留一层横梁，避免在薄壳上砌出悬空长墩。
                while (surface + 1 < w && column.water(surface + 1)) surface++;
            } else if (!SurfaceProbe.supportsFoundation(column, surface))
                throw new WallFailure(FailureCode.OWNERSHIP_CONFLICT, "配套墙没有有效承重面: " + x + "," + z);
            if (surface >= w) throw new WallFailure(FailureCode.OWNERSHIP_CONFLICT, "配套墙马道撞入自然地表: " + x + "," + z);
            var tangent = tangent(stations, s);
            Direction side = Math.abs(tangent[0]) >= Math.abs(tangent[1])
                    ? tangent[0] >= 0 ? Direction.SOUTH : Direction.NORTH
                    : tangent[1] >= 0 ? Direction.WEST : Direction.EAST;
            int phase = phases.at(s);
            var stair = slopeFloor(stations, s, at(stations, s).walkY(), tangent);
            boolean seam = false;
            for (var site : sites) if (site.state() == SiteState.PLANNED) {
                var ports = ImportedSiteGeometry.layout(site).ports();
                for (int p = 0; p < ports.size(); p++) {
                    long portS = ImportedSiteGeometry.portArc(site, p);
                    boolean inlet = p == 0 && (ports.size() == 2 || site.id().kind() == SiteKind.COAST);
                    long distance = inlet ? portS - s : s - portS;
                    if (distance > 0 && distance <= ImportedSiteGeometry.STRAIGHT * 256L) {
                        // 端面只决定哪侧垛口和完好状态，节拍由连续相位契约统一拥有。
                        side = ports.get(p).merlonSide();
                        seam = true;
                    }
                }
            }
            boolean approach = false;
            for (var site : sites) if (site.state() == SiteState.PLANNED
                    && Math.abs(site.globalSQ8() - s) <= ImportedSiteGeometry.reach(site.id()) * 256L) approach = true;
            var sample = seam || approach ? new DecaySample(DecayState.INTACT, 0, 20) : samples.apply(s);
            boolean functional = sample.state() == DecayState.INTACT || sample.state() == DecayState.PARTIAL;
            y0 = Math.min(y0, surface);
            for (int y = surface; y < w + 3; y++) {
                int profileY = y - w + PairedWallProfile.FEET;
                var state = profileY < 0 ? PairedWallProfile.at(phase, lateral, 0, side)
                        : PairedWallProfile.at(phase, lateral, profileY, side);
                boolean roadColumn = Math.abs(lateral) < 5 && functional;
                // 楼梯必须放在低平台之上；替换其地板会挖低半格，产生横贯马道的槽。
                boolean floor = roadColumn && (stair == null ? profileY == 14 : profileY == 15);
                if (floor && stair != null) state = stair;
                Part part = profileY < 0 ? Part.FOUNDATION : floor ? Part.FLOOR
                        : profileY >= 15 ? Part.PARAPET : Part.CORE;
                // 实地补基只从墙身或基础向下填，跨洞梁底按拱顶保留过水空间。
                if (bridge && y == surface && !floor) part = Part.ARCH;
                IntentKind kind = IntentKind.SOLID;
                if (state == null) {
                    if (!functional || Math.abs(lateral) >= 5 || profileY < 15 || profileY > 16) continue;
                    state = AIR; part = Part.AIR; kind = IntentKind.OWNED_VOID;
                }
                // 普通墙从真实河床向上填水，才能在河湖保持完整墙基；固体地形仍不挖。
                if (profileY < 0 && !column.airOrReplaceablePlant(y) && !column.water(y)) continue;
                boolean required = functional && (part == Part.FLOOR || part == Part.AIR || profileY < 15);
                var local = new Point3i(Math.toIntExact(Math.floorDiv(s - from, 256)), y - w - 5, lateral);
                if (!decay.keep(sample, part, local, s, identity, required)) continue;
                CompiledAllocation.charge(256);
                voxels.add(new VoxelIntent(new Point3i(x, y, z), kind, part, state, input.site().id(), 400, required, floor));
            }
        }
        var bounds = new Bounds(x0, y0, z0, x1, y1, z1);
        var routes = ImportedWallRoutes.prove(voxels, input, walkable, projection);
        return ComponentAssembly.hashed(input.site().id(), bounds, voxels, List.of(), List.of(), routes);
    }

    private static boolean contains(List<ArcInterval> intervals, long s) {
        return intervals.stream().anyMatch(interval -> s >= interval.fromQ8() && s < interval.toQ8());
    }

    static BlockSpec projectedStair(List<Station> stations, WallSection.ColumnContract column) {
        long s = column.globalSQ8();
        return slopeFloor(stations, s, column.walkY(), tangent(stations, s));
    }

    /** 仅在保护盒或世界上沿贴近墙顶时，按实际垛口和楼梯断面确定所需上界。 */
    public static int topExclusive(List<Station> stations, List<SiteRecord> sites, WallSection.ColumnContract column) {
        long s = column.globalSQ8();
        int lateral = column.lateralCell(), w = column.walkY();
        if (Math.abs(lateral) < PairedWallProfile.HALF) {
            boolean stair = slopeSign(stations, s, at(stations, s).walkY()) != 0;
            return w + (stair ? 3 : 2);
        }
        int phase = lateral < 0 ? 0 : new ImportedRibbonPhase(sites, s, s + 256).at(s);
        for (int y = PairedWallProfile.HEIGHT - 1; y > PairedWallProfile.FEET; y--) {
            if (PairedWallProfile.at(phase, lateral, y, Direction.SOUTH) != null)
                return w + y - PairedWallProfile.FEET + 1;
        }
        return w + 1;
    }

    private static int slopeSign(List<Station> stations, long s, int w) {
        int next = at(stations, Math.min(stations.getLast().globalSQ8(), s + 256)).walkY();
        int previous = at(stations, Math.max(stations.getFirst().globalSQ8(), s - 256)).walkY();
        // 采样点的高度差不能代替实际方块的连通性。压缩的转角由落块后的马道规划处理。
        return next > w ? 1 : previous > w ? -1 : 0;
    }

    private static BlockSpec slopeFloor(List<Station> stations, long s, int w, long[] tangent) {
        int sign = slopeSign(stations, s, w);
        if (sign == 0) return null;
        var facing = Math.abs(tangent[0]) >= Math.abs(tangent[1])
                ? tangent[0] * sign >= 0 ? Direction.EAST : Direction.WEST
                : tangent[1] * sign >= 0 ? Direction.SOUTH : Direction.NORTH;
        return new BlockSpec("minecraft:stone_brick_stairs", Map.of("facing", facing.getName(), "half", "bottom",
                "shape", "straight", "waterlogged", "false"));
    }

    private static long[] tangent(List<Station> stations, long s) {
        int i = edge(stations, s);
        var a = stations.get(i); var b = stations.get(i + 1);
        return new long[] {b.point().xQ8() - a.point().xQ8(), b.point().zQ8() - a.point().zQ8()};
    }

    private static int edge(List<Station> stations, long s) {
        int lo = 0, hi = stations.size() - 1;
        while (lo + 1 < hi) {
            int mid = (lo + hi) >>> 1;
            if (stations.get(mid).globalSQ8() <= s) lo = mid; else hi = mid;
        }
        return lo;
    }

    static Station at(List<Station> stations, long s) {
        int i = edge(stations, s);
        var a = stations.get(i); var b = stations.get(i + 1);
        long t = s - a.globalSQ8(), span = b.globalSQ8() - a.globalSQ8();
        return new Station(s, new Point2q(a.point().xQ8() + FixedMath.mulDiv(b.point().xQ8() - a.point().xQ8(), t, span),
                a.point().zQ8() + FixedMath.mulDiv(b.point().zQ8() - a.point().zQ8(), t, span)),
                a.walkY() + (int) FixedMath.roundDiv((long) (b.walkY() - a.walkY()) * t, span), 0);
    }
}
