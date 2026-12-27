package local.plaincraft.greatwall.generation;

import java.util.Arrays;
import java.util.function.BooleanSupplier;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.model.WallTypes.IntentKind;
import local.plaincraft.greatwall.model.WallTypes.Part;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.VoxelIntent;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;

/** 在真实屋檐和墙垛之上开天。按列检查接触净空的覆土，远处悬空山体留在原位。 */
final class WallClearance {
    private static final int EMPTY = Integer.MIN_VALUE;
    private static final int HEADROOM = 4;

    /** 与归属扫描共用一次体素遍历。模板内的空气、屋檐和墙脚都占地。 */
    static final class Outline {
        private final int[] tops = new int[256];
        private final int[] reserved = new int[256];
        private final boolean[] occupied = new boolean[256];
        private int[][] borders;

        Outline() {
            Arrays.fill(tops, EMPTY);
            Arrays.fill(reserved, EMPTY);
        }

        void include(VoxelIntent voxel) {
            int index = (voxel.pos().z() & 15) * 16 + (voxel.pos().x() & 15);
            occupied[index] = true;
            if (voxel.kind() == IntentKind.KEEP || voxel.kind() == IntentKind.FLUID)
                reserved[index] = Math.max(reserved[index], voxel.pos().y());
            if (voxel.kind() == IntentKind.SOLID && voxel.part() != Part.FOUNDATION)
                tops[index] = Math.max(tops[index], voxel.pos().y());
        }

        /** 只发布邻块两格内能用到的实体顶面。地基、保留列和水门下层不作为收坡依据。 */
        int[] edgeHeights() {
            int[] edge = null;
            for (int i = 0; i < tops.length; i++) {
                int x = i & 15, z = i >> 4;
                if (x >= 2 && x < 14 && z >= 2 && z < 14 || tops[i] <= reserved[i]) continue;
                if (edge == null) {
                    edge = new int[256];
                    Arrays.fill(edge, EMPTY);
                }
                edge[i] = tops[i];
            }
            return edge;
        }

        void neighbors(int[][] borders) { this.borders = borders; }

        private int neighborTop(int x, int z) {
            int index = (z & 15) * 16 + (x & 15);
            if (x >= 0 && x < 16 && z >= 0 && z < 16)
                return tops[index] > reserved[index] ? tops[index] : EMPTY;
            if (borders == null) return EMPTY;
            int[] edge = borders[4 + (z >> 4) * 3 + (x >> 4)];
            return edge == null ? EMPTY : edge[index];
        }

        int floor(int index) {
            // 水门下层有水，水门屋顶上方仍需要净空。
            if (occupied[index]) return reserved[index] >= tops[index] ? EMPTY : tops[index];
            int x = index & 15, z = index >> 4;
            int floor = Integer.MAX_VALUE;
            // 邻块只提供已发布的轮廓，每次施工只写当前区块的地表。
            for (int dz = -2; dz <= 2; dz++) {
                for (int dx = -2; dx <= 2; dx++) {
                    int distance = Math.abs(dx) + Math.abs(dz);
                    if (distance > 2) continue;
                    int neighbor = neighborTop(x + dx, z + dz);
                    if (neighbor != EMPTY) floor = Math.min(floor, neighbor + distance);
                }
            }
            return floor == Integer.MAX_VALUE ? EMPTY : floor;
        }
    }

    static StructurePlacementGuard published(ServerLevel level) {
        var services = WorldServices.find(level.getServer());
        return services != null && services.productionFixture() && !services.recipeRejected()
                ? services.structures() : null;
    }

    /** 墙边恰落在区块线时，邻侧可能没有任何实体计划。只在首次地形装饰时收坡。 */
    static void clearEmptyNeighbor(ServerLevel level, WorldGenLevel world, ChunkKey key) {
        var published = published(level);
        if (published == null || published.hasFootprint(key.x(), key.z())) return;
        var borders = published.bordersAround(key.x(), key.z());
        if (borders == null || WholeStructureRemoval.intersectsSanctuary(level, key.x() * 16, key.z() * 16)) return;
        var chunk = world.getChunk(key.x(), key.z());
        if (chunk instanceof LevelChunk || chunk.getAttached(TerrainMarkers.PRODUCTION) != null) return;
        var outline = new Outline();
        outline.neighbors(borders);
        new WallClearance(outline, key, chunk.getMaxBuildHeight()).advance(chunk, () -> false);
    }

    enum Material { AIR, NATURAL, PROTECTED }
    interface Column {
        Material material(int x, int y, int z);
        void clear(int x, int y, int z);
    }

    private final Outline outline;
    private final int originX, originZ, ceiling;
    private int index, floor = EMPTY, nextY, top;
    private boolean clearing;

    WallClearance(Outline outline, ChunkKey key, int ceiling) {
        this.outline = outline;
        this.originX = key.x() * 16;
        this.originZ = key.z() * 16;
        this.ceiling = ceiling;
    }

    boolean advance(ChunkAccess chunk, BooleanSupplier shouldYield) {
        return advance(new Column() {
            private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

            public Material material(int x, int y, int z) {
                var state = chunk.getBlockState(pos.set(x, y, z));
                if (state.isAir()) return Material.AIR;
                if (!BlockCatalog.removableOverburden(state)) return Material.PROTECTED;
                if (chunk instanceof LevelChunk loaded && OwnershipMutations.wasChanged(loaded, new Point3i(x, y, z)))
                    return Material.PROTECTED;
                return Material.NATURAL;
            }

            public void clear(int x, int y, int z) {
                var air = Blocks.AIR.defaultBlockState();
                if (chunk instanceof LevelChunk loaded)
                    loaded.getLevel().setBlock(new BlockPos(x, y, z), air, WallBodyBackfill.updateFlags(true, 0));
                else chunk.setBlockState(pos.set(x, y, z), air, false);
            }
        }, shouldYield);
    }

    /** 先找连续覆土的上沿，再从上往下清。补建可在任意格停下，续跑时重新检查方块。 */
    boolean advance(Column column, BooleanSupplier shouldYield) {
        while (index < 256) {
            if (shouldYield.getAsBoolean()) return false;
            if (floor == EMPTY) {
                floor = outline.floor(index);
                if (floor == EMPTY) {
                    index++;
                    continue;
                }
                nextY = floor + 1;
                top = floor;
            }
            int x = originX + (index & 15), z = originZ + (index >> 4);
            if (!clearing) {
                var material = nextY < ceiling ? column.material(x, nextY, z) : Material.PROTECTED;
                if (material == Material.NATURAL) {
                    top = nextY++;
                    continue;
                }
                if (material == Material.AIR && nextY < floor + HEADROOM) {
                    nextY++;
                    continue;
                }
                clearing = true;
            }
            if (top > floor) {
                var material = column.material(x, top, z);
                if (material == Material.NATURAL) column.clear(x, top, z);
                if (material != Material.PROTECTED) {
                    top--;
                    continue;
                }
            }
            index++;
            floor = EMPTY;
            clearing = false;
        }
        return true;
    }
}
