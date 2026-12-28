package local.plaincraft.greatwall.component;

import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import local.plaincraft.greatwall.diagnostics.CompiledAllocation;
import local.plaincraft.greatwall.generation.FoundationMaterial;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.BlockSpec;
import local.plaincraft.greatwall.model.WallTypes.DimensionBounds;
import local.plaincraft.greatwall.model.WallTypes.FailureCode;
import local.plaincraft.greatwall.model.WallTypes.IntentKind;
import local.plaincraft.greatwall.model.WallTypes.Part;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.SiteId;
import local.plaincraft.greatwall.model.WallTypes.VoxelIntent;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

/** 底板只记实物列。墙根、台沿、柱脚各自向下延续，券洞上方的石拱不参与下填。 */
record ImportedTemplateFoundation(Map<Point3i, BlockSpec> bottom, BlockSpec legacyFill) {
    private static final BlockSpec BRICKS = new BlockSpec("minecraft:stone_bricks", Map.of());

    ImportedTemplateFoundation {
        bottom = Collections.unmodifiableMap(new LinkedHashMap<>(bottom));
    }

    static ImportedTemplateFoundation inspect(ImportedWallTemplate template) {
        int bottomY = template.cells().stream().mapToInt(c -> c.local().y()).min().orElseThrow();
        var counts = new HashMap<BlockSpec, Integer>();
        var columns = new LinkedHashMap<Point3i, BlockSpec>();
        for (var cell : template.cells()) {
            if (cell.local().y() != bottomY) continue;
            var state = template.state(cell, Rotation.NONE);
            // 灯光标记不承重。模板的空气已在导入时剔除，拱顶也不在全局底层。
            if (state.id().equals("minecraft:light")) continue;
            // 末级半砖保留在模板里，下面用同材质整砖承重，避免每层留半格空隙。
            columns.put(cell.local(), state.id().equals("minecraft:stone_brick_slab") ? BRICKS : state);
            counts.merge(state, 1, Integer::sum);
        }
        var ranked = new LinkedHashMap<BlockState, Integer>();
        // 已冻结的旧配方仍按原来的众数选材，避免同一座楼续建时出现两种地基。
        counts.entrySet().stream().sorted(Map.Entry.comparingByKey(Comparator.comparing(BlockSpec::id)
                .thenComparing(s -> new TreeMap<>(s.properties()).toString())))
                .forEach(e -> ranked.put(BlockCatalog.resolveState(e.getKey()), e.getValue()));
        return new ImportedTemplateFoundation(columns, BlockCatalog.specification(FoundationMaterial.pick(ranked)));
    }

    int append(List<VoxelIntent> output, SiteId site, UnaryOperator<Point3i> place, Rotation rotation,
            DimensionBounds limits, Function<Point3i, SurfaceProbe.ColumnView> columns, boolean byColumn) {
        var palette = new HashMap<BlockSpec, BlockSpec>();
        int lowest = Integer.MAX_VALUE;
        for (var cell : bottom.entrySet()) {
            var p = place.apply(cell.getKey());
            var column = columns.apply(new Point3i(p.x(), 0, p.z()));
            if (column == null) throw new WallFailure(FailureCode.T0_MISSING, "模板地基缺少施工前地表: " + p);
            int surface = column.highestNonPlantFeet();
            if (surface <= limits.minY() || !SurfaceProbe.supportsFoundation(column, surface)) {
                throw new WallFailure(FailureCode.OWNERSHIP_CONFLICT, "模板地基没有有效承重面: " + p);
            }
            if (surface >= p.y()) continue;
            var material = palette.computeIfAbsent(byColumn ? cell.getValue() : legacyFill,
                    state -> BlockCatalog.specification(BlockCatalog.resolveState(state).rotate(rotation)));
            for (int y = p.y() - 1; y >= surface; y--) {
                var target = new Point3i(p.x(), y, p.z());
                if (column.protectedAt(y)) {
                    throw new WallFailure(FailureCode.OWNERSHIP_CONFLICT, "模板地基碰到保护位置: " + target);
                }
                // 已认证的河床以上可把水和空气一并压实，避免留下悬空楼基。
                if (!column.water(y) && (!column.airOrReplaceablePlant(y) || !byColumn && !isAir(column.state(y)))) continue;
                CompiledAllocation.charge(256);
                output.add(new VoxelIntent(target, IntentKind.SOLID, Part.FOUNDATION, material,
                        site, ComponentAssembly.priority(site.kind()), true, false));
                lowest = Math.min(lowest, y);
            }
        }
        return lowest;
    }

    private static boolean isAir(String token) {
        // 列视图有带流体后缀和不带后缀两种，方块名在首个花括号之前。
        int end = token.indexOf('{');
        return switch (end == -1 ? token : token.substring(0, end)) {
            case "minecraft:air", "minecraft:cave_air", "minecraft:void_air" -> true;
            default -> false;
        };
    }
}
