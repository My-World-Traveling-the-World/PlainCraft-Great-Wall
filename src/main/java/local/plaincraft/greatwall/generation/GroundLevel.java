package local.plaincraft.greatwall.generation;

import java.util.Arrays;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * 展台占地的落脚层采样器，逐列取 {@code chunk.getHeight(WORLD_SURFACE) + 1}。
 * 使用写入前的地表中位数落位，并保留原始列高度供地基填充。
 */
public final class GroundLevel {
    /** 存在未加载区块，调用方应在后续刻重试。 */
    public static final int MISSING = Integer.MIN_VALUE;

    private GroundLevel() {
    }

    /** 返回占地落脚层的中位数，任一区块缺失时返回 {@link #MISSING}。 */
    public static int median(ServerLevel level, int x0, int z0, int width, int depth) {
        if (width <= 0 || depth <= 0) return MISSING;
        return fill(level, x0, z0, width, depth, new int[width * depth]);
    }

    /** 将逐列落脚层写入 out[dx * depth + dz] 并返回中位数，供落位和地基共用同批地形。 */
    public static int fill(ServerLevel level, int x0, int z0, int width, int depth, int[] out) {
        if (level == null || out == null || width <= 0 || depth <= 0) return MISSING;
        if (out.length < width * depth) return MISSING;
        int[] sorted = new int[width * depth];
        int n = 0;
        for (int dx = 0; dx < width; dx++) {
            for (int dz = 0; dz < depth; dz++) {
                int x = x0 + dx;
                int z = z0 + dz;
                LevelChunk chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                if (chunk == null) return MISSING;
                // 区块高度图结果加一，得到地表上方第一层空气。
                int landing = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x & 15, z & 15) + 1;
                out[dx * depth + dz] = landing;
                sorted[n++] = landing;
            }
        }
        if (n == 0) return MISSING;
        Arrays.sort(sorted, 0, n);
        return sorted[(n - 1) / 2];
    }
}
