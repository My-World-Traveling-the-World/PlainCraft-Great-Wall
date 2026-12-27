package local.plaincraft.greatwall.gametest;

import com.google.gson.JsonElement;
import java.util.List;
import local.plaincraft.greatwall.component.S1TemplateSet;
import local.plaincraft.greatwall.lifecycle.GenerationResourceFingerprint;
import local.plaincraft.greatwall.lifecycle.WorldRecipeGuard;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;

/**
 * 配方冻结影响生成的模组版本，排除每次重新编译都会变化的源码字节摘要。
 */
public final class ProductionInputGameTests implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void baseMaterialsAndRecipeFingerprintBindModVersionsNotSourceBytes(GameTestHelper helper) throws java.io.IOException {
        for (var family : PaletteFamily.values()) for (boolean red : new boolean[] {false, true}) for (var part : Part.values()) {
            var spec = S1TemplateSet.material(family, red, part);
            helper.assertTrue(BlockCatalog.specification(BlockCatalog.resolveState(spec)).id().equals(spec.id()), "no missing block substitution");
        }
        var first = GenerationResourceFingerprint.captureProduction(helper.getLevel(), helper.getLevel().getServer().getResourceManager());
        var second = GenerationResourceFingerprint.captureProduction(helper.getLevel(), helper.getLevel().getServer().getResourceManager());
        helper.assertTrue(WorldRecipeGuard.fingerprint(first).equals(WorldRecipeGuard.fingerprint(second)),
                "the same effective worldgen inputs produce the same recipe fingerprint");
        // 单纯重新编译应保留已有配方身份。
        helper.assertTrue(first.keySet().stream().noneMatch(key -> key.startsWith("actual-source-sha256:")),
                "per-mod source-byte SHA is not part of the recipe any more");
        // 原版版本由基础配方记录，其他地形模组按实际安装情况加入。
        assertLoadedVersion(helper, "minecraft", first.get("mod:minecraft"));
        int bound = 1;
        for (var entry : first.entrySet()) {
            if (!entry.getKey().startsWith("actual-mod:")) continue;
            String id = entry.getKey().substring("actual-mod:".length());
            assertLoadedVersion(helper, id, entry.getValue());
            bound++;
        }
        for (String peer : List.of("plaincraft_great_wall", "roadweaver", "streamsreflowing", "fabric-api")) {
            helper.assertTrue(!first.containsKey("actual-mod:" + peer), "peer release excluded from the terrain recipe: " + peer);
        }
        helper.assertTrue(first.containsKey("effectiveGenerator"), "effective chunk generator included");
        helper.assertTrue(first.keySet().stream().anyMatch(key -> key.startsWith("expanded:block:")), "expanded tags included");
        System.out.println("S1C_PRODUCTION_INPUTS entries=" + first.size() + " modVersions=" + bound
                + " hash=" + WorldRecipeGuard.fingerprint(first));
        helper.succeed();
    }

    private static void assertLoadedVersion(GameTestHelper helper, String id, JsonElement value) {
        var actual = FabricLoader.getInstance().getModContainer(id).orElseThrow(
                () -> new AssertionError("recipe froze an unknown mod id: " + id)).getMetadata().getVersion();
        helper.assertTrue(value != null && actual.getFriendlyString().equals(value.getAsString()),
                "recipe binds the version actually loaded for " + id);
    }
}
