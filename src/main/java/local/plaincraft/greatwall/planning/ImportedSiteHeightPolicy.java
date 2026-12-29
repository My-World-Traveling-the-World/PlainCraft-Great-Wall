package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.ToIntFunction;
import local.plaincraft.greatwall.component.ImportedGateAccess;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.component.ImportedTowerBody;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 平台高度由地形决定；楼体超界只能拒绝整站，不能压低平台或裁掉屋顶。 */
final class ImportedSiteHeightPolicy {
    record Result(List<SiteRecord> sites, List<BreakInterval> breaks, Map<SiteId, Integer> platforms) {}

    static Result apply(WorldRecipe recipe, List<SiteRecord> sites, Map<Point2q, ColumnSample> columns,
            long start, long end) {
        var accepted = new ArrayList<SiteRecord>();
        var breaks = new ArrayList<BreakInterval>();
        var platforms = new HashMap<SiteId, Integer>();
        boolean adaptive = WallRecipeRules.landFirst(recipe.config());
        for (var site : sites) {
            if (site.state() != SiteState.PLANNED) { accepted.add(site); continue; }
            var box = ImportedSiteGeometry.bounds(site);
            int highest = Integer.MIN_VALUE;
            boolean unsafe = false;
            for (int z = box.minZ(); z < box.maxZExclusive(); z++)
                for (int x = box.minX(); x < box.maxXExclusive(); x++) {
                    var point = new Point2q((long) x * 256 + 128, (long) z * 256 + 128);
                    var column = columns.get(point);
                    if (column == null) throw new IllegalArgumentException("missing frozen platform column " + point);
                    highest = Math.max(highest, column.groundTopY());
                    // 粗选网格可能跳过一格窄水或截断列，不能据此批准整座楼。
                    if (adaptive && !usableColumn(column, site.id().kind())) unsafe = true;
                }
            if (site.id().kind() == SiteKind.SLUICE && !wetChannel(site, columns)) unsafe = true;
            int platform = platform(site, highest, recipe.config(), columns);
            long low = platform + box.minY() - site.frame().walkY();
            long high = platform + box.maxYExclusive() - site.frame().walkY();
            if (!unsafe && low >= recipe.bounds().minY() && high <= recipe.bounds().maxYExclusive()) {
                accepted.add(site);
                platforms.put(site.id(), platform);
            } else {
                accepted.add(new SiteRecord(site.id(), site.globalSQ8(), site.frame(), site.bounds(),
                        SiteState.SUPPRESSED, site.absorbedBy(), Optional.of(unsafe ? BreakReason.NO_SUPPORT : BreakReason.WORLD_LIMIT)));
                // 新世界尚未落块，撤掉楼位后可用原墙线；水文和墙本身的保护仍单独裁决。
                if (adaptive) continue;
                // 留出整座楼和接引范围，不能在拒绝后的原路线中塞入一堵没有端口的普通墙。
                long reach = ImportedSiteGeometry.reach(site.id()) * 256L;
                long from = Math.max(start, site.globalSQ8() - reach), to = Math.min(end, site.globalSQ8() + reach);
                if (to > from) breaks.add(new BreakInterval(new ArcInterval(from, to),
                        BreakReason.WORLD_LIMIT, BreakScope.PLANNED));
            }
        }
        return new Result(List.copyOf(accepted), List.copyOf(breaks), Map.copyOf(platforms));
    }

    static int platform(SiteRecord site, int highest, GenerationConfig config, Map<Point2q, ColumnSample> columns) {
        return platform(site, highest, config, p -> WallGrade.surface(columns.get(
                new Point2q((long) p.x() * 256 + 128, (long) p.z() * 256 + 128))));
    }

    static int platform(SiteRecord site, int highest, GenerationConfig config, ToIntFunction<Point3i> surface) {
        if (WallRecipeRules.groundedApproaches(config) && site.id().kind() == SiteKind.GATE) {
            // 门楼底面两角本就留空。用两个梯口、实际踏步和整段门洞定高，极高岩壁仍须低于马道。
            int entrance = ImportedGateAccess.requiredBase(ImportedSiteGeometry.layout(site), surface);
            return Math.max(entrance + WallGrade.BODY_HEIGHT, highest + 1);
        }
        if (WallRecipeRules.hasLandmarks(config.templateVersion())) {
            // 关城后院比前墙窄，烽燧与主墙之间也有空地。院外山包不能抬升整座楼。
            if (site.id().kind() == SiteKind.PASS || site.id().kind() == SiteKind.CAMP
                    || site.id().kind() == SiteKind.SIGNAL || site.id().kind() == SiteKind.POST_HOUSE) {
                var layout = ImportedSiteGeometry.layout(site);
                int floor = ImportedGateAccess.stairBase(site, config.templateVersion(), surface);
                for (var p : ImportedTowerBody.foundationColumns(layout.asset(), config.templateVersion())) {
                    boolean wall = switch (site.id().kind()) {
                        case PASS -> p.x() < 12 || p.x() > 104;
                        case CAMP -> p.z() > 40;
                        default -> p.z() < 11;
                    };
                    int ground = surface.applyAsInt(layout.place(p));
                    floor = Math.max(floor, wall ? ground - WallGrade.BASE_ALLOWANCE : ground);
                }
                // 中门净空列没有底板，另核实穿行高度，避免通道被原地形埋住。
                if (site.id().kind() == SiteKind.PASS) {
                    for (int z = 53; z <= 71; z++) for (int x = 53; x <= 63; x++)
                        floor = Math.max(floor, surface.applyAsInt(layout.place(new Point3i(x, 0, z))));
                }
                return floor + WallGrade.BODY_HEIGHT;
            }
            // 按楼周天然地表的中位数落脚。孤立高点可嵌入实心墙基，入口另按真实踏步逐列校正。
            var b = ImportedSiteGeometry.bounds(site);
            int[] samples = new int[25];
            for (int i = 0; i < samples.length; i++) {
                int x = b.minX() + (i % 5) * (b.maxXExclusive() - b.minX() - 1) / 4;
                int z = b.minZ() + (i / 5) * (b.maxZExclusive() - b.minZ() - 1) / 4;
                samples[i] = surface.applyAsInt(new Point3i(x, 0, z));
            }
            java.util.Arrays.sort(samples);
            int base = Math.max(samples[samples.length / 2], highest - WallGrade.BASE_ALLOWANCE);
            return Math.max(base, ImportedGateAccess.stairBase(site, config.templateVersion(), surface)) + WallGrade.BODY_HEIGHT;
        }
        return Math.addExact(highest, WallGrade.BODY_HEIGHT);
    }

    /** 一层浅水可由实际楼基填实；深水、未知河床及断续支撑继续交给另一个楼址。 */
    static boolean usableColumn(ColumnSample column) {
        return usableColumn(column, SiteKind.GATE);
    }

    static boolean usableColumn(ColumnSample column, SiteKind kind) {
        if (column.upperCensored() || column.quality() != Quality.REFERENCE) return false;
        if (column.waterTopY().isEmpty()) return true;
        return column.hasContinuousFoundation() && column.bedTopY().isPresent()
                && column.bedTopY().getAsInt() == column.groundTopY()
                && (kind == SiteKind.SLUICE || kind == SiteKind.COAST
                || (long) column.waterTopY().getAsInt() - column.groundTopY() == 1);
    }

    /** 水关沿实际旋转后的三孔复核水面。至少一条纵列从墙前通到墙后，不能把拱架在干岸上。 */
    static boolean wetChannel(SiteRecord site, Map<Point2q, ColumnSample> columns) {
        var layout = ImportedSiteGeometry.layout(site);
        for (int x = 19; x <= 63; x++) {
            int offset = Math.abs(x - 41);
            if (offset > 7 && offset < 12) continue;
            boolean open = true;
            for (int z = 0; z <= 20; z++) {
                var p = layout.place(new Point3i(x, 0, z));
                var c = columns.get(new Point2q(p.x() * 256L + 128, p.z() * 256L + 128));
                if (c.waterTopY().isEmpty()) { open = false; break; }
            }
            if (open) return true;
        }
        return false;
    }
}
