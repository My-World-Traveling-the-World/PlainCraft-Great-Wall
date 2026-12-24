package local.plaincraft.greatwall.generation;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import local.plaincraft.greatwall.model.StructureRemoval;
import local.plaincraft.greatwall.model.WallTypes.Bounds;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;

/** 从已生成结构或起点 NBT 提取完整范围，读 NBT 时不重新加载模板和生成构件。 */
final class StructureRemovalSource {
    private StructureRemovalSource() {}

    static StructureRemoval describe(RegistryAccess registries, StructureStart start) {
        var type = registries.registryOrThrow(Registries.STRUCTURE).getKey(start.getStructure());
        if (type == null) throw new IllegalArgumentException("结构没有注册身份");
        String id = type + "@" + start.getChunkPos().x + "," + start.getChunkPos().z;
        var pieces = start.getPieces().stream().map(piece -> bounds(piece.getBoundingBox())).toList();
        return create(id, pieces, bounds(start.getBoundingBox()));
    }

    static StructureRemoval fromTag(CompoundTag tag, UnaryOperator<BoundingBox> adjustment) {
        if ("INVALID".equals(tag.getString("id"))) return null;
        if (!tag.contains("ChunkX", Tag.TAG_INT) || !tag.contains("ChunkZ", Tag.TAG_INT)
                || !tag.contains("Children", Tag.TAG_LIST)) {
            throw new IllegalArgumentException("结构起点缺少完整坐标或构件");
        }
        var pieces = new ArrayList<Bounds>();
        for (var child : tag.getList("Children", Tag.TAG_COMPOUND)) {
            int[] box = ((CompoundTag) child).getIntArray("BB");
            if (box.length != 6) throw new IllegalArgumentException("结构构件缺少包围盒");
            pieces.add(bounds(new BoundingBox(box[0], box[1], box[2], box[3], box[4], box[5])));
        }
        if (pieces.isEmpty()) return null;
        var raw = enclosing(pieces);
        var adjusted = adjustment.apply(new BoundingBox(raw.minX(), raw.minY(), raw.minZ(),
                raw.maxXExclusive() - 1, raw.maxYExclusive() - 1, raw.maxZExclusive() - 1));
        return create(tag.getString("id") + "@" + tag.getInt("ChunkX") + "," + tag.getInt("ChunkZ"),
                pieces, bounds(adjusted));
    }

    private static StructureRemoval create(String id, List<Bounds> pieces, Bounds advertised) {
        // 原版可能缓存了放置前的高度，清理同时覆盖缓存范围和最终构件范围。
        var all = new ArrayList<>(pieces);
        all.add(advertised);
        return new StructureRemoval(id, enclosing(all), pieces);
    }

    private static Bounds enclosing(List<Bounds> boxes) {
        return new Bounds(boxes.stream().mapToInt(Bounds::minX).min().orElseThrow(),
                boxes.stream().mapToInt(Bounds::minY).min().orElseThrow(),
                boxes.stream().mapToInt(Bounds::minZ).min().orElseThrow(),
                boxes.stream().mapToInt(Bounds::maxXExclusive).max().orElseThrow(),
                boxes.stream().mapToInt(Bounds::maxYExclusive).max().orElseThrow(),
                boxes.stream().mapToInt(Bounds::maxZExclusive).max().orElseThrow());
    }

    private static Bounds bounds(BoundingBox box) {
        return new Bounds(box.minX(), box.minY(), box.minZ(), box.maxX() + 1, box.maxY() + 1, box.maxZ() + 1);
    }
}
