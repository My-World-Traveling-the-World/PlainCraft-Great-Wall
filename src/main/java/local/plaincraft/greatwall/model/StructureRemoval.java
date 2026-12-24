package local.plaincraft.greatwall.model;

import java.util.List;
import java.util.Objects;
import java.util.Comparator;
import local.plaincraft.greatwall.model.WallTypes.Bounds;

/** 保存整座原版结构的身份和全部构件范围，跨区块清理共用同一份记录。 */
public record StructureRemoval(String id, Bounds bounds, List<Bounds> pieces) {
    public StructureRemoval {
        if (Objects.requireNonNull(id).isBlank()) throw new IllegalArgumentException("结构身份不能为空");
        Objects.requireNonNull(bounds);
        pieces = pieces.stream().distinct().sorted(Comparator.comparingInt(Bounds::minX)
                .thenComparingInt(Bounds::minY).thenComparingInt(Bounds::minZ)
                .thenComparingInt(Bounds::maxXExclusive).thenComparingInt(Bounds::maxYExclusive)
                .thenComparingInt(Bounds::maxZExclusive)).toList();
        if (pieces.isEmpty()) throw new IllegalArgumentException("结构必须包含构件");
        for (var piece : pieces) {
            if (piece.minX() < bounds.minX() || piece.maxXExclusive() > bounds.maxXExclusive()
                    || piece.minY() < bounds.minY() || piece.maxYExclusive() > bounds.maxYExclusive()
                    || piece.minZ() < bounds.minZ() || piece.maxZExclusive() > bounds.maxZExclusive()) {
                throw new IllegalArgumentException("构件超出整座结构范围");
            }
        }
    }

    /** 原版构件落地时可能平移，合并前后证据，已取消的范围只扩展、不回退。 */
    public StructureRemoval merge(StructureRemoval other) {
        if (!id.equals(other.id())) throw new IllegalArgumentException("不能合并不同结构");
        if (equals(other)) return this;
        var all = new java.util.ArrayList<>(pieces);
        all.addAll(other.pieces);
        var box = new Bounds(Math.min(bounds.minX(), other.bounds.minX()),
                Math.min(bounds.minY(), other.bounds.minY()), Math.min(bounds.minZ(), other.bounds.minZ()),
                Math.max(bounds.maxXExclusive(), other.bounds.maxXExclusive()),
                Math.max(bounds.maxYExclusive(), other.bounds.maxYExclusive()),
                Math.max(bounds.maxZExclusive(), other.bounds.maxZExclusive()));
        return new StructureRemoval(id, box, all);
    }

    /** 几何修订后重新核对受影响区块，旧回执不能把新发现的屋顶范围当成已清完。 */
    public String receipt() {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            var coordinates = java.nio.ByteBuffer.allocate(24);
            for (var piece : pieces) {
                coordinates.clear();
                coordinates.putInt(piece.minX()).putInt(piece.minY()).putInt(piece.minZ());
                coordinates.putInt(piece.maxXExclusive()).putInt(piece.maxYExclusive()).putInt(piece.maxZExclusive());
                digest.update(coordinates.array());
            }
            return id + "#" + java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException missing) {
            throw new IllegalStateException("当前 Java 不支持 SHA-256", missing);
        }
    }

    public boolean intersectsChunk(int chunkX, int chunkZ) {
        int x = chunkX * 16, z = chunkZ * 16;
        return bounds.minX() < x + 16 && bounds.maxXExclusive() > x
                && bounds.minZ() < z + 16 && bounds.maxZExclusive() > z;
    }

    /** 只恢复实际构件的列，村庄构件之间的空地不属于清理范围。 */
    public int[] columnRange(int x, int z) {
        int bottom = Integer.MAX_VALUE, top = Integer.MIN_VALUE;
        for (var piece : pieces) {
            if (x < piece.minX() || x >= piece.maxXExclusive()
                    || z < piece.minZ() || z >= piece.maxZExclusive()) continue;
            bottom = Math.min(bottom, piece.minY());
            top = Math.max(top, piece.maxYExclusive());
        }
        return bottom == Integer.MAX_VALUE ? null : new int[] {bottom, top};
    }
}
