package local.plaincraft.greatwall.planning;

import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;

import java.nio.charset.StandardCharsets;

/**
 * 由已解析 ColumnSample 提供规划用的地形列视图。
 * 地表以下推导为石质支撑，水体区间保留水状态，其他位置为空气。
 * 结构保护另由 ProtectedColumnView 叠加，摘要按需计算。
 */
public final class PlanningColumnView implements SurfaceProbe.ColumnView {
    private final int x, z;
    private final ColumnSample sample;
    /** 首次读取时计算该不可变采样列的摘要，后续查询复用结果。 */
    private String hash;

    public PlanningColumnView(int x, int z, ColumnSample sample) {
        this.x = x;
        this.z = z;
        this.sample = sample;
    }

    /** 样本是不可变记录；跨单元复用比较完整证据，不能仅信任摘要或对象地址。 */
    public ColumnSample frozenSample() { return sample; }

    @Override
    public String state(int y) {
        if (y < sample.groundTopY()) return "minecraft:stone{}";
        if (sample.waterTopY().isPresent() && y >= sample.bedTopY().orElse(sample.groundTopY())
                && y < sample.waterTopY().getAsInt()) return "minecraft:water{}";
        return "minecraft:air{}";
    }

    @Override
    public boolean solidSupport(int y) {
        return y < sample.groundTopY();
    }

    @Override
    public boolean protectedAt(int y) {
        return false; // 结构保护由 ProtectedColumnView 根据规划结构盒叠加。
    }

    // 此视图只携带原始精采地形；真实结构区间由外层视图按盒查询。
    @Override public boolean protectedBetween(int from, int to) { return false; }

    @Override
    public boolean water(int y) {
        return sample.waterTopY().isPresent()
                && y >= sample.bedTopY().orElse(sample.groundTopY())
                && y < sample.waterTopY().getAsInt();
    }

    @Override
    public boolean airOrReplaceablePlant(int y) {
        return !solidSupport(y) && !water(y);
    }

    @Override
    public int highestNonPlantFeet() {
        return sample.groundTopY();
    }

    @Override
    public String hash() {
        var cached = hash;
        if (cached != null) return cached;
        return hash = DeterministicHash.sha256((x + ":" + z + ":" + sample.groundTopY() + ":"
                + sample.waterTopY() + ":" + sample.bedTopY()).getBytes(StandardCharsets.UTF_8));
    }
}
