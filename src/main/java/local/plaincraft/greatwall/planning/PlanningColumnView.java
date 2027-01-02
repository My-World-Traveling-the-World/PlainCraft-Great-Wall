package local.plaincraft.greatwall.planning;

import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.Quality;

import java.nio.charset.StandardCharsets;

/**
 * 由已解析 ColumnSample 提供规划用的地形列视图。
 * 水下薄壳按原采样顺序保留，供地基穿过空腔时跳过已有岩层。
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
        int depth = sample.groundTopY() - 1 - y;
        if (depth >= 0 && depth < sample.foundationSupport().size()) {
            var state = sample.foundationSupport().get(depth).state();
            if (state.properties().isEmpty()) return state.id() + "{}";
            return state.id() + new java.util.TreeMap<>(state.properties());
        }
        if (sample.waterTopY().isPresent() && y >= sample.bedTopY().orElse(sample.groundTopY())
                && y < sample.waterTopY().getAsInt()) return "minecraft:water{}";
        return "minecraft:air{}";
    }

    @Override
    public boolean solidSupport(int y) {
        int depth = sample.groundTopY() - 1 - y;
        return sample.quality() == Quality.REFERENCE && !sample.upperCensored()
                && depth >= 0 && depth < sample.foundationSupport().size()
                && sample.foundationSupport().get(depth).solidSupport();
    }

    @Override
    public boolean protectedAt(int y) {
        return false; // 结构保护由 ProtectedColumnView 根据规划结构盒叠加。
    }

    // 此视图只携带原始精采地形；真实结构区间由外层视图按盒查询。
    @Override public boolean protectedBetween(int from, int to) { return false; }

    @Override
    public boolean water(int y) {
        int depth = sample.groundTopY() - 1 - y;
        if (depth >= 0 && depth < sample.foundationSupport().size())
            return sample.foundationSupport().get(depth).state().id().equals("minecraft:water");
        return sample.waterTopY().isPresent()
                && y >= sample.bedTopY().orElse(sample.groundTopY())
                && y < sample.waterTopY().getAsInt();
    }

    @Override
    public boolean airOrReplaceablePlant(int y) {
        if (y < sample.groundTopY()) {
            return switch (state(y)) {
                case "minecraft:air{}", "minecraft:cave_air{}", "minecraft:void_air{}" -> true;
                default -> false;
            };
        }
        return !solidSupport(y) && !water(y);
    }

    @Override
    public int highestNonPlantFeet() {
        int depth = sample.foundationSupport().size();
        if (depth <= 3 || !sample.hasContinuousFoundation()) return sample.groundTopY();
        return sample.groundTopY() - (depth - 3);
    }

    @Override
    public String hash() {
        var cached = hash;
        if (cached != null) return cached;
        // 保留原 List.toString 的分隔符和属性排序，逐层写入同一个缓冲区。
        var text = new StringBuilder(192);
        text.append(x).append(':').append(z).append(':').append(sample.groundTopY()).append(':')
                .append(sample.waterTopY()).append(':').append(sample.bedTopY()).append(':')
                .append(sample.quality()).append(':').append(sample.upperCensored()).append(":[");
        var support = sample.foundationSupport();
        for (int i = 0; i < support.size(); i++) {
            if (i != 0) text.append(", ");
            var layer = support.get(i);
            var state = layer.state();
            text.append(state.id());
            if (state.properties().isEmpty()) text.append("{}");
            else text.append(new java.util.TreeMap<>(state.properties()));
            text.append(':').append(layer.solidSupport());
        }
        return hash = DeterministicHash.sha256(text.append(']').toString().getBytes(StandardCharsets.UTF_8));
    }
}
