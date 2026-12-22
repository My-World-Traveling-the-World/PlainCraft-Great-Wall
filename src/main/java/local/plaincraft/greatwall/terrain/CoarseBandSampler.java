package local.plaincraft.greatwall.terrain;

import java.util.function.IntConsumer;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.Quality;
import local.plaincraft.greatwall.model.WallTypes.SampleKind;

/**
 * 用 {@link SampleKind#COARSE} 探针按固定步长扫描矩形走廊，汇总为 {@link CoarseHeightLattice}。
 *
 * <p>生产粗探针只提供密度预测，缺少水体和支撑证据。本采样器统一以无水标记入格，
 * 所得高度供后续细化判断使用。截断样本和超过推进次数上限的列计为跳过，探针异常向调用方传播。
 *
 * <p>当前仅离线测试调用此组件，正式规划通过各自的采样入口查询地形。
 */
public final class CoarseBandSampler {

    /**
     * 单列 advance 调用次数上限，每次最多申请 STEP_GRANT 个原语。
     */
    private static final int MAX_STEPS_PER_COLUMN = 4096;

    /** 每次推进申请的原语数。 */
    private static final int STEP_GRANT = 64;

    private CoarseBandSampler() {}

    /** 两端均包含的方块坐标扫描范围。 */
    public record Band(int minX, int minZ, int maxX, int maxZ) {
        public Band {
            if (maxX < minX || maxZ < minZ) throw new IllegalArgumentException("empty band");
        }
    }

    /** 扫描格网，以及有效样本数和跳过列数。 */
    public record Result(CoarseHeightLattice lattice, int samples, int skipped) {}

    /**
     * 按 {@code step} 格间距扫描走廊。
     *
     * @param step 采样间距，同时作为输出格网的单元边长
     * @param progress 可选进度回调，接收累计处理列数，包含已跳过列
     */
    public static Result sample(NaturalTerrainOracle oracle, Band band, int step, IntConsumer progress) {
        if (step < 1) throw new IllegalArgumentException("step must be >= 1");
        int width = Math.floorDiv(band.maxX() - band.minX(), step) + 1;
        int depth = Math.floorDiv(band.maxZ() - band.minZ(), step) + 1;
        var builder = new CoarseHeightLattice.Builder(step, band.minX(), band.minZ(), width, depth);
        int samples = 0;
        int skipped = 0;
        for (int x = band.minX(); x <= band.maxX(); x += step) {
            for (int z = band.minZ(); z <= band.maxZ(); z += step) {
                ColumnSample sample = probe(oracle, x, z);
                if (sample == null) {
                    skipped++;
                } else {
                    // 本入口只汇总地面预测，水体标记统一保持 false。
                    builder.offer(x, z, sample.groundTopY(), false);
                    samples++;
                }
                if (progress != null) progress.accept(samples + skipped);
            }
        }
        return new Result(builder.build(), samples, skipped);
    }

    /** 返回单列预测，截断或超过推进次数上限时返回 {@code null}。 */
    private static ColumnSample probe(NaturalTerrainOracle oracle, int x, int z) {
        var cursor = oracle.begin(x, z, SampleKind.COARSE);
        int steps = 0;
        while (!cursor.done()) {
            if (++steps > MAX_STEPS_PER_COLUMN) {
                // 归还未完成游标，释放本通道的活动槽位，后续列才能继续 begin。
                oracle.abandon(cursor);
                return null;
            }
            oracle.advance(cursor, STEP_GRANT);
        }
        ColumnSample sample = oracle.finish(cursor);
        // 接受 COARSE 或 REFERENCE 预测，截断证据不入格。
        return sample.upperCensored() || sample.quality() == Quality.CENSORED ? null : sample;
    }
}
