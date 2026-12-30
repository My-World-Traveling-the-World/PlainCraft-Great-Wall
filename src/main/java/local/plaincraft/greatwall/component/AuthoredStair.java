package local.plaincraft.greatwall.component;

import com.google.common.base.Suppliers;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import local.plaincraft.greatwall.diagnostics.CompiledAllocation;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

/** 登城马道二沿烽火台内侧平行下行，局部第 15 层接墙，第 31 列为末级。 */
public final class AuthoredStair {
    private static final BlockSpec AIR = new BlockSpec("minecraft:air", Map.of());
    private static final int HEAD = 43;
    private static final int DEPTH = 12;
    static final int FOOT = HEAD - 31;
    static final int FIRST_LANE = 2;
    static final int LAST_LANE = DEPTH - 3;

    private static final Supplier<AuthoredStair> TEMPLATE = template(ImportedWallTemplate::runtimeLanternEntity);
    private final List<Cell> cells;
    private final ImportedTemplateFoundation foundation;

    private AuthoredStair(List<Cell> cells) {
        this.cells = List.copyOf(cells);
        var bottom = new LinkedHashMap<Point3i, BlockSpec>();
        for (var cell : cells) if (cell.local().y() == 0)
            bottom.put(cell.local(), cell.material().rotated()[Rotation.NONE.ordinal()]);
        foundation = new ImportedTemplateFoundation(bottom, new BlockSpec("minecraft:stone_bricks", Map.of()));
    }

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

    private record Material(BlockSpec[] rotated, ImportedWallTemplate.Entity entity) {}
    private record Cell(Point3i local, int localId, Material material) {}

    static Supplier<AuthoredStair> template(Function<BlockState, ImportedWallTemplate.Entity> lanternFactory) {
        // 只缓存完整模板。工厂失败时保留原始错误，后续施工仍可重试，避免静态初始化失败。
        return Suppliers.memoize(() -> {
            try (var stream = AuthoredStair.class.getResourceAsStream("/assets/plaincraft-great-wall/templates/stair2.csv")) {
                if (stream == null) throw new IOException("缺少登城马道二 stair2.csv");
                return read(new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8)), lanternFactory);
            } catch (IOException | RuntimeException error) {
                throw new IllegalStateException("无法读取登城马道二 stair2.csv", error);
            }
        });
    }

    static AuthoredStair read(BufferedReader reader, Function<BlockState, ImportedWallTemplate.Entity> lanternFactory)
            throws IOException {
        var cells = new ArrayList<Cell>(3113);
        var states = new HashMap<String, Material>();
        var occupied = new BitSet();
        String line;
        while ((line = reader.readLine()) != null) {
            var fields = line.split(",", 4);
            if (fields.length != 4) throw new IllegalArgumentException("马道模板行不完整: " + line);
            int x = Integer.parseInt(fields[0]), y = Integer.parseInt(fields[1]), z = Integer.parseInt(fields[2]);
            if (x < 0 || x > HEAD - FOOT || y < 0 || y >= PairedWallProfile.HEIGHT || z < 0 || z >= DEPTH) {
                throw new IllegalArgumentException("马道模板坐标越界: " + line);
            }
            // 正面靠墙。仅在实物最上层平台处开三格宽入口，保留外侧垛口与梯上灯架。
            if (z == 0 && x >= 1 && x <= 3 && y >= 15) continue;
            var local = local(x, y, z);
            // 与楼体共用局部 X 轴，深度从靠墙一侧起算。编号与读入顺序和世界朝向无关。
            int localId = (y * DEPTH + z) * (HEAD + 1) + local.x();
            if (occupied.get(localId)) throw new IllegalArgumentException("马道模板重复格: " + line);
            occupied.set(localId);
            var material = states.computeIfAbsent(fields[3], text -> {
                var state = PairedWallProfile.resolveMaterial(text);
                var entity = state.getBlock() instanceof LanternBlock ? lanternFactory.apply(state) : null;
                if (state.hasBlockEntity() && entity == null) {
                    throw new IllegalArgumentException("马道缺少方块实体: " + text);
                }
                var result = new BlockSpec[Rotation.values().length];
                for (var rotation : Rotation.values())
                    result[rotation.ordinal()] = BlockCatalog.specification(state.rotate(rotation.getRotated(Rotation.CLOCKWISE_180)));
                return new Material(result, entity);
            });
            cells.add(new Cell(local, localId, material));
        }
        return new AuthoredStair(cells);
    }

    static ComponentVoxels attach(ComponentVoxels body, ImportedWallLayout layout,
            GroundEntranceContract.Evidence evidence, List<ImportedGateAccess.Tread> treads, boolean byColumn) {
        return TEMPLATE.get().assemble(body, layout, evidence, treads, byColumn);
    }

    ComponentVoxels assemble(ComponentVoxels body, ImportedWallLayout layout,
            GroundEntranceContract.Evidence evidence, List<ImportedGateAccess.Tread> treads, boolean byColumn) {
        int priority = ComponentAssembly.priority(body.id().kind());
        var aperture = new java.util.HashSet<Point3i>();
        for (int x = HEAD - 3; x < HEAD; x++) for (int y = 15; y < 18; y++)
            aperture.add(layout.place(new Point3i(x, y, 0)));
        var output = new ArrayList<VoxelIntent>(body.voxels().size() + cells.size());
        var entities = new ArrayList<>(body.blockEntities());
        for (var v : body.voxels()) if (!aperture.contains(v.pos())) output.add(v);
        for (int x = HEAD - 3; x < HEAD; x++) for (int z = -1; z <= 0; z++) for (int y = 15; y < 18; y++) {
            var p = layout.place(new Point3i(x, y, z));
            output.add(new VoxelIntent(p, IntentKind.OWNED_VOID, Part.AIR, AIR, body.id(), 900, true, false));
        }
        for (var cell : cells) {
            var p = layout.place(cell.local());
            var block = cell.material().rotated()[layout.rotation().ordinal()];
            output.add(new VoxelIntent(p, IntentKind.SOLID, Part.STAIR, block, body.id(), priority, true, false));
            var entity = cell.material().entity();
            if (entity != null) {
                CompiledAllocation.charge(256);
                // 楼体保留完整体积的编号，马道从下一号开始。灯和实体共用本次落块坐标。
                var tower = layout.asset().template().size();
                int index = tower.x() * tower.y() * tower.z() + cell.localId();
                entities.add(new BlockEntityIntent(p, entity.type(), body.id(), index,
                        Map.of(ImportedWallTemplate.DECORATION, entity.decoration())));
            }
        }
        CompiledAllocation.charge(256L * (cells.size() + 18));
        // 超平坦展位直接坐在地表上，普通世界沿已冻结的地形证据补地基。
        int base = evidence == null ? body.bounds().minY() : foundation.append(output, body.id(),
                layout::place, layout.rotation(), evidence.bounds(), evidence.columns()::get, byColumn);
        var b = bounds(layout, 0);
        var full = new Bounds(b.minX(), Math.min(base, body.bounds().minY()), b.minZ(),
                b.maxXExclusive(), b.maxYExclusive(), b.maxZExclusive());
        full = ImportedGateAccess.append(output, body.id(), full, treads, foundation);
        return ComponentAssembly.hashed(body.id(), full, output, entities, body.spawnSlots(), body.requiredRoutes());
    }
}
