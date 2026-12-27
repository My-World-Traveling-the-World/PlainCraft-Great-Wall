package local.plaincraft.greatwall.lifecycle;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;
import local.plaincraft.greatwall.terrain.WaterBiome;

/** 在出生点周围共享稀疏网格，按整条有限墙或无限墙的预热窗口比较候选方向。 */
final class MacroLandSurvey {
    private record Cell(boolean wet, int height) {}
    private final Point3i center;
    private final DimensionBounds bounds;
    private final int radius, step, cells, firstDistance, lastDistance;
    private final Cell[] samples;
    private int index, sampleCount;
    private NaturalTerrainOracle.ColumnCursor column;
    private final MacroRiverWater rivers;
    MacroLandSurvey(Point3i center, DimensionBounds bounds, long length) {
        this(center, bounds, length, MacroRiverWater.NONE);
    }
    MacroLandSurvey(Point3i center, DimensionBounds bounds, long length, MacroRiverWater rivers) {
        this(center, bounds, new RootAxisWindow(length, 0), rivers, 0);
    }
    MacroLandSurvey(Point3i center, DimensionBounds bounds, RootAxisWindow window, MacroRiverWater rivers, int outerRing) {
        this.rivers = rivers;
        this.center = center; this.bounds = bounds;
        firstDistance = -Math.toIntExact(window.wallLength() / 2);
        lastDistance = window.wallLength() > 0
                ? Math.toIntExact(window.wallLength() + firstDistance) : window.forwardBlocks();
        // 有限墙的中点、无限墙的起点都可能落在出生点外圈。为最远墙端再留一个网格的取整余量。
        int reach = lastDistance + outerRing;
        radius = outerRing == 0 ? Math.max(1, reach) : reach + Math.max(128, (reach + 22) / 23);
        // 半径增大时同步放大步长，圆域始终不超过49×49个网格点，避免面积级精采。
        step = Math.max(128, (radius + 23) / 24);
        cells = radius / step;
        samples = new Cell[gridCells()];
    }
    // 圆外和世界边界外的网格也经过判定，分子与分母统一按网格统计。
    int visitedCells() { return index; }
    int gridCells() { return (2 * cells + 1) * (2 * cells + 1); }
    boolean done() { return index >= gridCells(); }
    int sampleCount() { return sampleCount; }
    int radius() { return radius; }
    void advance(NaturalTerrainOracle oracle) {
        advance(oracle, key -> null);
    }
    /** 空闲通道提前取证，评分线程仍按原网格顺序合并水文和群系。 */
    void advance(NaturalTerrainOracle oracle, Function<RootSearch.ColumnKey, ColumnSample> prefetched) {
        if (done()) return;
        var key = keyAt(index);
        if (key == null) { index++; return; }
        if (column == null) {
            var ready = prefetched.apply(key);
            if (ready != null) {
                accept(key, ready);
                return;
            }
            // 粗采结果已含冻结的原始群系，后续评分直接复用。
            column = oracle.begin(key.x(), key.z(), SampleKind.COARSE);
        } else if (!column.done()) oracle.advance(column, 1);
        else {
            accept(key, oracle.finish(column));
            column = null;
        }
    }

    private void accept(RootSearch.ColumnKey key, ColumnSample sample) {
        samples[index] = new Cell(sample.upperCensored() || sample.waterTopY().isPresent()
                || waterBiome(sample.biomeKey()) || rivers.wet(center, key.x(), key.z()), sample.groundTopY());
        sampleCount++;
        index++;
    }

    /** 每批至多枚举 256 个待采列，正在串行处理的列不重复预取。 */
    List<RootSearch.ColumnKey> pending() {
        var result = new ArrayList<RootSearch.ColumnKey>();
        for (int i = index + (column == null ? 0 : 1); i < gridCells() && result.size() < 256; i++) {
            var key = keyAt(i);
            if (key != null) result.add(key);
        }
        return result;
    }

    private RootSearch.ColumnKey keyAt(int index) {
        int dx = (index / (2 * cells + 1) - cells) * step;
        int dz = (index % (2 * cells + 1) - cells) * step;
        long x = center.x() + (long) dx, z = center.z() + (long) dz;
        if ((long) dx * dx + (long) dz * dz > (long) radius * radius
                || Math.abs(x) > bounds.horizontalLimit() || Math.abs(z) > bounds.horizontalLimit()) return null;
        return new RootSearch.ColumnKey((int) x, (int) z, false, SampleKind.COARSE);
    }
    /** 选线时河湖与海洋都计入水面。 */
    static boolean waterBiome(String key) {
        return WaterBiome.from(key) != WaterBiome.LAND;
    }
    long score(Axis axis) {
        if (!done()) throw new IllegalStateException("宏观选线尚未完成");
        // 每个方向在入围时评分一次，排序直接读候选中保存的分数。
        int previousDistance = firstDistance, wetRun = 0;
        Cell previous = null;
        long cost = 0;
        // 同一网格同时比较累积起伏与陡坡。零星过水有代价，不能为躲一处浅水而跨过连续山峰。
        for (int d = firstDistance; ; d = Math.min(lastDistance, d + step)) {
            long x = axis.origin().x() + FixedMath.mulDiv(d, axis.exQ30(), 1L << 30) - center.x();
            long z = axis.origin().z() + FixedMath.mulDiv(d, axis.ezQ30(), 1L << 30) - center.z();
            var sample = sample(Math.toIntExact(FixedMath.roundDiv(x, step)),
                    Math.toIntExact(FixedMath.roundDiv(z, step)));
            if (sample == null) cost += 1_000_000;
            if (sample == null || sample.wet()) {
                cost += 128L * ++wetRun;
            } else {
                wetRun = 0;
                if (previous != null && !previous.wet()) {
                    long rise = Math.abs((long) sample.height() - previous.height());
                    long excess = Math.max(0, rise - (d - previousDistance) / 4);
                    cost += rise + 4 * excess;
                }
            }
            previous = sample;
            previousDistance = d;
            if (d == lastDistance) break;
        }
        return -cost;
    }
    private Cell sample(int gx, int gz) {
        if (gx < -cells || gx > cells || gz < -cells || gz > cells) return null;
        return samples[(gx + cells) * (2 * cells + 1) + gz + cells];
    }
}
