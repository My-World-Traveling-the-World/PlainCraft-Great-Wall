package local.plaincraft.greatwall.planning;

import java.util.Arrays;
import java.util.List;
import local.plaincraft.greatwall.component.ImportedRibbonFootprint;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 按施工所用的墙带和实际楼脚重新取高。精采裙边及已传播的预排高度不充当地面。 */
final class WallTerrainProfile {
    private WallTerrainProfile() {}

    static int[] targets(SegmentPlan plan, FineHeightIndex terrain, WorldRecipe recipe, Runnable active) {
        int minimum = recipe.bounds().minY();
        boolean grounded = WallRecipeRules.groundedApproaches(recipe.config());
        var stations = plan.stations().stations();
        long[] arc = new long[stations.size()];
        int[] targets = new int[stations.size()];
        long end = WallRecipeRules.activeEnd(plan);
        for (int i = 0; i < stations.size(); i++) {
            active.run();
            var station = stations.get(i);
            arc[i] = station.globalSQ8();
            if (arc[i] > end) {
                // 收口后的插值余段无墙身，不能把远端山体传播回真实墙段。
                targets[i] = minimum;
                continue;
            }
            int x = FixedMath.floorBlock(station.point().xQ8()), z = FixedMath.floorBlock(station.point().zQ8());
            targets[i] = WallGrade.target(required(terrain, x, z), grounded, plan.sites(), arc[i]);
        }
        if (stations.size() < 2) return targets;
        if (WallRecipeRules.hasLandmarks(recipe.config().templateVersion()))
            trimSteepFill(targets, arc, end, stations, terrain);
        var ribbon = new ImportedRibbonFootprint(stations, plan.sites());
        long last = Math.min(end, arc[arc.length - 1]);
        long cell = 64L * 256;
        for (long from = Math.floorDiv(arc[0], cell) * cell; from < last; from += cell) {
            active.run();
            ribbon.forEach(Math.max(arc[0], from), Math.min(last, from + cell), (x, z, contract) -> {
                var column = terrain.at(x, z);
                // 极少数锐角的外沿落在初始窄带之外，仍由施工前的补采和净空检查裁决。
                if (column == null) return;
                int height = grounded && column.waterTopY().isPresent()
                        ? WallGrade.target(column, true, plan.sites(), contract.globalSQ8())
                        : Math.max(column.groundTopY() + WallGrade.BODY_HEIGHT,
                        column.waterTopY().orElse(Integer.MIN_VALUE));
                int index = Arrays.binarySearch(arc, contract.globalSQ8());
                if (index >= 0) {
                    targets[index] = Math.max(targets[index], height);
                } else {
                    // 在两站之间的窄峰必须约束插值两端，保证整幅墙身及水面净空。
                    int next = -index - 1;
                    targets[next - 1] = Math.max(targets[next - 1], height);
                    targets[next] = Math.max(targets[next], height);
                }
            });
        }
        for (var site : plan.sites()) {
            if (!ImportedSamplingFootprint.needsPlatform(plan, site, end)) continue;
            var bounds = ImportedSiteGeometry.bounds(site);
            int highest = minimum;
            for (int z = bounds.minZ(); z < bounds.maxZExclusive(); z++)
                for (int x = bounds.minX(); x < bounds.maxXExclusive(); x++)
                    highest = Math.max(highest, required(terrain, x, z).groundTopY());
            int platform = ImportedSiteHeightPolicy.platform(site, highest, recipe.config(),
                    p -> WallGrade.surface(required(terrain, p.x(), p.z())));
            long extent = ImportedSiteGeometry.extent(site.id()) * 256L;
            for (int i = 0; i < arc.length; i++) {
                if (WallRecipeRules.hasLandmarks(recipe.config().templateVersion()))
                    targets[i] = WallGrade.approach(targets[i], platform, site, arc[i]);
                if (!WallGrade.levelAt(site, arc[i], grounded)) continue;
                // 楼内站线只供投影，楼外直墙仍须由真实墙幅复核。
                boolean interior = Math.abs(arc[i] - site.globalSQ8()) < extent;
                targets[i] = grounded && interior ? platform : Math.max(targets[i], platform);
            }
        }
        return targets;
    }

    /** 从低处按两格升一级反推上坡线。只收回山头多垫的五层，随后用完整墙幅再核对硬底线。 */
    private static void trimSteepFill(int[] targets, long[] arc, long end, List<Station> stations, FineHeightIndex terrain) {
        // 以每层 512 个弧长单位累计，短于两格的站间距离也能在下一站参与升坡。
        long[] slope = new long[targets.length];
        slope[0] = targets[0] * 512L;
        for (int i = 1; i < arc.length && arc[i] <= end; i++)
            slope[i] = Math.min(targets[i] * 512L, slope[i - 1] + (arc[i] - arc[i - 1]));
        for (int i = arc.length - 1; i >= 0; i--) {
            if (arc[i] > end) continue;
            if (i + 1 < arc.length && arc[i+1] <= end)
                slope[i] = Math.min(slope[i], slope[i + 1] + (arc[i + 1] - arc[i]));
            int allowed = Math.toIntExact(Math.floorDiv(slope[i], 512L));
            if (allowed >= targets[i]) continue;
            var point = stations.get(i).point();
            var column = required(terrain, FixedMath.floorBlock(point.xQ8()), FixedMath.floorBlock(point.zQ8()));
            if (column.waterTopY().isEmpty())
                targets[i] = Math.max(column.groundTopY() + WallGrade.BODY_HEIGHT, allowed);
        }
    }

    private static ColumnSample required(FineHeightIndex terrain, int x, int z) {
        var column = terrain.at(x, z);
        if (column == null) throw new WallFailure(FailureCode.T0_MISSING, "定高缺少墙心或楼脚精采列 " + x + "," + z);
        return column;
    }
}
