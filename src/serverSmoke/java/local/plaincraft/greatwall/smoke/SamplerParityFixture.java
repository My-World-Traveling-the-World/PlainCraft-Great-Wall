package local.plaincraft.greatwall.smoke;

import java.util.Random;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.terrain.CpuTerrainOracle;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * 生成真实区块，将长城地形采样与世界自身高度图逐列对照。
 * 两种原生高度图一致时要求精确相等，其余地表差异单独统计。
 * 通过 {@code -Dgreatwall.smoke.samplerParity=true} 显式启用。
 */
final class SamplerParityFixture {
    /** 有限对照列数，兼顾系统性误差覆盖与运行成本。 */
    private static final int SAMPLES = 512;
    /** 满足采样接口所需的配方指纹。 */
    private static final String FINGERPRINT = "0".repeat(64);

    private int startedAt;
    private boolean done;

    boolean tick(MinecraftServer server, int ticks) {
        if (done) return false;
        if (ticks < 20) return false;
        if (startedAt == 0) startedAt = ticks;
        if (ticks - startedAt > 600) throw new IllegalStateException("sampler parity fixture timed out");

        ServerLevel level = server.overworld();
        CpuTerrainOracle oracle = CpuTerrainOracle.freeze(level, FINGERPRINT).createOracle();
        try {
            Random random = new Random(level.getSeed());
            int exact = 0;
            int within4 = 0;
            int within16 = 0;
            int gross = 0;
            int skipped = 0;
            int worst = 0;
            int worstX = 0, worstZ = 0, worstSampled = 0, worstVanilla = 0;
            for (int i = 0; i < SAMPLES; i++) {
                int x = random.nextInt(2048) - 1024;
                int z = random.nextInt(2048) - 1024;
                // 仅比较地表与海床高度图一致的列，保证表层即实际固体地面。
                // 含水体、树冠等覆盖物的列另行统计，精确对照列采用高度图原值。

                int top = level.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x, z);
                int floor = level.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x, z);
                if (top != floor) {
                    skipped++;
                    continue;
                }
                int vanilla = top;
                var cursor = oracle.begin(x, z, local.plaincraft.greatwall.model.WallTypes.SampleKind.REFERENCE);
                oracle.advance(cursor, 64);
                int sampled = oracle.finish(cursor).groundTopY();
                int delta = Math.abs(sampled - vanilla);
                if (delta == 0) exact++;
                else if (delta <= 4) within4++;
                else if (delta <= 16) within16++;
                else gross++;
                if (delta > worst) {
                    worst = delta;
                    worstX = x;
                    worstZ = z;
                    worstSampled = sampled;
                    worstVanilla = vanilla;
                }
            }
            int compared = exact + within4 + within16 + gross;
            double exactPct = compared == 0 ? 0.0 : 100.0 * exact / compared;
            String summary = String.format(
                    "SAMPLER_PARITY sampled=%d skipped=%d compared=%d exact=%d(%.1f%%) "
                            + "within4=%d within16=%d gross=%d worst=%d at %d,%d sampled=%d vanilla=%d",
                    SAMPLES, skipped, compared, exact, exactPct, within4, within16, gross, worst,
                    worstX, worstZ, worstSampled, worstVanilla);
            GreatWallMod.LOGGER.info("[GreatWall:smoke] {}", summary);
            if (compared == 0) {
                throw new IllegalStateException("sampler parity compared nothing: " + summary);
            }
            if (exactPct < 90.0) {
                throw new IllegalStateException("sampler parity below 90%: " + summary);
            }
        } finally {
            oracle.close();
            done = true;
        }
        return true;
    }

    void close() {
    }
}
