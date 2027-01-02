package local.plaincraft.greatwall.terrain;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import local.plaincraft.greatwall.component.ImportedRibbonFootprint;
import local.plaincraft.greatwall.component.ImportedRibbonSection;
import local.plaincraft.greatwall.component.WallSection;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 在完整模板变成区块计划之前查最终落点，屋顶和地基也不能逃过结构保护。 */
final class ImportedConstructionGuard {
    private ImportedConstructionGuard() {}

    static BreakReason wallBreak(SurfaceProbe.ColumnView column, WallSection.ColumnContract contract,
            DimensionBounds limits, List<Station> stations, List<SiteRecord> sites) {
        int walkY = contract.walkY();
        int surface = column.highestNonPlantFeet();
        if (surface < limits.minY() || walkY >= limits.maxYExclusive()) return BreakReason.WORLD_LIMIT;
        if (surface >= walkY) return BreakReason.BURIED;
        boolean road = Math.abs(contract.lateralCell()) < 5;
        int top = walkY + 3;
        boolean lowCeiling = road && top <= limits.maxYExclusive() && !column.airOrReplaceablePlant(walkY + 2);
        if (top > limits.maxYExclusive() || lowCeiling || column.protectedBetween(surface, top)) {
            top = ImportedRibbonSection.topExclusive(stations, sites, contract);
            if (top > limits.maxYExclusive()) return BreakReason.WORLD_LIMIT;
            if (column.protectedBetween(surface, top)) return BreakReason.STRUCTURE_CONFLICT;
            if (lowCeiling && top > walkY + 2) return BreakReason.BURIED;
        }
        if (road && (!column.airOrReplaceablePlant(walkY) || !column.airOrReplaceablePlant(walkY + 1)))
            return BreakReason.BURIED;
        return SurfaceProbe.supportsFoundation(column, surface) ? null : BreakReason.NO_SUPPORT;
    }

    /** 深探后仍有薄海床时，只在同一墙带内借两侧实墩。短跨不能再充当下一跨的支点。 */
    static boolean canBridge(Point3i pos, RealizationPlanner.Input input, ImportedRibbonFootprint ribbon,
            DimensionBounds limits, List<Station> stations, List<SiteRecord> sites, List<BreakInterval> breaks) {
        var column = input.columns().get(pos);
        int bed = column.highestNonPlantFeet();
        if (!column.water(bed) || !column.solidSupport(bed - 1)) return false;
        return anchored(pos, 1, 0, input, ribbon, limits, stations, sites, breaks)
                || anchored(pos, 0, 1, input, ribbon, limits, stations, sites, breaks);
    }

    private static boolean anchored(Point3i pos, int dx, int dz, RealizationPlanner.Input input,
            ImportedRibbonFootprint ribbon, DimensionBounds limits, List<Station> stations, List<SiteRecord> sites,
            List<BreakInterval> breaks) {
        // 两端实墩之间最多八列。横向支撑也适用于顺墙延伸的狭窄水腔。
        int width = 1;
        for (int sign = -1; sign <= 1; sign += 2) {
            for (int step = 1; ; step++) {
                int x = pos.x() + dx * step * sign, z = pos.z() + dz * step * sign;
                var key = new Point3i(x, 0, z);
                var raw = input.columns().get(key);
                if (raw == null) return false;
                var target = ribbon.contract(x, z, stations.getFirst().globalSQ8(), stations.getLast().globalSQ8());
                if (target == null) return false;
                for (var gap : breaks) {
                    if (target.globalSQ8() >= gap.range().fromQ8() && target.globalSQ8() < gap.range().toQ8())
                        return false;
                }
                var view = ProtectedColumnView.wrap(raw, key, input.protectedBounds());
                var reason = wallBreak(view, target, limits, stations, sites);
                if (reason == null) break;
                int bed = view.highestNonPlantFeet();
                if (reason != BreakReason.NO_SUPPORT || !view.water(bed) || !view.solidSupport(bed - 1)) return false;
                width++;
                if (width > 8) return false;
            }
        }
        return true;
    }

    static ComponentVoxels validate(ComponentVoxels value, RealizationPlanner.Input input, DimensionBounds limits) {
        var columns = new HashMap<Point3i, SurfaceProbe.ColumnView>();
        for (var voxel : value.voxels()) {
            var p = voxel.pos();
            if (p.y() < limits.minY() || p.y() >= limits.maxYExclusive()
                    || Math.abs((long) p.x()) > limits.horizontalLimit() || Math.abs((long) p.z()) > limits.horizontalLimit())
                throw new WallFailure(FailureCode.OUT_OF_BOUNDS, "实物终态越界: " + value.id() + " " + p);
            var key = new Point3i(p.x(), 0, p.z());
            var column = columns.computeIfAbsent(key, ignored -> {
                var raw = input.columns().get(key);
                if (raw == null) throw new WallFailure(FailureCode.T0_MISSING, "实物终态缺列: " + value.id() + " " + key);
                return ProtectedColumnView.wrap(raw, key, input.protectedBounds());
            });
            if (column.protectedAt(p.y())) throw new WallFailure(FailureCode.OWNERSHIP_CONFLICT,
                    "实物终态触碰保护: " + value.id() + " " + p);
            if (voxel.kind() == IntentKind.OWNED_VOID && !column.airOrReplaceablePlant(p.y()))
                throw new WallFailure(FailureCode.OWNERSHIP_CONFLICT, "实物净空不能挖自然实心: " + value.id() + " " + p);
        }
        return value;
    }
}
