package local.plaincraft.greatwall.generation;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import local.plaincraft.greatwall.model.StructureRemoval;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

/** 后台准备天然列，服务端游标只处理当前已加载区块中的实际方块。 */
final class NaturalStructureCleanup {
    private record Terrain(NoiseColumn[] columns, int[] tops) {}
    private final CompletableFuture<Terrain> terrain;
    private final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
    private StructureCleanupCursor<BlockState> cursor;

    NaturalStructureCleanup(ServerLevel level, LevelChunk chunk, StructureRemoval removal, Executor executor) {
        var generator = level.getChunkSource().getGenerator();
        var randomState = level.getChunkSource().randomState();
        var heights = LevelHeightAccessor.create(level.getMinBuildHeight(), level.getHeight());
        int chunkX = chunk.getPos().x, chunkZ = chunk.getPos().z;
        // 工作线程持有冻结的生成输入，不访问区块、实体或服务端世界。
        terrain = CompletableFuture.supplyAsync(() -> {
            var columns = new NoiseColumn[256];
            var tops = new int[256];
            for (int i = 0; i < 256; i++) {
                if (cancelled.get() || Thread.currentThread().isInterrupted())
                    throw new java.util.concurrent.CancellationException();
                int x = chunkX * 16 + (i & 15), z = chunkZ * 16 + (i >> 4);
                if (removal.columnRange(x, z) == null) continue;
                var column = generator.getBaseColumn(x, z, heights, randomState);
                columns[i] = column;
                int y = heights.getMaxBuildHeight() - 1;
                while (y >= heights.getMinBuildHeight()
                        && (column.getBlock(y).isAir() || !column.getBlock(y).getFluidState().isEmpty())) y--;
                tops[i] = y + 1;
            }
            return new Terrain(columns, tops);
        }, executor);
    }

    boolean advance(ServerLevel level, LevelChunk chunk, StructureRemoval removal,
            java.util.function.BooleanSupplier shouldYield) {
        if (!terrain.isDone()) return false;
        if (cursor == null) {
            var natural = terrain.join();
            cursor = new StructureCleanupCursor<>(removal, chunk.getPos().x, chunk.getPos().z,
                    new StructureCleanupCursor.World<>() {
                private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                private int index(int x, int z) { return (x & 15) | (z & 15) << 4; }
                public int minY() { return level.getMinBuildHeight(); }
                public int maxYExclusive() { return level.getMaxBuildHeight(); }
                public int naturalTop(int x, int z) { return natural.tops()[index(x, z)]; }
                public BlockState natural(int x, int y, int z) { return natural.columns()[index(x, z)].getBlock(y); }
                public boolean owned(int x, int y, int z) {
                    var ownership = chunk.getAttached(TerrainMarkers.OWNERSHIP);
                    return ownership != null && ownership.mask().contains(new Point3i(x, y, z));
                }
                public BlockState read(int x, int y, int z) { return chunk.getBlockState(pos.set(x, y, z)); }
                public void write(int x, int y, int z, BlockState target) {
                    pos.set(x, y, z);
                    // 不掉落建筑容器物资；世界写入口同时维护光照、高度图及客户端更新。
                    level.removeBlockEntity(pos);
                    level.setBlock(pos, target,
                            Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS);
                    if (chunk.getBlockState(pos) != target) throw new IllegalStateException("建筑清理落块未生效 " + pos);
                }
            });
        }
        return cursor.advance(4096, shouldYield);
    }

    long changed() { return cursor == null ? 0 : cursor.changed(); }
    void close() {
        cancelled.set(true);
        terrain.cancel(true);
    }
}
