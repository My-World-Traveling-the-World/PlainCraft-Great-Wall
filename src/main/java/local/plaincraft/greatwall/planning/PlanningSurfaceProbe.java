package local.plaincraft.greatwall.planning;

import java.nio.charset.StandardCharsets;
import java.util.OptionalInt;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.DimensionBounds;
import local.plaincraft.greatwall.model.WallTypes.ProbeKind;
import local.plaincraft.greatwall.model.WallTypes.ProbeResult;

/**
 * 由规划采样列的地表、水面及调用方给出的结构保护标志生成 ProbeResult。
 * 维度底部哨兵范围返回 NO_SUPPORT，其余按保护、水体、支撑顺序分类。
 * 填方深度取 baseY 与地表高差的非负值。
 */
public final class PlanningSurfaceProbe {
    private PlanningSurfaceProbe() {
    }

    public static ProbeResult probe(ColumnSample sample, int walkY, int baseY,
            boolean protectedAtColumn, DimensionBounds bounds) {
        int ground = sample.groundTopY();
        // 维度底部的保留范围用于识别异常或不可支撑的采样结果，填方深度另行计算。
        if (ground <= bounds.minY() + 8) {
            return new ProbeResult(ProbeKind.NO_SUPPORT, ground, OptionalInt.empty(), OptionalInt.empty(),
                    Math.max(0, baseY - ground), "bedrock-sentinel:" + ground, OptionalInt.empty());
        }
        int drop = Math.max(0, baseY - ground);
        ProbeKind kind;
        if (protectedAtColumn) kind = ProbeKind.PROTECTED;
        else if (sample.waterTopY().isPresent()) kind = ProbeKind.WATER;
        else kind = ProbeKind.SUPPORTED;
        OptionalInt water = sample.waterTopY().isPresent()
                ? OptionalInt.of(sample.waterTopY().getAsInt()) : OptionalInt.empty();
        OptionalInt bed = sample.bedTopY().isPresent()
                ? OptionalInt.of(sample.bedTopY().getAsInt()) : OptionalInt.empty();
        String evidence = DeterministicHash.sha256((ground + ":" + water + ":" + bed + ":" + protectedAtColumn
                + ":" + sample.biomeKey()).getBytes(StandardCharsets.UTF_8));
        return new ProbeResult(kind, ground, water, bed, drop, evidence, OptionalInt.empty());
    }
}
