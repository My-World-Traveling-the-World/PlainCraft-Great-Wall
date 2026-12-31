package local.plaincraft.greatwall.component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 从真实施工脚点证明贯通，不能用“没有声明路线”绕过马道完整性检查。 */
final class ImportedWallRoutes {
    static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private ImportedWallRoutes() {}

    static List<List<Point3i>> prove(List<VoxelIntent> voxels, ComponentInput input,
            List<ArcInterval> intervals, ImportedRibbonProjection projection) {
        var result = new ArrayList<List<Point3i>>();
        for (var interval : intervals) {
            if (interval.toQ8() - interval.fromQ8() < 3L * 256) continue;
            var a = ImportedRibbonSection.at(input.stations(), interval.fromQ8() + 256);
            var b = ImportedRibbonSection.at(input.stations(), interval.toQ8() - 256);
            var feet = new HashSet<Point3i>();
            for (var v : voxels) if (v.walkable()) {
                var p = v.pos();
                if (intervals.size() > 1 && !inside(projection.contract(p.x(), p.z()), interval)) continue;
                feet.add(new Point3i(p.x(), p.y() + 1, p.z()));
            }
            // 优先沿用已发布的路线与构件摘要。最近的单点不通时，允许同一端面横向换道。
            var route = path(feet, a, b, null);
            if (route.isEmpty()) {
                route = ImportedWallRepair.connect(voxels, input, interval, projection, a, b);
            }
            result.add(route);
        }
        return List.copyOf(result);
    }

    static boolean inside(WallSection.ColumnContract column, ArcInterval interval) {
        return column != null && column.globalSQ8() >= interval.fromQ8() && column.globalSQ8() < interval.toQ8();
    }

    static List<Point3i> path(Set<Point3i> feet, Station a, Station b, ImportedRibbonProjection alternatives) {
        var starts = anchors(feet, a, alternatives);
        var ends = anchors(feet, b, alternatives);
        if (starts.isEmpty() || ends.isEmpty()) return List.of();
        var parent = new HashMap<Point3i, Point3i>();
        var pending = new ArrayDeque<Point3i>();
        for (var start : starts) {
            // 每个连通区只搜一次，优先保留离端面中心最近的可用接点。
            if (parent.putIfAbsent(start, start) != null) continue;
            pending.add(start);
            while (!pending.isEmpty() && !parent.containsKey(ends.getFirst())) {
                var p = pending.removeFirst();
                for (var dir : SIDES) {
                    for (int dy = -1; dy <= 1; dy++) {
                        var next = new Point3i(p.x() + dir[0], p.y() + dy, p.z() + dir[1]);
                        if (feet.contains(next) && parent.putIfAbsent(next, p) == null) pending.addLast(next);
                    }
                }
            }
            for (var to : ends) if (parent.containsKey(to)) {
                var route = new ArrayList<Point3i>();
                for (var p = to; !p.equals(start); p = parent.get(p)) route.add(p);
                route.add(start);
                Collections.reverse(route);
                return List.copyOf(route);
            }
        }
        return List.of();
    }

    private static List<Point3i> anchors(Set<Point3i> feet, Station station, ImportedRibbonProjection alternatives) {
        var order = Comparator.<Point3i>comparingLong(p -> distance(p, station.point())).thenComparing(ComponentAssembly.ORDER);
        var candidates = feet.stream().filter(p -> atAnchor(p, station, alternatives));
        return alternatives == null ? candidates.min(order).stream().toList() : candidates.sorted(order).toList();
    }

    static boolean atAnchor(Point3i p, Station station, ImportedRibbonProjection alternatives) {
        if (Math.abs(p.y() - station.walkY()) > 1) return false;
        if (distance(p, station.point()) <= 640L * 640) return true;
        if (alternatives == null) return false;
        // 只沿同一端面拓宽到两侧马道。放大圆形半径会沿墙长方向跨过缺口。
        var column = alternatives.contract(p.x(), p.z());
        return column != null && Math.abs(column.lateralCell()) < PairedWallProfile.HALF
                && Math.abs(column.globalSQ8() - station.globalSQ8()) < 256;
    }

    private static long distance(Point3i p, Point2q target) {
        long dx = p.x() * 256L + 128 - target.xQ8(), dz = p.z() * 256L + 128 - target.zQ8();
        return dx * dx + dz * dz;
    }
}
