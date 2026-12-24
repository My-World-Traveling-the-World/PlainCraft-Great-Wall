package local.plaincraft.greatwall.persistence;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import local.plaincraft.greatwall.model.StructureRemoval;
import local.plaincraft.greatwall.model.WallTypes.Bounds;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.saveddata.SavedData;

/** 被整座取消的结构随世界保存；尚未加载的建筑部分在以后加载时继续清理。 */
public final class StructureRemovalStore extends SavedData {
    public static final Factory<StructureRemovalStore> FACTORY =
            new Factory<>(StructureRemovalStore::new, StructureRemovalStore::load, null);
    private final ConcurrentHashMap<String, StructureRemoval> removals = new ConcurrentHashMap<>();
    private final java.util.Map<Long, java.util.Set<String>> chunks = new java.util.HashMap<>();

    public boolean contains(String id) { return removals.containsKey(id); }
    public List<StructureRemoval> snapshot() { return List.copyOf(removals.values()); }
    public List<StructureRemoval> inChunk(int x, int z) {
        var ids = chunks.get(chunkKey(x, z));
        return ids == null ? List.of() : ids.stream().map(removals::get).toList();
    }

    /** 仅服务端线程新增；生成线程只查询已经发布的不可变记录。 */
    public boolean add(StructureRemoval removal) {
        var previous = removals.get(removal.id());
        var merged = previous == null ? removal : previous.merge(removal);
        if (merged.equals(previous)) return false;
        removals.put(removal.id(), merged);
        index(merged);
        setDirty();
        return true;
    }

    public StructureRemoval get(String id) { return removals.get(id); }

    public static StructureRemovalStore load(CompoundTag tag, HolderLookup.Provider registries) {
        if (!tag.contains("schema", Tag.TAG_INT) || tag.getInt("schema") != 1
                || !tag.contains("structures", Tag.TAG_LIST)) {
            throw new IllegalArgumentException("长城结构清理记录格式不符");
        }
        var result = new StructureRemovalStore();
        for (var value : tag.getList("structures", Tag.TAG_COMPOUND)) {
            var entry = (CompoundTag) value;
            var pieces = new java.util.ArrayList<Bounds>();
            for (var piece : entry.getList("pieces", Tag.TAG_INT_ARRAY)) {
                pieces.add(decode(((net.minecraft.nbt.IntArrayTag) piece).getAsIntArray()));
            }
            var removal = new StructureRemoval(entry.getString("id"), decode(entry.getIntArray("bounds")), pieces);
            if (result.removals.putIfAbsent(removal.id(), removal) != null) {
                throw new IllegalArgumentException("重复的长城结构清理身份");
            }
            result.index(removal);
        }
        return result;
    }

    @Override public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        tag.putInt("schema", 1);
        var entries = new ListTag();
        for (var removal : snapshot().stream().sorted(Comparator.comparing(StructureRemoval::id)).toList()) {
            var entry = new CompoundTag();
            entry.putString("id", removal.id());
            entry.putIntArray("bounds", encode(removal.bounds()));
            var pieces = new ListTag();
            for (var piece : removal.pieces()) pieces.add(new net.minecraft.nbt.IntArrayTag(encode(piece)));
            entry.put("pieces", pieces);
            entries.add(entry);
        }
        tag.put("structures", entries);
        return tag;
    }

    private static int[] encode(Bounds box) {
        return new int[] {box.minX(), box.minY(), box.minZ(),
                box.maxXExclusive(), box.maxYExclusive(), box.maxZExclusive()};
    }

    private static Bounds decode(int[] box) {
        if (box.length != 6) throw new IllegalArgumentException("结构清理包围盒必须包含六个坐标");
        return new Bounds(box[0], box[1], box[2], box[3], box[4], box[5]);
    }

    /** 区块加载按构件索引找待办，避免每加载一块都遍历世界全部拆除记录。 */
    private void index(StructureRemoval removal) {
        for (var piece : removal.pieces()) {
            for (int x = Math.floorDiv(piece.minX(), 16); x <= Math.floorDiv(piece.maxXExclusive() - 1, 16); x++) {
                for (int z = Math.floorDiv(piece.minZ(), 16); z <= Math.floorDiv(piece.maxZExclusive() - 1, 16); z++) {
                    chunks.computeIfAbsent(chunkKey(x, z), ignored -> new java.util.HashSet<>()).add(removal.id());
                }
            }
        }
    }

    private static long chunkKey(int x, int z) { return (long) x << 32 | z & 0xffffffffL; }
}
