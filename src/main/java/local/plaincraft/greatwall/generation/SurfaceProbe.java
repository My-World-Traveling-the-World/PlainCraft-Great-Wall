package local.plaincraft.greatwall.generation;

import java.util.Objects;
import java.util.OptionalInt;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 只读取已捕获的 T0 地形证据，缺页时报告错误。 */
public final class SurfaceProbe {
    public interface ColumnView {
        String state(int y);
        boolean solidSupport(int y);
        boolean protectedAt(int y);
        /** 长城地基可延至低谷；按完整的半开写入区间检查保护。 */
        default boolean protectedBetween(int from, int to) {
            for (int y = from; y < to; y++) if (protectedAt(y)) return true;
            return false;
        }
        boolean water(int y);
        boolean airOrReplaceablePlant(int y);
        int highestNonPlantFeet();
        String hash();
        default boolean naturalThinIce(int y) { return false; }
    }

    public SurfaceProbe() {}

    /** 水底和收口坡道需要承重面下连续三层的实测支撑。 */
    public static boolean continuousSupport(ColumnView column, int surfaceY) {
        return column.solidSupport(surfaceY - 1) && column.solidSupport(surfaceY - 2)
                && column.solidSupport(surfaceY - 3);
    }

    /** 实物墙和楼基在干地填至天然实心顶面，山脊下方的空腔不参与填筑。 */
    public static boolean supportsFoundation(ColumnView column, int surfaceY) {
        return column.water(surfaceY) ? continuousSupport(column, surfaceY)
                : column.solidSupport(surfaceY - 1);
    }

    public ProbeResult probe(ColumnView column, int walkY, DimensionBounds bounds) {
        Objects.requireNonNull(column); Objects.requireNonNull(bounds);
        int g = Math.subtractExact(walkY, 20);
        int lo = Math.max(Math.subtractExact(walkY, 32), Math.addExact(bounds.minY(), 3));
        int hi = Math.min(Math.addExact(walkY, 6), bounds.maxYExclusive() - 1);
        String hash = column.hash();
        if (lo > hi || walkY >= bounds.maxYExclusive() || walkY < bounds.minY())
            return result(ProbeKind.UPPER_CENSORED, g, OptionalInt.empty(), 0, hash);
        if (column.highestNonPlantFeet() > hi || hi + 1 >= bounds.maxYExclusive()
                || !column.airOrReplaceablePlant(hi + 1))
            return result(ProbeKind.UPPER_CENSORED, g, OptionalInt.empty(), 0, hash);
        // 选择更低支撑面前，先检查完整潜在写入高度范围。
        for (int y = hi; y >= lo - 3; y--)
            if (column.protectedAt(y)) return result(ProbeKind.PROTECTED, g, OptionalInt.empty(), 0, hash);
        OptionalInt water = OptionalInt.empty();
        OptionalInt ice = OptionalInt.empty();
        boolean exposed = true;
        for (int h = hi; h >= lo; h--) {
            if (column.water(h) || column.naturalThinIce(h)) {
                if(exposed && water.isEmpty() && column.naturalThinIce(h))ice=OptionalInt.of(h);
                if (exposed && water.isEmpty()) water = OptionalInt.of(Math.addExact(h, 1));
            } else if (!column.airOrReplaceablePlant(h)) {
                exposed = false;
            }
            if (continuousSupport(column, h)) {
                int drop = Math.max(0, Math.subtractExact(g, h));
                if (h >= walkY) return result(ProbeKind.UPPER_CENSORED, h, water, drop, hash);
                if (drop > 12) return result(ProbeKind.NO_SUPPORT, h, water, drop, hash);
                return new ProbeResult(water.isPresent() ? ProbeKind.WATER : ProbeKind.SUPPORTED,h,water,
                        water.isPresent()?OptionalInt.of(h):OptionalInt.empty(),drop,hash,ice);
            }
        }
        return result(ProbeKind.NO_SUPPORT, lo, water, Math.max(0, g - lo), hash);
    }

    private static ProbeResult result(ProbeKind kind, int ground, OptionalInt water, int drop, String hash) {
        return new ProbeResult(kind, ground, water, water.isPresent() ? OptionalInt.of(ground) : OptionalInt.empty(), drop, hash);
    }
}
