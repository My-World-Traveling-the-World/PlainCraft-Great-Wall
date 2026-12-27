package local.plaincraft.greatwall.generation;

import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.compat.biome.RouteBiomeMask;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import local.plaincraft.greatwall.model.WallTypes.Bounds;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

/** 与墙体同一次区块装饰。只在实际写入长城群系的草地播种，门楼和通道旁保留空带。 */
final class WallLandscaping {
    private static final AtomicBoolean REPORTED = new AtomicBoolean();

    private WallLandscaping() {}

    static boolean decorate(ServerLevel level, WorldGenLevel world, ChunkKey key) {
        try {
            var services = WorldServices.find(level.getServer());
            if (services == null || !services.productionFixture() || services.recipeRejected()) return false;
            var runtime = services.biomeRuntime();
            if (runtime == null || runtime.closed() || !runtime.identityBound()) return false;
            var mask = runtime.find(key).orElse(null);
            if (mask == null || WholeStructureRemoval.intersectsSanctuary(level, key.x() * 16, key.z() * 16))
                return false;
            var chunk = world.getChunk(key.x(), key.z());
            if (chunk instanceof LevelChunk) return false;
            return plant(new Ground(chunk, mask, runtime.requireIdentity(), services.structures()),
                    level.getSeed(), key.x(), key.z());
        } catch (RuntimeException failure) {
            if (REPORTED.compareAndSet(false, true))
                GreatWallMod.LOGGER.warn("[GreatWall] 跳过本块可选景观 {}", key, failure);
            return false;
        }
    }

    interface Plot {
        boolean plant(int x, int z, int height, int variation);
    }

    /** 每块使用自己的随机序列。相邻区块的完成次序不会改变花色和树形。 */
    static boolean plant(Plot plot, long seed, int cx, int cz) {
        var random = new SplittableRandom(seed ^ (cx * 341873128712L + cz * 132897987541L));
        int x = cx * 16, z = cz * 16;
        boolean changed = false;
        if (random.nextInt(3) == 0) {
            int height = random.nextInt(3, 6);
            changed = plot.plant(x + random.nextInt(2, 14), z + random.nextInt(2, 14), height, random.nextInt(4));
        }
        int clusters = random.nextInt(1, 4);
        for (int i = 0; i < clusters; i++) {
            int centerX = x + random.nextInt(3, 13), centerZ = z + random.nextInt(3, 13);
            int color = random.nextInt(5);
            if (random.nextInt(4) == 0) changed |= plot.plant(centerX, centerZ, 2, 0);
            for (int j = 0; j < 4; j++) {
                changed |= plot.plant(centerX + random.nextInt(-2, 3), centerZ + random.nextInt(-2, 3), 1, color);
            }
        }
        return changed;
    }

    private record Ground(ChunkAccess chunk, RouteBiomeMask mask, Holder<Biome> biome,
                          StructurePlacementGuard structures) implements Plot {
        @Override public boolean plant(int x, int z, int height, int variation) {
            if (!mask.biomeAt(x, z)) return false;
            int floor = chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x & 15, z & 15);
            if (floor < chunk.getMinBuildHeight() || floor + height >= chunk.getMaxBuildHeight()) return false;
            var cursor = new BlockPos.MutableBlockPos(x, floor, z);
            if (chunk.getBlockState(cursor).is(Blocks.SHORT_GRASS)) floor--;
            if (!chunk.getBlockState(cursor.set(x, floor, z)).is(Blocks.GRASS_BLOCK)) return false;
            int y = floor + 1;
            int radius = height == 1 ? 0 : 1;
            int margin = height == 1 ? 2 : height == 2 ? 4 : 7;
            if (structures.intersects(new Bounds(x - radius, Integer.MIN_VALUE, z - radius,
                    x + radius + 1, Integer.MAX_VALUE, z + radius + 1), margin)) return false;
            // 内圈只长矮冠，外圈稀疏点缀略高的白桦和橡树。
            if (height > 3 && !mask.edgeAt(x, z)) height = mask.lowAt(x, z) ? 4 : 3;
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (!biome.equals(chunk.getNoiseBiome(QuartPos.fromBlock(x + dx), QuartPos.fromBlock(y),
                            QuartPos.fromBlock(z + dz)))) return false;
                    for (int dy = 0; dy < height; dy++) {
                        var state = chunk.getBlockState(cursor.set(x + dx, y + dy, z + dz));
                        if (!state.isAir() && !(dy == 0 && state.is(Blocks.SHORT_GRASS))) return false;
                    }
                }
            }
            if (height == 1) {
                Block flower = switch (variation) {
                    case 0 -> Blocks.POPPY;
                    case 1 -> Blocks.CORNFLOWER;
                    case 2 -> Blocks.OXEYE_DAISY;
                    case 3 -> Blocks.AZURE_BLUET;
                    default -> Blocks.DANDELION;
                };
                chunk.setBlockState(cursor.set(x, y, z), flower.defaultBlockState(), false);
            } else {
                plantWoody(x, y, z, height, height > 3 && variation == 0);
            }
            return true;
        }

        private void plantWoody(int x, int y, int z, int height, boolean birch) {
            var log = (birch ? Blocks.BIRCH_LOG : Blocks.OAK_LOG).defaultBlockState();
            var leaves = (birch ? Blocks.BIRCH_LEAVES : Blocks.OAK_LEAVES).defaultBlockState();
            int crown = y + height - 2;
            for (int h = y; h <= crown; h++) chunk.setBlockState(new BlockPos(x, h, z), log, false);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    int distance = Math.abs(dx) + Math.abs(dz);
                    if (distance > 0 && (height > 2 || distance == 1)) {
                        chunk.setBlockState(new BlockPos(x + dx, crown, z + dz),
                                leaves.setValue(LeavesBlock.DISTANCE, distance), false);
                    }
                    if (distance == 0 || (height > 3 && distance == 1)) {
                        chunk.setBlockState(new BlockPos(x + dx, crown + 1, z + dz),
                                leaves.setValue(LeavesBlock.DISTANCE, distance + 1), false);
                    }
                }
            }
        }
    }
}
