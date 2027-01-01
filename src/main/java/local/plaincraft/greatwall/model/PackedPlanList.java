package local.plaincraft.greatwall.model;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.RandomAccess;
import java.util.function.BiFunction;
import java.util.function.Function;
import local.plaincraft.greatwall.model.WallTypes.*;

/**
 * 用于回读和发布后的施工计划。每行保存区块内 X/Z、相对高度及调色板索引，
 * 相同的材质、归属、写入标志和证明字符串只随调色板保存一次。
 * 两张表独立保序，不能假定证明与体素逐行对齐。
 */
public final class PackedPlanList<T> extends AbstractList<T> implements RandomAccess {
    private static final Point3i ORIGIN = new Point3i(0, 0, 0);
    private static final int PALETTE_MASK = 0xfff;

    private final ChunkKey owner;
    private final int baseY;
    private final int[] rows;
    private final List<T> palette;
    private final BiFunction<T, Point3i, T> at;

    private PackedPlanList(ChunkKey owner, int baseY, int[] rows, List<T> palette, BiFunction<T, Point3i, T> at) {
        this.owner = owner;
        this.baseY = baseY;
        this.rows = rows;
        this.palette = List.copyOf(palette);
        this.at = at;
    }

    /** 普通外部集合仍需防御性复制。对本类再做 List.copyOf 会立即展开整张表。 */
    static <T> List<T> freeze(List<T> source) {
        return source instanceof PackedPlanList<?> ? source : List.copyOf(source);
    }

    public static ChunkWritePlan compact(ChunkWritePlan plan) {
        var voxels = pack(plan.owner(), plan.voxels(), VoxelIntent::pos, VoxelIntent::at);
        var proofs = pack(plan.owner(), plan.proofs(), BlockProof::pos, BlockProof::at);
        if (voxels == plan.voxels() && proofs == plan.proofs()) return plan;
        return new ChunkWritePlan(plan.owner(), plan.recipeHash(), plan.inputHash(), voxels, proofs,
                plan.blockEntities(), plan.postprocess(), plan.fluidTicks(), plan.walkwayFeet(), plan.metadata(), plan.hash());
    }

    private static <T> List<T> pack(ChunkKey owner, List<T> source, Function<T, Point3i> position,
                                    BiFunction<T, Point3i, T> at) {
        if (source.size() < 8 || source instanceof PackedPlanList<?>) return source;
        int baseY = Integer.MAX_VALUE;
        for (var item : source) baseY = Math.min(baseY, position.apply(item).y());
        int[] rows = new int[source.size()];
        var indices = new HashMap<T, Integer>();
        var palette = new ArrayList<T>();
        for (int i = 0; i < rows.length; i++) {
            T value = source.get(i);
            var pos = position.apply(value);
            long dy = (long) pos.y() - baseY;
            // 非标准范围保留原始不可变表，按完整对象大小计入缓存预算，绝不截断坐标或编号。
            if ((pos.x() >> 4) != owner.x() || (pos.z() >> 4) != owner.z() || dy > 4095) return source;
            T sample = at.apply(value, ORIGIN);
            Integer index = indices.get(sample);
            if (index == null) {
                index = palette.size();
                if (index > PALETTE_MASK) return source;
                indices.put(sample, index);
                palette.add(sample);
            }
            rows[i] = ((int) dy << 20) | (index << 8) | ((pos.z() & 15) << 4) | (pos.x() & 15);
        }
        return new PackedPlanList<>(owner, baseY, rows, palette, at);
    }

    public List<T> palette() {
        return palette;
    }

    @Override public int size() {
        return rows.length;
    }

    @Override public T get(int index) {
        int row = rows[index];
        var pos = new Point3i(owner.x() * 16 + (row & 15), baseY + (row >>> 20), owner.z() * 16 + ((row >>> 4) & 15));
        return at.apply(palette.get((row >>> 8) & PALETTE_MASK), pos);
    }
}
