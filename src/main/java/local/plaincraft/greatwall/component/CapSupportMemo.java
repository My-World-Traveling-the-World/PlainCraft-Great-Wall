package local.plaincraft.greatwall.component;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import local.plaincraft.greatwall.geometry.Rasterizer;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 同一收口可能横跨多个归属单元。只记四个朝向各自缺支撑的位置，每次用当前地形和保护范围复查。 */
public final class CapSupportMemo {
    private final Map<Frame, Point3i[]> witnesses = new HashMap<>();

    /** 每个朝向都查到明确反例才跳过构件。缺证据、地形变化或任一方向可用时交回完整编译。 */
    public Point3i unsupported(Frame frame, Function<Point3i, ProbeResult> sample) {
        var previous = witnesses.get(frame);
        if (previous != null) {
            for (var point : previous) {
                if (!invalid(point, sample.apply(point))) return null;
            }
            return previous[0];
        }
        var points = new Point3i[4];
        for (int variant = 0; variant < points.length; variant++) {
            var ramp = EndCap.rampFrame(EndCap.bodyFrame(frame, variant), variant);
            points[variant] = firstUnsupported(ramp, sample);
            if (points[variant] == null) return null;
        }
        witnesses.put(frame, points);
        return points[0];
    }

    private static Point3i firstUnsupported(Frame frame, Function<Point3i, ProbeResult> sample) {
        var exit = Ramp.EXIT;
        var box = Rasterizer.worldBounds(frame, new Bounds(exit.minX(), -33, exit.minZ(), exit.maxX(), 3, exit.maxZ()));
        for (int z = box.minZ(); z < box.maxZExclusive(); z++) {
            for (int x = box.minX(); x < box.maxXExclusive(); x++) {
                var point = new Point3i(x, frame.walkY(), z);
                if (!exit.contains(Rasterizer.localCell(frame, point))) continue;
                var probe = sample.apply(point);
                if (probe == null) return null;
                if (invalid(point, probe)) return point;
            }
        }
        return null;
    }

    private static boolean invalid(Point3i point, ProbeResult probe) {
        return probe != null && !GroundEntranceContract.valid(probe, point.y(), point.y() - 20);
    }

    public long retainedBytes() { return 320L * witnesses.size(); }
    public void clear() { witnesses.clear(); }
}
