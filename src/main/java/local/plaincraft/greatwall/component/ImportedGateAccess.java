package local.plaincraft.greatwall.component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import local.plaincraft.greatwall.diagnostics.CompiledAllocation;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 门楼两端各九列，烽火台马道六列或八列。按对应模板的末级标高逐列探到地表。 */
public final class ImportedGateAccess {
    private static final int FIRST = 9;
    private static final int LEFT = 5;
    private static final int RIGHT = 13;
    private static final int LAST_X = ImportedWallLayout.GATE_SIZE.x() - 1;
    private static final BlockSpec BRICK = new BlockSpec("minecraft:stone_bricks", Map.of());
    private static final BlockSpec SLAB = new BlockSpec("minecraft:stone_brick_slab",
            Map.of("type", "bottom", "waterlogged", "false"));
    private static final BlockSpec AIR = new BlockSpec("minecraft:air", Map.of());

    private ImportedGateAccess() {}

    public static boolean hasStairs(SiteRecord site) {
        return site.id().kind() == SiteKind.GATE || AuthoredStair.attached(site);
    }

    public static Point3i entrance(ImportedWallLayout layout, boolean east) {
        return layout.place(new Point3i(east ? LAST_X - FIRST : FIRST, 0, 9));
    }

    public static int requiredBase(ImportedWallLayout layout, ToIntFunction<Point3i> surface) {
        int base = Integer.MIN_VALUE;
        // 门洞完整的五格路幅不得埋进地形，实物楼梯每两格升一格。
        for (int x = 54; x < 59; x++) for (int z = 0; z < ImportedWallLayout.GATE_SIZE.z(); z++)
            base = Math.max(base, surface.applyAsInt(layout.place(new Point3i(x, 0, z))));
        for (int x = FIRST - 1; x <= 38; x++) {
            int rise = Math.max(0, x - FIRST) / 2;
            for (int z = LEFT; z <= RIGHT; z++) {
                base = Math.max(base, surface.applyAsInt(layout.place(new Point3i(x, 0, z))) - rise);
                base = Math.max(base, surface.applyAsInt(layout.place(new Point3i(LAST_X - x, 0, z))) - rise);
            }
        }
        return base;
    }

    public record Tread(Point3i floor, int surface, boolean slab) {}
    public record Survey(List<Tread> treads, List<Bounds> extensions, List<Bounds> missing) {}

    /** 每条纵线独立收口。缺证时只预取该线下一小段，已接地的高侧不再取样。 */
    public static Survey survey(SiteRecord gate, List<Station> stations, List<SiteRecord> sites,
            DimensionBounds limits, Function<Point3i, SurfaceProbe.ColumnView> columns) {
        var layout = ImportedSiteGeometry.layout(gate);
        var treads = new ArrayList<Tread>();
        var extensions = new ArrayList<Bounds>();
        var missing = new ArrayList<Bounds>();
        ImportedRibbonProjection wall = null;
        boolean tower = AuthoredStair.attached(gate);
        boolean wide = tower && AuthoredStair.wide(gate.id());
        int insideRows = tower ? AuthoredStair.FOOT : FIRST;
        for (boolean east : new boolean[]{false, true}) {
            if (tower && east) break;
            int base = tower ? layout.feet().y() - 15 + 1 : entrance(layout, east).y();
            int rows = 2 * (base - limits.minY());
            int firstLane = tower ? 2 : LEFT;
            int lastLane = tower ? (wide ? 9 : 7) : RIGHT;
            for (int lane = firstLane; lane <= lastLane; lane++) {
                Point3i last = null;
                for (int row = 1; row <= rows; row++) {
                    var p = position(layout, east, lane, row);
                    if (!inside(p, limits)) break;
                    // 出楼后直墙距梯沿一格，转弯处以实际墙幅和相邻模板为界，防止净空切入墙基。
                    if (row > insideRows) {
                        if (row > insideRows + ImportedSiteGeometry.STRAIGHT) {
                            if (wall == null) wall = new ImportedRibbonProjection(stations, sites);
                            var contract = wall.contract(p.x(), p.z());
                            if (contract != null && Math.abs(contract.lateralCell()) <= 5) break;
                        }
                        if (insideBuilding(p, sites)) break;
                        last = p;
                    }
                    var column = columns.apply(p);
                    if (column == null) {
                        int end = Math.min(rows, row + 15);
                        while (end > row && !inside(position(layout, east, lane, end), limits)) end--;
                        missing.add(span(p, position(layout, east, lane, end)));
                        break;
                    }
                    // 第二款马道的末级已是整砖，其余两种入口在半格处结束。
                    int halfStep = row + (wide ? 1 : 0);
                    int floor = base - (halfStep + 1) / 2;
                    int surface = column.highestNonPlantFeet();
                    boolean slab = (halfStep & 1) == 0;
                    if (surface > floor || surface <= limits.minY() || !SurfaceProbe.supportsFoundation(column, surface)
                            || column.protectedBetween(surface, floor + 4) || (slab && column.water(floor))
                            || !column.airOrReplaceablePlant(floor + 1) || !column.airOrReplaceablePlant(floor + 2)
                            || !column.airOrReplaceablePlant(floor + 3)) break;
                    treads.add(new Tread(new Point3i(p.x(), floor, p.z()), surface, slab));
                }
                // 最后一列也可能只是接地证据。它必须随中心单元一起读入，防止相邻块判断出不同梯长。
                if (last != null) extensions.add(span(position(layout, east, lane, insideRows + 1), last));
            }
        }
        return new Survey(List.copyOf(treads), List.copyOf(extensions), List.copyOf(missing));
    }

    private static boolean insideBuilding(Point3i p, List<SiteRecord> sites) {
        for (var site : sites) {
            var b = site.bounds();
            if (site.state() == SiteState.PLANNED && p.x() >= b.minX() && p.x() < b.maxXExclusive()
                    && p.z() >= b.minZ() && p.z() < b.maxZExclusive()) return true;
        }
        return false;
    }

    private static boolean inside(Point3i p, DimensionBounds limits) {
        return Math.abs((long) p.x()) <= limits.horizontalLimit() && Math.abs((long) p.z()) <= limits.horizontalLimit();
    }

    private static Point3i position(ImportedWallLayout layout, boolean east, int lane, int row) {
        if (layout.asset() == ImportedWallTemplate.Asset.BEACON) {
            var p = layout.place(new Point3i(AuthoredStair.FOOT - row, 0, -1 - lane));
            return new Point3i(p.x(), 0, p.z());
        }
        int x = FIRST - row;
        var p = layout.place(new Point3i(east ? LAST_X - x : x, 0, lane));
        return new Point3i(p.x(), 0, p.z());
    }

    private static Bounds span(Point3i a, Point3i b) {
        return new Bounds(Math.min(a.x(), b.x()), 0, Math.min(a.z(), b.z()),
                Math.max(a.x(), b.x()) + 1, 1, Math.max(a.z(), b.z()) + 1);
    }

    static Bounds append(List<VoxelIntent> output, SiteId id, Bounds body, List<Tread> treads) {
        int x0 = body.minX(), x1 = body.maxXExclusive(), z0 = body.minZ(), z1 = body.maxZExclusive();
        int bottom = body.minY();
        for (var tread : treads) {
            var p = tread.floor();
            x0 = Math.min(x0, p.x());
            x1 = Math.max(x1, p.x() + 1);
            z0 = Math.min(z0, p.z());
            z1 = Math.max(z1, p.z() + 1);
            bottom = Math.min(bottom, tread.surface());
            CompiledAllocation.charge((p.y() + 4L - tread.surface()) * 256);
            for (int y = tread.surface(); y <= p.y() + 3; y++) {
                boolean clear = y > p.y(), floor = y == p.y();
                var part = clear ? Part.AIR : floor ? Part.STAIR : Part.FOUNDATION;
                var block = clear ? AIR : floor && tread.slab() ? SLAB : BRICK;
                output.add(new VoxelIntent(new Point3i(p.x(), y, p.z()), clear ? IntentKind.OWNED_VOID : IntentKind.SOLID,
                        part, block, id, clear ? 900 : ComponentAssembly.priority(id.kind()), true, floor));
            }
        }
        return new Bounds(x0, bottom, z0, x1, body.maxYExclusive(), z1);
    }
}
