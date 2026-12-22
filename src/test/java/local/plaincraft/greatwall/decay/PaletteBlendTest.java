package local.plaincraft.greatwall.decay;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import local.plaincraft.greatwall.decay.PaletteTypes.*;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import org.junit.jupiter.api.Test;

/** 验证八格分段常值群系混合与材质族分类。窗口为 [S-1024, S+1024) Q8，群系边界位于相邻站点中点。 */
class PaletteBlendTest {
    private static final long BLOCK = 256L;

    @Test
    void exactEightBlockBand() {
        // 两站分别位于 0 和 2048*256 Q8，边界取两站弧长的整除中点。
        var ribbon = List.of(
                new BiomeStation(0, "minecraft:plains", Variant.STONE),
                new BiomeStation(2048L * BLOCK, "minecraft:plains", Variant.DEEPSLATE));
        long boundary = Math.floorDiv(0 + 2048L * BLOCK, 2);

        // b-4 的完整窗口位于边界左侧，应全部使用 STONE。
        var left = PaletteBlend.at(boundary - 1024, ribbon);
        assertEquals(List.of(new Weight(Variant.STONE, 65536)), left.weights());
        assertEquals(65536, sum(left));

        // b 的窗口由边界平分，两种材质各占一半。
        var center = PaletteBlend.at(boundary, ribbon);
        assertEquals(List.of(
                new Weight(Variant.STONE, 32768),
                new Weight(Variant.DEEPSLATE, 32768)), center.weights());
        assertEquals(65536, sum(center));

        // b+4 的完整窗口位于边界右侧，应全部使用 DEEPSLATE。
        var right = PaletteBlend.at(boundary + 1024, ribbon);
        assertEquals(List.of(new Weight(Variant.DEEPSLATE, 65536)), right.weights());
        assertEquals(65536, sum(right));

        // 超出 b±4 后应结束混合。
        assertEquals(Variant.STONE, PaletteBlend.choose(PaletteBlend.at(boundary - 1025, ribbon), 0));
        assertEquals(Variant.STONE, PaletteBlend.choose(PaletteBlend.at(boundary - 1025, ribbon), -1));
        assertEquals(Variant.DEEPSLATE, PaletteBlend.choose(PaletteBlend.at(boundary + 1025, ribbon), 0));
        assertEquals(Variant.DEEPSLATE, PaletteBlend.choose(PaletteBlend.at(boundary + 1025, ribbon), Long.MAX_VALUE));

        // 重复查询应得到相同权重与摘要。
        assertEquals(center, PaletteBlend.at(boundary, ribbon));
        assertEquals(center.hash(), PaletteBlend.at(boundary, ribbon).hash());
        assertTrue(center.hash().matches("[0-9a-f]{64}"), "hash must be 64 lowercase hex");
    }

    @Test
    void multipleBoundariesNormalizeExactly() {
        // 在 0/512/1024/1536/2048 Q8 设置站点，覆盖八格内多次群系切换。
        var ribbon = List.of(
                new BiomeStation(0, "minecraft:plains", Variant.STONE),
                new BiomeStation(512, "minecraft:plains", Variant.DEEPSLATE),
                new BiomeStation(1024, "minecraft:plains", Variant.SANDSTONE),
                new BiomeStation(1536, "minecraft:plains", Variant.RED_SANDSTONE),
                new BiomeStation(2048, "minecraft:plains", Variant.STONE));

        for (long s = -2048; s <= 4096; s += 1) {
            Mix mix = PaletteBlend.at(s, ribbon);
            assertEquals(65536, sum(mix), "mix at S=" + s + " must normalize to 65536");
            for (Weight w : mix.weights()) assertTrue(w.weightQ16() > 0, "no zero weights at S=" + s);
            // 权重摘要应与查询顺序无关。
            assertEquals(expectedHash(mix.weights()), mix.hash(), "hash at S=" + s);
            // 重复查询及跨区块平移后保持确定性。
            assertEquals(mix, PaletteBlend.at(s, ribbon));
        }
        // 远处站点沿用相同的权重归一化规则。
        var far = PaletteBlend.at(2048L * BLOCK * 3, ribbon);
        assertEquals(65536, sum(far));
        assertEquals(expectedHash(far.weights()), far.hash());
        // 混合结果应接受无符号随机值进行选择。
        for (long s : new long[] {0, 512, 768, 1024, 1280, 1792, 2048}) {
            Mix mix = PaletteBlend.at(s, ribbon);
            assertNotNull(PaletteBlend.choose(mix, 0));
            assertNotNull(PaletteBlend.choose(mix, Long.MIN_VALUE));
            assertNotNull(PaletteBlend.choose(mix, Long.MAX_VALUE));
        }
    }

    @Test
    void unknownBiomeFallsBackAndTagsWin() {
        // 手工快照验证标签优先级，红砂岩需要同时属于砂岩与红砂岩集合。
        var snapshot = new Snapshot(
                Set.of("minecraft:desert", "minecraft:badlands"),
                Set.of("minecraft:dark_forest"),
                Set.of("minecraft:badlands", "minecraft:mesa_red"),
                PaletteResolver.defaults(),
                "a".repeat(64));
        var index = new BiomePaletteIndex(snapshot);

        // 显式标签分类优先。
        assertEquals(Variant.SANDSTONE, index.classify("minecraft:desert"));
        assertEquals(Variant.DEEPSLATE, index.classify("minecraft:dark_forest"));
        // 同时匹配两类标签时选择红砂岩。
        assertEquals(Variant.RED_SANDSTONE, index.classify("minecraft:badlands"));
        // 仅匹配红砂岩标签时仍使用默认材质族。
        assertEquals(Variant.STONE, index.classify("minecraft:mesa_red"));
        // 未知群系回退为石材。
        assertEquals(Variant.STONE, index.classify("minecraft:plains"));
        assertEquals(Variant.STONE, index.classify("minecraft:no_such_biome"));
        assertEquals(Variant.STONE, index.classify("examplemod:custom_forest"));
    }

    @Test
    void emptyAndUnorderedRibbonsFailClosed() {
        // 拒绝空材质带。
        invalid(() -> PaletteBlend.at(0, List.of()));
        // 拒绝倒序站点。
        invalid(() -> PaletteBlend.at(0, List.of(
                new BiomeStation(2048L * BLOCK, "minecraft:plains", Variant.STONE),
                new BiomeStation(0, "minecraft:plains", Variant.DEEPSLATE))));
        // 拒绝重复弧长站点。
        invalid(() -> PaletteBlend.at(0, List.of(
                new BiomeStation(0, "minecraft:plains", Variant.STONE),
                new BiomeStation(0, "minecraft:plains", Variant.DEEPSLATE))));
        // 单站材质带应归一化为一种材质。
        var single = PaletteBlend.at(0, List.of(
                new BiomeStation(1024L * BLOCK, "minecraft:plains", Variant.STONE)));
        assertEquals(List.of(new Weight(Variant.STONE, 65536)), single.weights());
        assertEquals(Variant.STONE, PaletteBlend.choose(single, 0));
        assertEquals(Variant.STONE, PaletteBlend.choose(single, Long.MAX_VALUE));
    }

    private static long sum(Mix mix) {
        long total = 0;
        for (Weight w : mix.weights()) total += w.weightQ16();
        return total;
    }

    private static String expectedHash(List<Weight> weights) {
        StringBuilder text = new StringBuilder();
        for (Weight w : weights) text.append(w.variant().name()).append(':').append(w.weightQ16()).append(';');
        return DeterministicHash.sha256(text.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void invalid(org.junit.jupiter.api.function.Executable action) {
        assertEquals(FailureCode.INVALID_RESOURCE, assertThrows(WallFailure.class, action).code());
    }
}
