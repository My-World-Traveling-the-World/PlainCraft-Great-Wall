package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.SeaShore;

/** 全窗精采结束后一次求最低缓坡上包络，段缝和楼台可以一起抬高，施工只照冻结结果落块。 */
public final class WindowHeightEnvelope {
    private static final String ZERO = "0".repeat(64);
    private record Node(Station station, int height) {}

    static List<SegmentPlan> solve(WorldRecipe recipe, List<SegmentPlan> plans, FineHeightIndex terrain) {
        return solve(recipe, plans, terrain, StructureObstacleIndex.empty(0));
    }

    public static List<SegmentPlan> solve(WorldRecipe recipe, List<SegmentPlan> plans, FineHeightIndex terrain,
            StructureObstacleIndex obstacles) {
        return solve(recipe, plans, terrain, obstacles, () -> {});
    }

    /** 后台求解逐站确认会话仍有效，关闭时及时丢弃未冻结的窗口。 */
    public static List<SegmentPlan> solve(WorldRecipe recipe, List<SegmentPlan> plans, FineHeightIndex terrain,
            StructureObstacleIndex obstacles, Runnable active) {
        active.run();
        if (!WallRecipeRules.landFirst(recipe.config()) || plans.isEmpty()) return plans;
        var sorted = plans.stream().sorted(Comparator.comparingLong(p -> p.geometry().key().index())).toList();
        var nodes = new TreeMap<Long, Node>();
        var sites = sorted.stream().flatMap(p -> p.sites().stream()).filter(s -> s.state() == SiteState.PLANNED).toList();
        boolean follow = WallRecipeRules.terrainFollowing(recipe.config());
        boolean grounded = WallRecipeRules.groundedApproaches(recipe.config());
        for (var plan : sorted) {
            int[] targets = follow ? WallTerrainProfile.targets(plan, terrain, recipe, active)
                    : legacyTargets(plan, terrain, active);
            int index = 0;
            for (var station : plan.stations().stations()) {
                nodes.merge(station.globalSQ8(), new Node(station, targets[index++]),
                        (a, b) -> new Node(a.station(), Math.max(a.height(), b.height())));
            }
        }
        var list = new ArrayList<>(nodes.values());
        int[] heights = list.stream().mapToInt(Node::height).toArray();
        if (follow) {
            var stations = list.stream().map(Node::station).toList();
            var levelArms = new ArrayList<ArcInterval>();
            if (grounded) {
                // 水关拱脚贴水面。两岸坡度由同一个纵坡求解器处理，旧版短跨的填基不再叠到水关上。
                if (!WallRecipeRules.hasLandmarks(recipe.config().templateVersion()))
                    WallGrade.alignBanks(stations, terrain, heights);
                for (var plan : sorted)
                    levelArms.addAll(SeaShore.levelArms(plan.geometry(), plan.prefix().lengthBeforeQ8()));
            }
            WallGrade.solve(stations, sites, heights, grounded, levelArms);
        } else legacyGrade(list, sites, heights);
        var solved = new TreeMap<Long, Integer>();
        for (int i = 0; i < list.size(); i++) {
            // 马道最高实体是 W+2，W=maxYExclusive-3 仍完整落在世界内。
            if (heights[i] > recipe.bounds().maxYExclusive() - 3)
                throw new WallFailure(FailureCode.OUT_OF_BOUNDS, "缓坡抬升超过世界高度上限");
            solved.put(list.get(i).station().globalSQ8(), heights[i]);
        }
        var result = new ArrayList<SegmentPlan>();
        var binder = new SiteScheduler(recipe);
        for (var plan : sorted) {
            active.run();
            var stations = plan.stations().stations().stream().map(s -> new Station(s.globalSQ8(), s.point(),
                    solved.get(s.globalSQ8()), s.flags() & ~16)).toList();
            // 原来由硬段缝产生的坡度缺口已可解；世界边界等真实断口仍保留。
            var breaks = plan.stations().breaks().stream().filter(b -> b.reason() != BreakReason.SLOPE).toList();
            var raw = new StationTable(stations, breaks, ZERO, plan.stations().biomeKeys());
            var table = new StationTable(stations, breaks, DeterministicHash.sha256(CanonicalCodec.stations(raw)), raw.biomeKeys());
            var bound = new ArrayList<SiteRecord>();
            for (var site : binder.bindHeights(plan.sites(), table, solved)) {
                if (site.state() == SiteState.PLANNED) {
                    var box = ImportedSiteGeometry.bounds(site);
                    var reason = box.maxYExclusive() > recipe.bounds().maxYExclusive() ? BreakReason.WORLD_LIMIT
                            : obstacles.intersects(box, box.minY(), box.maxYExclusive()) ? BreakReason.STRUCTURE_CONFLICT : null;
                    if (reason != null) {
                        // 起点是唯一的出墙端面；普通楼终态放不下时保留已经精采、解坡的连续马道。
                        if (site.id().kind() == SiteKind.FORT && site.id().ordinal() == 0)
                            throw new WallFailure(reason == BreakReason.WORLD_LIMIT ? FailureCode.OUT_OF_BOUNDS : FailureCode.OWNERSHIP_CONFLICT,
                                    "起点澄海楼缓坡终态不合格 reason=" + reason + " bounds=" + box);
                        site = new SiteRecord(site.id(), site.globalSQ8(), site.frame(), box, SiteState.SUPPRESSED,
                                site.absorbedBy(), java.util.Optional.of(reason));
                    }
                }
                bound.add(site);
            }
            var rawPlan = new SegmentPlan(plan.geometry(), plan.prefix(), table, bound, ZERO);
            result.add(new SegmentPlan(plan.geometry(), plan.prefix(), table, bound,
                    DeterministicHash.sha256(CanonicalCodec.plan(rawPlan))));
        }
        return List.copyOf(result);
    }

    /** 历史配方以原站高和十七格方形采样上界定高。 */
    private static int[] legacyTargets(SegmentPlan plan, FineHeightIndex terrain, Runnable active) {
        int[] targets = new int[plan.stations().stations().size()];
        int index = 0;
        for (var station : plan.stations().stations()) {
            active.run();
            int x = FixedMath.floorBlock(station.point().xQ8()), z = FixedMath.floorBlock(station.point().zQ8());
            int target = station.walkY();
            long local = station.globalSQ8() - plan.prefix().lengthBeforeQ8();
            boolean sampled = plan.geometry().terminal().map(t -> local <= t.localSQ8() + 32L * 256).orElse(true);
            for (int dz = -8; sampled && dz <= 8; dz++) for (int dx = -8; dx <= 8; dx++) {
                var column = terrain.at(x + dx, z + dz);
                if (column == null) throw new WallFailure(FailureCode.T0_MISSING, "缓坡求解缺少墙宽精采列");
                target = Math.max(target, Math.max(column.groundTopY() + 20, column.waterTopY().orElse(Integer.MIN_VALUE)));
            }
            targets[index++] = target;
        }
        return targets;
    }

    private static void legacyGrade(List<Node> list, List<SiteRecord> sites, int[] heights) {
        long[] limits = new long[list.size()];
        for (int i = 1; i < list.size(); i++) {
            long a = list.get(i - 1).station().globalSQ8(), b = list.get(i).station().globalSQ8();
            limits[i] = (b - a) / 1024;
            for (var site : sites) if (ImportedSiteGeometry.levelAt(site, a) && ImportedSiteGeometry.levelAt(site, b)) {
                limits[i] = 0; break;
            }
        }
        for (int i = 1; i < heights.length; i++) heights[i] = Math.toIntExact(Math.max(heights[i], heights[i - 1] - limits[i]));
        for (int i = heights.length - 2; i >= 0; i--) heights[i] = Math.toIntExact(Math.max(heights[i], heights[i + 1] - limits[i + 1]));
    }
}
