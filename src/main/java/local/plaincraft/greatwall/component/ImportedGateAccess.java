package local.plaincraft.greatwall.component;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import local.plaincraft.greatwall.diagnostics.CompiledAllocation;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.minecraft.core.Direction;

/** 门楼两端九格宽的半砖梯从局部 x=9、103 进楼，梯前的两块空地可在模板范围内转折下地。 */
public final class ImportedGateAccess {
    private static final int FIRST = 9;
    private static final int LAST_X = ImportedWallLayout.GATE_SIZE.x() - 1;
    private static final BlockSpec BRICK = new BlockSpec("minecraft:stone_bricks", Map.of());
    private static final BlockSpec AIR = new BlockSpec("minecraft:air", Map.of());

    private ImportedGateAccess() {}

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
            for (int z = 5; z <= 13; z++) {
                base = Math.max(base, surface.applyAsInt(layout.place(new Point3i(x, 0, z))) - rise);
                base = Math.max(base, surface.applyAsInt(layout.place(new Point3i(LAST_X - x, 0, z))) - rise);
            }
        }
        return base;
    }

    static int append(List<VoxelIntent> output, SiteId id, ImportedWallLayout layout,
            Function<Point3i, SurfaceProbe.ColumnView> columns) {
        int west = descend(output, id, layout, columns, false);
        int east = descend(output, id, layout, columns, true);
        return Math.min(west, east);
    }

    private static int descend(List<VoxelIntent> output, SiteId id, ImportedWallLayout layout,
            Function<Point3i, SurfaceProbe.ColumnView> columns, boolean east) {
        int feet = entrance(layout, east).y();
        int bottom = feet;
        // 先直下，再沿楼外空地折回。两个三格见方的平台可转向，整条路都在已精采的楼址内。
        for (int row = 0; row < 48; row++) {
            boolean landing = row >= 6 && row < 9 || row >= 13 && row < 16;
            Direction up = row < 9 ? Direction.EAST : row < 16 ? Direction.SOUTH : Direction.WEST;
            if (east && up.getAxis() == Direction.Axis.X) up = up.getOpposite();
            var stair = new BlockSpec("minecraft:stone_brick_stairs", Map.of("facing",
                    layout.rotation().rotate(up).getName(), "half", "bottom", "shape", "straight", "waterlogged", "false"));
            var positions = new Point3i[3];
            var surfaces = new int[3];
            int highest = Integer.MIN_VALUE;
            for (int lane = 0; lane < 3; lane++) {
                int x = row < 9 ? 8 - row : row < 16 ? lane : row - 13;
                int z = row < 9 ? 8 + lane : row < 16 ? 16 - row : 1 + lane;
                var p = layout.place(new Point3i(east ? LAST_X - x : x, 0, z));
                var column = columns.apply(new Point3i(p.x(), 0, p.z()));
                if (column == null) throw new WallFailure(FailureCode.T0_MISSING, "登城梯缺列 " + p);
                int surface = column.highestNonPlantFeet();
                if (!SurfaceProbe.supportsFoundation(column, surface))
                    throw new WallFailure(FailureCode.OWNERSHIP_CONFLICT, "登城梯缺少地基 " + p);
                if (lane == 1 && surface >= feet && surface <= feet + 1
                        && column.airOrReplaceablePlant(surface) && column.airOrReplaceablePlant(surface + 1)
                        && !column.protectedBetween(surface - 1, surface + 2)) return bottom;
                positions[lane] = p;
                surfaces[lane] = surface;
                highest = Math.max(highest, surface);
            }
            if (highest > feet) throw new WallFailure(FailureCode.OWNERSHIP_CONFLICT, "登城梯前方陡坎 " + id);
            boolean flat = landing || highest == feet;
            for (int lane = 0; lane < 3; lane++) {
                var p = positions[lane];
                int base = Math.min(surfaces[lane], feet - 1);
                bottom = Math.min(bottom, base);
                CompiledAllocation.charge((feet + 3L - base) * 256);
                for (int y = base; y < feet + 3; y++) {
                    var pos = new Point3i(p.x(), y, p.z());
                    boolean floor = y == feet - 1, clear = y >= feet;
                    var part = clear ? Part.AIR : !floor ? Part.FOUNDATION : flat ? Part.FLOOR : Part.STAIR;
                    var block = clear ? AIR : !floor || flat ? BRICK : stair;
                    output.add(new VoxelIntent(pos, clear ? IntentKind.OWNED_VOID : IntentKind.SOLID, part,
                            block, id, clear ? 900 : ComponentAssembly.priority(id.kind()), true, floor));
                }
            }
            if (!flat) feet--;
        }
        throw new WallFailure(FailureCode.OWNERSHIP_CONFLICT, "登城梯在楼址内无法接地 " + id);
    }
}
