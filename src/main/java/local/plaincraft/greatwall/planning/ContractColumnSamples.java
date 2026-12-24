package local.plaincraft.greatwall.planning;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.Point2q;
import local.plaincraft.greatwall.model.WallTypes.Quality;

/** 楼址冻结后，将站表的分数坐标归并成真实方块列，精确复用已有自然地形证据。 */
final class ContractColumnSamples {
    private ContractColumnSamples() {}

    static Point2q columnPoint(Point2q point) {
        return new Point2q(Math.floorDiv(point.xQ8(), 256) * 256 + 128,
                Math.floorDiv(point.zQ8(), 256) * 256 + 128);
    }

    /** 只批量提交尚无完整参考证据的列，保持原站表首次出现的顺序。 */
    static List<WallFinePlanner.Target> missing(List<Point2q> points, Map<Point2q, ColumnSample> known) {
        var missing = new LinkedHashMap<Point2q, WallFinePlanner.Target>();
        for (var point : points) {
            var key = columnPoint(point);
            var sample = known.get(key);
            if (sample != null && sample.quality() == Quality.REFERENCE && !sample.upperCensored()) continue;
            missing.putIfAbsent(key, new WallFinePlanner.Target(
                    FixedMath.floorBlock(key.xQ8()), FixedMath.floorBlock(key.zQ8()), 0));
        }
        return List.copyOf(missing.values());
    }

    /** 真实采样包括截顶结果，仍交给原求高器裁决，不能把缺列或截顶伪装成有效地形。 */
    static Map<Point2q, ColumnSample> resolve(List<Point2q> points, Map<Point2q, ColumnSample> known,
            List<WallFinePlanner.FineColumn> sampled) {
        var columns = new HashMap<>(known);
        for (var column : sampled) {
            columns.put(new Point2q(column.x() * 256L + 128, column.z() * 256L + 128), column.sample());
        }
        for (var point : points) {
            var sample = columns.get(columnPoint(point));
            if (sample == null) throw new IllegalStateException("站表批采缺少真实地形列 " + point);
            columns.put(point, sample);
        }
        return columns;
    }
}
