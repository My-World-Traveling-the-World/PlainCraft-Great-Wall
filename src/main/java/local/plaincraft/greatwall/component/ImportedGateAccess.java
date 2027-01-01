package local.plaincraft.greatwall.component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import local.plaincraft.greatwall.diagnostics.CompiledAllocation;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 从模板末级向外逐列接地，门洞内只留踏面，走出洞口后再续两侧栏墙。 */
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

    public static boolean hasStairs(SiteRecord site, int version) {
        return site.id().kind() == SiteKind.GATE || AuthoredStair.attached(site)
                || WallRecipeRules.hasLandmarks(version) && switch (site.id().kind()) {
                    case ENEMY_TOWER, PASS, CAMP, SIGNAL, POST_HOUSE -> true;
                    default -> false;
                };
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

    /** 台基可以嵌进坡面，洞内和楼梯不能埋住。只看实际入口和踏步上方，排除模板矩形的空角。 */
    public static int stairBase(SiteRecord site, int version, ToIntFunction<Point3i> surface) {
        var layout = ImportedSiteGeometry.layout(site);
        boolean grounded = WallRecipeRules.groundedStairs(version);
        int base = Integer.MIN_VALUE;
        if (site.id().kind() == SiteKind.ENEMY_TOWER) {
            // v6 起定高覆盖北口外两格深的转身平台，v5 只取靠门一排。
            for (int x = 65; x <= 66; x++) for (int z = grounded ? 6 : 7; z <= 8; z++)
                base = Math.max(base, surface.applyAsInt(layout.place(new Point3i(x, 0, z))));
            for (int x = 66; x >= 59; x--) for (int z = 9; z <= 11; z++) {
                int rise = Math.max(0, 63 - x);
                base = Math.max(base, surface.applyAsInt(layout.place(new Point3i(x, 0, z))) - rise);
            }
        } else if (AuthoredStair.attached(site)) {
            for (int lane = AuthoredStair.FIRST_LANE; lane <= AuthoredStair.LAST_LANE; lane++) {
                // 第 31 列是模板末级，第 32 列是八格宽的第一排落脚点。
                for (int x = grounded ? 32 : 31; x >= 21; x--) {
                    var p = layout.place(AuthoredStair.local(x, 0, lane));
                    base = Math.max(base, surface.applyAsInt(p) - (32 - x) / 2);
                }
            }
        } else if (layout.asset().landmarkOnly()) {
            for (var exit : exits(layout)) for (int lane = 0; lane < exit.width; lane++) {
                for (int row = 0; row <= exit.insideRows; row++)
                    base = Math.max(base, surface.applyAsInt(exit.position(layout, lane, row)));
            }
        }
        return base;
    }

    /** 侧墙高取自模板最后一排，按半格计。马道二的两道墙外各有一列较低的收边。 */
    public enum Face {
        STEP(0, BRICK, SLAB), LOW_WALL(2, BRICK, SLAB), HIGH_WALL(4, BRICK, SLAB),
        INNER_TRIM(2, new BlockSpec("minecraft:stone", Map.of()),
                new BlockSpec("minecraft:stone_slab", SLAB.properties())),
        OUTER_TRIM(1, new BlockSpec("minecraft:cobblestone", Map.of()),
                new BlockSpec("minecraft:cobblestone_slab", SLAB.properties()));

        final int rise;
        final BlockSpec full, half;

        Face(int rise, BlockSpec full, BlockSpec half) {
            this.rise = rise;
            this.full = full;
            this.half = half;
        }

        int topExclusive(int floor) {
            return floor + (this == STEP ? 4 : 1);
        }
    }

    public record Tread(Point3i floor, int surface, boolean slab, Face face, Point3i source) {}
    public record Survey(List<Tread> treads, List<Bounds> extensions, List<Bounds> missing) {}
    private record Strip(int lane, Face face, int follows) {}

    /** 末级高度用半格表示。敌楼门外先降半格落到共用平台，平台两端各接一跑。 */
    private enum Exit {
        GATE_WEST(FIRST, LEFT, -1, RIGHT - LEFT + 1, FIRST, 1),
        GATE_EAST(LAST_X - FIRST, LEFT, 1, RIGHT - LEFT + 1, FIRST, 1),
        BEACON(AuthoredStair.FOOT, -1 - AuthoredStair.FIRST_LANE, -1,
                AuthoredStair.LAST_LANE - AuthoredStair.FIRST_LANE + 1, AuthoredStair.FOOT, 2),
        TOWER_WEST(65, 6, -1, 2, 22, 0),
        TOWER_EAST(66, 6, 1, 2, 4, 0),
        PASS_SOUTH(55, 86, 0, 7, 11, 2, 1, 9),
        PASS_NORTH(54, 12, 0, 9, 12, 2, -1, 11),
        CAMP(42, 1, 0, 5, 1, 2, -1, 0),
        SIGNAL(11, 36, 0, 3, 0, 2, 1, 0),
        POST_HOUSE(30, 53, 0, 5, 0, 2, 1, 0);

        private final int x, z, dx, width, insideRows, startHalf, dz, arch;

        Exit(int x, int z, int dx, int width, int insideRows, int startHalf) {
            this(x, z, dx, width, insideRows, startHalf, 0, 0);
        }

        Exit(int x, int z, int dx, int width, int insideRows, int startHalf, int dz, int arch) {
            this.x = x;
            this.z = z;
            this.dx = dx;
            this.width = width;
            this.insideRows = insideRows;
            this.startHalf = startHalf;
            this.dz = dz;
            this.arch = arch;
        }

        Point3i position(ImportedWallLayout layout, int lane, int row) {
            // 敌楼西侧凸台从 X48 开始。X49、50 留作平转角，后续沿北向下行。
            Point3i local;
            if (dz != 0) local = new Point3i(x + lane, 0, z + dz * row);
            else if (this == TOWER_WEST && row > 16) local = new Point3i(50 - lane, 0, 6 - (row - 16));
            else local = new Point3i(x + dx * row, 0, z + (this == BEACON ? -lane : lane));
            var p = layout.place(local);
            return new Point3i(p.x(), 0, p.z());
        }

        int halfHeight(int row) {
            return startHalf - row + (this == TOWER_WEST && row >= 16 ? 1 : 0);
        }

        Point3i foot(int lane) {
            if (dz != 0) return new Point3i(x + lane, 0, z);
            if (this == TOWER_WEST || this == TOWER_EAST) return new Point3i(x, 0, 8);
            return new Point3i(x, 0, z + (this == BEACON ? -lane : lane));
        }

        List<Strip> strips(boolean edging) {
            var strips = new ArrayList<Strip>();
            for (int lane = 0; lane < width; lane++) strips.add(new Strip(lane, Face.STEP, lane));
            if (!edging) return strips;
            if (dz != 0) {
                strips.add(new Strip(-1, Face.LOW_WALL, 0));
                strips.add(new Strip(width, Face.LOW_WALL, width - 1));
            } else if (this == BEACON) {
                strips.add(new Strip(-1, Face.HIGH_WALL, 0));
                strips.add(new Strip(width, Face.HIGH_WALL, width - 1));
                strips.add(new Strip(-2, Face.INNER_TRIM, -1));
                strips.add(new Strip(width + 1, Face.OUTER_TRIM, width));
            } else {
                // 门楼和敌楼的另一侧紧贴原墙，不能挤占踏步补第二道栏板。
                strips.add(new Strip(-1, Face.LOW_WALL, 0));
            }
            return strips;
        }
    }

    private static List<Exit> exits(ImportedWallLayout layout) {
        return switch (layout.asset()) {
            case GATE -> List.of(Exit.GATE_WEST, Exit.GATE_EAST);
            case BEACON -> List.of(Exit.BEACON);
            case ENEMY_TOWER -> List.of(Exit.TOWER_WEST, Exit.TOWER_EAST);
            case PASS -> List.of(Exit.PASS_SOUTH, Exit.PASS_NORTH);
            case CAMP -> List.of(Exit.CAMP);
            case SIGNAL -> List.of(Exit.SIGNAL);
            case POST_HOUSE -> List.of(Exit.POST_HOUSE);
            default -> List.of();
        };
    }

    /** 每条纵线独立收口。缺证时只预取该线下一小段，已接地的高侧不再取样。 */
    public static Survey survey(SiteRecord gate, List<Station> stations, List<SiteRecord> sites,
            int version, DimensionBounds limits, Function<Point3i, SurfaceProbe.ColumnView> columns) {
        var layout = ImportedSiteGeometry.layout(gate);
        var treads = new ArrayList<Tread>();
        var extensions = new ArrayList<Bounds>();
        var missing = new ArrayList<Bounds>();
        ImportedRibbonProjection wall = null;
        int base = layout.place(new Point3i(0, 0, 0)).y();
        boolean edging = WallRecipeRules.hasLandmarks(version);
        boolean grounded = WallRecipeRules.groundedStairs(version);
        for (var exit : exits(layout)) {
            int insideRows = exit.insideRows;
            var ends = new HashMap<Integer, Integer>();
            for (var strip : exit.strips(edging)) {
                int lane = strip.lane();
                boolean step = strip.face() == Face.STEP;
                // 先算可走的净宽。护墙只跟到相邻一列的末级，不能越过落脚点或反过来截短楼梯。
                int rows = step ? 2 * (base - limits.minY()) + exit.startHalf : ends.getOrDefault(strip.follows(), -1);
                var source = edging ? exit.foot(lane) : null;
                Point3i last = null;
                int placed = -1;
                // 第零排只用于敌楼的两格深平台。
                for (int row = exit.startHalf == 0 ? 0 : 1; row <= rows; row++) {
                    // 西梯在 X49、50 折向北，外沿不能穿过两列转弯踏步或重复写入墙角。
                    if (!step && exit == Exit.TOWER_WEST && row >= 15 && row <= 17) continue;
                    boolean overArch = exit.arch > 0 && row <= exit.arch;
                    if (!step && overArch) continue;
                    var p = exit.position(layout, lane, row);
                    if (!inside(p, limits)) break;
                    // 出楼后直墙距梯沿一格，转弯处以实际墙幅和相邻模板为界，防止净空切入墙基。
                    if (row > insideRows) {
                        if (row > insideRows + ImportedSiteGeometry.STRAIGHT) {
                            if (wall == null) wall = new ImportedRibbonProjection(stations, sites);
                            var contract = wall.contract(p.x(), p.z());
                            if (contract != null && Math.abs(contract.lateralCell()) <= 5) break;
                        }
                        if (insideBuilding(p, gate.id(), sites)) break;
                        last = p;
                    }
                    var column = columns.apply(p);
                    if (column == null) {
                        int end = Math.min(rows, row + 15);
                        while (end > row && !inside(exit.position(layout, lane, end), limits)) end--;
                        missing.add(span(p, exit.position(layout, lane, end)));
                        break;
                    }
                    int top = exit.halfHeight(row) + strip.face().rise;
                    int floor = base + Math.floorDiv(top - 1, 2);
                    int surface = column.highestNonPlantFeet();
                    boolean slab = (top & 1) != 0;
                    boolean naturalLanding = grounded && step && row == 0 && surface == floor + 1;
                    // 券洞上只铺踏步；天然转身平台仅需脚下支撑和两格通行净空。
                    int bottom = naturalLanding || overArch ? floor : surface;
                    int end = naturalLanding ? floor + 3 : strip.face().topExclusive(floor);
                    if ((surface > floor && !naturalLanding) || surface <= limits.minY()
                            || !SurfaceProbe.supportsFoundation(column, surface)
                            || column.protectedBetween(bottom, end)
                            || (slab && column.water(floor)) || !clearAbove(column, floor, end)) break;
                    // 天然平台与门槛齐平时保留原地面，仍要探查转身后第一排是否临崖。
                    if (naturalLanding) continue;
                    treads.add(new Tread(new Point3i(p.x(), floor, p.z()), bottom, slab, strip.face(), source));
                    placed = row;
                }
                ends.put(lane, placed);
                // 最后一列也可能只是接地证据。它必须随中心单元一起读入，防止相邻块判断出不同梯长。
                if (last != null) extensions.add(span(exit.position(layout, lane, insideRows + 1), last));
            }
        }
        return new Survey(List.copyOf(treads), List.copyOf(extensions), List.copyOf(missing));
    }

    private static boolean clearAbove(SurfaceProbe.ColumnView column, int floor, int end) {
        for (int y = floor + 1; y < end; y++) {
            if (!column.airOrReplaceablePlant(y)) return false;
        }
        return true;
    }

    private static boolean insideBuilding(Point3i p, SiteId own, List<SiteRecord> sites) {
        for (var site : sites) {
            if (site.id().equals(own)) continue;
            var b = site.bounds();
            if (site.state() == SiteState.PLANNED && p.x() >= b.minX() && p.x() < b.maxXExclusive()
                    && p.z() >= b.minZ() && p.z() < b.maxZExclusive()) return true;
        }
        return false;
    }

    private static boolean inside(Point3i p, DimensionBounds limits) {
        return Math.abs((long) p.x()) <= limits.horizontalLimit() && Math.abs((long) p.z()) <= limits.horizontalLimit();
    }

    private static Bounds span(Point3i a, Point3i b) {
        return new Bounds(Math.min(a.x(), b.x()), 0, Math.min(a.z(), b.z()),
                Math.max(a.x(), b.x()) + 1, 1, Math.max(a.z(), b.z()) + 1);
    }

    static Bounds append(List<VoxelIntent> output, SiteId id, Bounds body, List<Tread> treads,
            ImportedTemplateFoundation foundation) {
        int x0 = body.minX(), x1 = body.maxXExclusive(), z0 = body.minZ(), z1 = body.maxZExclusive();
        int bottom = body.minY();
        for (var tread : treads) {
            var p = tread.floor();
            x0 = Math.min(x0, p.x());
            x1 = Math.max(x1, p.x() + 1);
            z0 = Math.min(z0, p.z());
            z1 = Math.max(z1, p.z() + 1);
            bottom = Math.min(bottom, tread.surface());
            var face = tread.face();
            boolean step = face == Face.STEP;
            var fill = tread.source() == null ? BRICK : foundation.bottom().get(tread.source());
            int end = face.topExclusive(p.y());
            CompiledAllocation.charge((end - (long) tread.surface()) * 256);
            for (int y = tread.surface(); y < end; y++) {
                boolean clear = y > p.y(), floor = y == p.y();
                boolean wall = !step && (floor || face == Face.HIGH_WALL && y == p.y() - 1);
                var part = clear ? Part.AIR : wall ? Part.PARAPET : floor ? Part.STAIR : Part.FOUNDATION;
                var block = fill;
                if (clear) block = AIR;
                else if (floor) block = tread.slab() ? face.half : face.full;
                else if (wall) block = face.full;
                output.add(new VoxelIntent(new Point3i(p.x(), y, p.z()), clear ? IntentKind.OWNED_VOID : IntentKind.SOLID,
                        part, block, id, clear ? 900 : ComponentAssembly.priority(id.kind()), true, step && floor));
            }
        }
        return new Bounds(x0, bottom, z0, x1, body.maxYExclusive(), z1);
    }
}
