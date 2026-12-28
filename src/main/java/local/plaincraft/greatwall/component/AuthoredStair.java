package local.plaincraft.greatwall.component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import local.plaincraft.greatwall.diagnostics.CompiledAllocation;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import net.minecraft.world.level.block.Rotation;

/** 马道沿烽火台内侧平行下行。两款模板均以局部第 15 层接墙，第 31 列为末级。 */
public final class AuthoredStair {
    private static final BlockSpec AIR = new BlockSpec("minecraft:air", Map.of());
    private static final int HEAD = 43;
    static final int FOOT = HEAD - 31;

    private AuthoredStair() {}

    static boolean wide(SiteId id) { return id.ordinal() % 2 == 0; }

    /** 旧计划的烽火台宽 11 格。马道随楼位占地冻结，重开时按持久化的占地识别。 */
    static boolean attached(SiteRecord site) {
        if (site.id().kind() != SiteKind.BEACON) return false;
        var box = site.bounds();
        int width = Math.min(box.maxXExclusive() - box.minX(), box.maxZExclusive() - box.minZ());
        return width == (wide(site.id()) ? 23 : 22);
    }

    public static Bounds bounds(ImportedWallLayout layout, SiteId id) {
        var b = layout.boundsWithStraightWalls(0);
        var p = layout.place(new Point3i(HEAD, 0, wide(id) ? -12 : -11));
        return new Bounds(Math.min(b.minX(), p.x()), b.minY(), Math.min(b.minZ(), p.z()),
                Math.max(b.maxXExclusive(), p.x() + 1), b.maxYExclusive(), Math.max(b.maxZExclusive(), p.z() + 1));
    }

    private record Cell(Point3i local, BlockSpec[] rotated) {}
    private static final class Templates {
        static final List<Cell> FIRST = read("stair", 2778);
        static final List<Cell> SECOND = read("stair2", 3113);
    }

    private static List<Cell> read(String name, int count) {
        var cells = new ArrayList<Cell>(count);
        var states = new HashMap<String, BlockSpec[]>();
        try (var stream = AuthoredStair.class.getResourceAsStream("/assets/plaincraft-great-wall/templates/" + name + ".csv")) {
            if (stream == null) throw new IOException("缺少马道 " + name);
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
                cells.add(new Cell(new Point3i(HEAD - x, y, -1 - z), rotations));
            }
        } catch (IOException error) {
            throw new IllegalStateException("无法读取马道模板 " + name, error);
        }
        return List.copyOf(cells);
    }

    static ComponentVoxels attach(ComponentVoxels body, ComponentInput input, List<ImportedGateAccess.Tread> treads) {
        var site = input.site();
        var layout = ImportedSiteGeometry.layout(site);
        var cells = wide(site.id()) ? Templates.SECOND : Templates.FIRST;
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
        var bottom = new ArrayList<Point3i>();
        for (var cell : cells) {
            var p = layout.place(cell.local());
            if (cell.local().y() == 0) bottom.add(cell.local());
            var block = cell.rotated()[layout.rotation().ordinal()];
            output.add(new VoxelIntent(p, IntentKind.SOLID, Part.STAIR, block, body.id(), priority, true, false));
        }
        CompiledAllocation.charge(256L * (cells.size() + 18));
        var evidence = input.entranceEvidence();
        int base = new ImportedTemplateFoundation(bottom, new BlockSpec("minecraft:stone_bricks", Map.of()))
                .append(output, body.id(), layout::place, layout.rotation(), evidence.bounds(), evidence.columns()::get);
        var b = bounds(layout, body.id());
        var full = new Bounds(b.minX(), Math.min(base, body.bounds().minY()), b.minZ(),
                b.maxXExclusive(), b.maxYExclusive(), b.maxZExclusive());
        full = ImportedGateAccess.append(output, body.id(), full, treads);
        return ComponentAssembly.hashed(body.id(), full, output, body.blockEntities(), body.spawnSlots(), body.requiredRoutes());
    }
}
