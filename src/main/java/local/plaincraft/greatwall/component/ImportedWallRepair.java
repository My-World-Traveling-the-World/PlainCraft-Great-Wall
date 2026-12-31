package local.plaincraft.greatwall.component;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.diagnostics.CompiledAllocation;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 仅在原马道不通时执行。搜索空间限于本段已经落地的马道列，不借建筑、垛口或断口搭桥。 */
final class ImportedWallRepair {
    private static final BlockSpec AIR = new BlockSpec("minecraft:air", Map.of());
    private static final BlockSpec BRICK = new BlockSpec("minecraft:stone_bricks", Map.of());

    private ImportedWallRepair() {}

    private record Lane(Point3i feet, WallSection.ColumnContract column, SurfaceProbe.ColumnView terrain, int maxYExclusive) {
        boolean allows(int y) {
            if (y == feet.y()) return true;
            // 只调整墙顶两层或在低侧补一级。全部操作都留在原墙的 [地表, walkY + 3) 内。
            return y >= column.walkY() - 2 && y <= column.walkY() + 1
                    && y > terrain.highestNonPlantFeet() && y + 1 < maxYExclusive
                    && !terrain.protectedBetween(Math.min(y, feet.y()) - 1, Math.max(y, feet.y()) + 2)
                    && terrain.airOrReplaceablePlant(y) && terrain.airOrReplaceablePlant(y + 1);
        }
    }

    static List<Point3i> connect(List<VoxelIntent> voxels, ComponentInput input, ArcInterval interval,
            ImportedRibbonProjection projection, Station start, Station end) {
        var lanes = new HashMap<Point3i, Lane>();
        var feet = new HashSet<Point3i>();
        for (var v : voxels) {
            if (!v.walkable() || v.part() != Part.FLOOR || v.kind() != IntentKind.SOLID) continue;
            var p = v.pos();
            var column = projection.contract(p.x(), p.z());
            if (!ImportedWallRoutes.inside(column, interval)) continue;
            var key = atY(p, 0);
            var terrain = input.entranceEvidence().columns().get(key);
            if (terrain == null) throw new WallFailure(FailureCode.T0_MISSING, "马道缺少地形列 " + key);
            var foot = atY(p, p.y() + 1);
            lanes.put(key, new Lane(foot, column, terrain, input.entranceEvidence().bounds().maxYExclusive()));
            feet.add(foot);
        }
        var route = ImportedWallRoutes.path(feet, start, end, projection);
        if (!route.isEmpty()) return route;

        // 逆投影先得到实际列高。弧长截到 Q8 再插值可能刚好落在舍入边界另一侧。
        var changes = new HashMap<Point3i, Integer>();
        for (var entry : lanes.entrySet()) {
            var lane = entry.getValue();
            int deck = lane.column().walkY();
            int y = ImportedRibbonSection.projectedStair(input.stations(), lane.column()) == null ? deck : deck + 1;
            if (lane.feet().y() != y && lane.allows(y)) changes.put(entry.getKey(), y);
        }
        String mode = "landing";
        if (changes.isEmpty() || ImportedWallRoutes.path(adjusted(lanes, changes), start, end, projection).isEmpty()) {
            mode = "reroute";
            changes = replan(lanes, start, end, projection);
        }
        if (changes.isEmpty()) throw new WallFailure(FailureCode.OWNERSHIP_CONFLICT,
                "马道无安全通路 " + interval + " start=" + start.point() + " end=" + end.point() + " lanes=" + lanes.size());

        apply(voxels, input.stations(), lanes, changes);
        // 必须从最终方块重新找路，不能把规划的候选点直接当作通行凭证。
        feet.clear();
        for (var v : voxels) if (v.walkable() && lanes.containsKey(atY(v.pos(), 0))) {
            feet.add(atY(v.pos(), v.pos().y() + 1));
        }
        route = ImportedWallRoutes.path(feet, start, end, projection);
        if (route.isEmpty()) throw new WallFailure(FailureCode.OWNERSHIP_CONFLICT, "修复后马道不贯通 " + interval);
        GreatWallMod.LOGGER.info("[GreatWall:马道] WALL_WALKWAY_REPAIRED mode={} arc={} adjusted={} steps={}",
                mode, interval, changes.size(), route.size());
        return route;
    }

    private static Set<Point3i> adjusted(Map<Point3i, Lane> lanes, Map<Point3i, Integer> changes) {
        var result = new HashSet<Point3i>();
        lanes.forEach((key, lane) -> result.add(atY(key, changes.getOrDefault(key, lane.feet().y()))));
        return result;
    }

    private record Step(Point3i foot, int edits, int heightChange, int length, Step previous) {
        boolean uses(Point3i column) {
            for (var step = this; step != null; step = step.previous) {
                if (step.foot.x() == column.x() && step.foot.z() == column.z()) return true;
            }
            return false;
        }
    }

    private static final Comparator<Step> ORDER = Comparator.comparingInt(Step::edits)
            .thenComparingInt(Step::heightChange).thenComparingInt(Step::length)
            .thenComparing(Step::foot, ComponentAssembly.ORDER);

    /** 在整个可走区间内重新排坡。先最少改列，再最小升降，最后取短路，保留两端原有接点。 */
    private static HashMap<Point3i, Integer> replan(Map<Point3i, Lane> lanes, Station start, Station end,
            ImportedRibbonProjection projection) {
        var pending = new PriorityQueue<>(ORDER);
        var best = new HashMap<Point3i, Step>();
        for (var lane : lanes.values()) {
            if (!ImportedWallRoutes.atAnchor(lane.feet(), start, projection)) continue;
            var step = new Step(lane.feet(), 0, 0, 0, null);
            best.put(step.foot(), step);
            pending.add(step);
        }
        var result = new HashMap<Point3i, Integer>();
        while (!pending.isEmpty()) {
            var step = pending.remove();
            var p = step.foot();
            if (best.get(p) != step) continue;
            if (ImportedWallRoutes.atAnchor(p, end, projection) && lanes.get(atY(p, 0)).feet().equals(p)) {
                for (var cursor = step; cursor != null; cursor = cursor.previous()) {
                    var key = atY(cursor.foot(), 0);
                    if (!lanes.get(key).feet().equals(cursor.foot())) result.put(key, cursor.foot().y());
                }
                break;
            }
            for (var dir : ImportedWallRoutes.SIDES) {
                var key = new Point3i(p.x() + dir[0], 0, p.z() + dir[1]);
                var lane = lanes.get(key);
                if (lane == null || step.uses(key)) continue;
                for (int y = p.y() - 1; y <= p.y() + 1; y++) {
                    if (!lane.allows(y)) continue;
                    int delta = Math.abs(y - lane.feet().y());
                    var next = new Step(atY(key, y), step.edits() + (delta == 0 ? 0 : 1),
                            step.heightChange() + delta, step.length() + 1, step);
                    var old = best.get(next.foot());
                    if (old != null && ORDER.compare(old, next) <= 0) continue;
                    best.put(next.foot(), next);
                    pending.add(next);
                }
            }
        }
        return result;
    }

    private static void apply(List<VoxelIntent> voxels, List<Station> stations, Map<Point3i, Lane> lanes,
            Map<Point3i, Integer> changes) {
        int originalSize = voxels.size();
        for (int i = 0; i < originalSize; i++) {
            var v = voxels.get(i);
            var p = v.pos();
            var key = atY(p, 0);
            var y = changes.get(key);
            if (y == null) continue;
            var lane = lanes.get(key);
            if (p.y() < Math.min(y, lane.feet().y()) - 1) continue;
            boolean floor = p.y() == y - 1;
            boolean air = p.y() >= y;
            BlockSpec state = air ? AIR : BRICK;
            if (floor && y > lane.column().walkY()) {
                var stair = ImportedRibbonSection.projectedStair(stations, lane.column());
                if (stair != null) state = stair;
                CompiledAllocation.charge(256);
                voxels.add(new VoxelIntent(atY(p, y + 1), IntentKind.OWNED_VOID, Part.AIR, AIR,
                        v.component(), v.priority(), true, false));
            }
            voxels.set(i, new VoxelIntent(p, air ? IntentKind.OWNED_VOID : IntentKind.SOLID,
                    air ? Part.AIR : floor ? Part.FLOOR : Part.CORE, state, v.component(), v.priority(), true, floor));
        }
    }

    private static Point3i atY(Point3i p, int y) { return new Point3i(p.x(), y, p.z()); }
}
