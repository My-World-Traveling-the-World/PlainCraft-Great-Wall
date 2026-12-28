package local.plaincraft.greatwall.component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import local.plaincraft.greatwall.diagnostics.CompiledAllocation;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import net.minecraft.world.level.block.Rotation;

/** 登城马道二沿烽火台内侧平行下行，局部第 15 层接墙，第 31 列为末级。 */
public final class AuthoredStair {
    private static final BlockSpec AIR = new BlockSpec("minecraft:air", Map.of());
    private static final int HEAD = 43;
    private static final int DEPTH = 12;
    static final int FOOT = HEAD - 31;
    static final int FIRST_LANE = 2;
    static final int LAST_LANE = DEPTH - 3;

    private AuthoredStair() {}

    static Point3i local(int x, int y, int z) { return new Point3i(HEAD - x, y, -1 - z); }

    /** 马道随楼位占地冻结，只有为它预留了整幅空间的烽火台才能接梯。 */
    static boolean attached(SiteRecord site) {
        if (site.id().kind() != SiteKind.BEACON) return false;
        var box = site.bounds();
        int width = Math.min(box.maxXExclusive() - box.minX(), box.maxZExclusive() - box.minZ());
        return width == 11 + DEPTH;
    }

    public static Bounds bounds(ImportedWallLayout layout, int straightLength) {
        var b = layout.boundsWithStraightWalls(straightLength);
        var p = layout.place(new Point3i(HEAD, 0, -DEPTH));
        return new Bounds(Math.min(b.minX(), p.x()), b.minY(), Math.min(b.minZ(), p.z()),
                Math.max(b.maxXExclusive(), p.x() + 1), b.maxYExclusive(), Math.max(b.maxZExclusive(), p.z() + 1));
    }

    private record Cell(Point3i local, BlockSpec[] rotated) {}
    private static final class Template {
        static final List<Cell> CELLS = read();
        static final ImportedTemplateFoundation FOUNDATION = foundation();

        private static ImportedTemplateFoundation foundation() {
            var bottom = new LinkedHashMap<Point3i, BlockSpec>();
            for (var cell : CELLS) if (cell.local().y() == 0)
                bottom.put(cell.local(), cell.rotated()[Rotation.NONE.ordinal()]);
            return new ImportedTemplateFoundation(bottom, new BlockSpec("minecraft:stone_bricks", Map.of()));
        }
    }

    private static List<Cell> read() {
        var cells = new ArrayList<Cell>(3113);
        var states = new HashMap<String, BlockSpec[]>();
        try (var stream = AuthoredStair.class.getResourceAsStream("/assets/plaincraft-great-wall/templates/stair2.csv")) {
            if (stream == null) throw new IOException("缺少登城马道二 stair2.csv");
            var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                var fields = line.split(",", 4);
                int x = Integer.parseInt(fields[0]), y = Integer.parseInt(fields[1]), z = Integer.parseInt(fields[2]);
                // 正面靠墙。仅在实物最上层平台处开三格宽入口，保留外侧垛口与梯上灯架。
                if (z == 0 && x >= 1 && x <= 3 && y >= 15) continue;
                var rotations = states.computeIfAbsent(fields[3], text -> {
                    var state = PairedWallProfile.parse(text);
                    var result = new BlockSpec[4];
                    for (var rotation : Rotation.values())
                        result[rotation.ordinal()] = BlockCatalog.specification(state.rotate(rotation.getRotated(Rotation.CLOCKWISE_180)));
                    return result;
                });
                cells.add(new Cell(local(x, y, z), rotations));
            }
        } catch (IOException error) {
            throw new IllegalStateException("无法读取登城马道二", error);
        }
        return List.copyOf(cells);
    }

    static ComponentVoxels attach(ComponentVoxels body, ImportedWallLayout layout,
            GroundEntranceContract.Evidence evidence, List<ImportedGateAccess.Tread> treads, boolean byColumn) {
        var cells = Template.CELLS;
        int priority = ComponentAssembly.priority(body.id().kind());
        var aperture = new java.util.HashSet<Point3i>();
        for (int x = HEAD - 3; x < HEAD; x++) for (int y = 15; y < 18; y++)
            aperture.add(layout.place(new Point3i(x, y, 0)));
        var output = new ArrayList<VoxelIntent>(body.voxels().size() + cells.size());
        for (var v : body.voxels()) if (!aperture.contains(v.pos())) output.add(v);
        for (int x = HEAD - 3; x < HEAD; x++) for (int z = -1; z <= 0; z++) for (int y = 15; y < 18; y++) {
            var p = layout.place(new Point3i(x, y, z));
            output.add(new VoxelIntent(p, IntentKind.OWNED_VOID, Part.AIR, AIR, body.id(), 900, true, false));
        }
        for (var cell : cells) {
            var p = layout.place(cell.local());
            var block = cell.rotated()[layout.rotation().ordinal()];
            output.add(new VoxelIntent(p, IntentKind.SOLID, Part.STAIR, block, body.id(), priority, true, false));
        }
        CompiledAllocation.charge(256L * (cells.size() + 18));
        // 超平坦展位直接坐在地表上，普通世界沿已冻结的地形证据补地基。
        int base = evidence == null ? body.bounds().minY() : Template.FOUNDATION.append(output, body.id(),
                layout::place, layout.rotation(), evidence.bounds(), evidence.columns()::get, byColumn);
        var b = bounds(layout, 0);
        var full = new Bounds(b.minX(), Math.min(base, body.bounds().minY()), b.minZ(),
                b.maxXExclusive(), b.maxYExclusive(), b.maxZExclusive());
        full = ImportedGateAccess.append(output, body.id(), full, treads, Template.FOUNDATION);
        return ComponentAssembly.hashed(body.id(), full, output, body.blockEntities(), body.spawnSlots(), body.requiredRoutes());
    }
}
