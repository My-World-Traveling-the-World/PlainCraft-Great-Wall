package local.plaincraft.greatwall.generation;

import java.util.Objects;
import java.util.function.BooleanSupplier;
import local.plaincraft.greatwall.model.StructureRemoval;

/** 按列恢复结构占地的天然地形；清理游标可跨刻暂停，已经施工的长城体素优先保留。 */
public final class StructureCleanupCursor<S> {
    public interface World<S> {
        int minY();
        int maxYExclusive();
        int naturalTop(int x, int z);
        S natural(int x, int y, int z);
        boolean owned(int x, int y, int z);
        S read(int x, int y, int z);
        void write(int x, int y, int z, S state);
    }

    private final StructureRemoval removal;
    private final World<S> world;
    private final int chunkX, chunkZ;
    private int column;
    private int y, top;
    private boolean started;
    private long changed;

    public StructureCleanupCursor(StructureRemoval removal, int chunkX, int chunkZ, World<S> world) {
        this.removal = Objects.requireNonNull(removal);
        this.world = Objects.requireNonNull(world);
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
    }

    public long changed() { return changed; }

    /** 额度包含已满足和受归属保护的体素，避免无写入的大范围检查绕过让步。 */
    public boolean advance(int limit, BooleanSupplier shouldYield) {
        if (limit < 1) throw new IllegalArgumentException("清理额度必须为正数");
        int visited = 0;
        while (column < 256 && visited < limit) {
            if (shouldYield.getAsBoolean()) return false;
            int x = chunkX * 16 + (column & 15), z = chunkZ * 16 + (column >> 4);
            if (!started) {
                visited++;
                var range = removal.columnRange(x, z);
                if (range == null) {
                    column++;
                    continue;
                }
                // 下填基础可能越过构件盒底，恢复到天然表面可以一并清掉这些支柱。
                y = Math.max(world.minY(), Math.min(range[0], world.naturalTop(x, z)));
                top = Math.min(world.maxYExclusive(), range[1]);
                started = true;
            }
            while (y < top && visited < limit) {
                if (shouldYield.getAsBoolean()) return false;
                visited++;
                if (!world.owned(x, y, z)) {
                    S target = world.natural(x, y, z);
                    if (!Objects.equals(world.read(x, y, z), target)) {
                        world.write(x, y, z, target);
                        changed++;
                    }
                }
                // 写入成功后才推进；异常重试仍停在尚未清掉的位置。
                y++;
            }
            if (y >= top) {
                column++;
                started = false;
            }
        }
        return column == 256;
    }
}
