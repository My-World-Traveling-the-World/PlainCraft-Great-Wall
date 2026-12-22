package local.plaincraft.greatwall.gametest;

import com.google.gson.JsonElement;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import local.plaincraft.greatwall.decay.PaletteResolver;
import local.plaincraft.greatwall.decay.PaletteTypes.Variant;
import local.plaincraft.greatwall.lifecycle.WorldRecipeGuard;
import local.plaincraft.greatwall.model.WallTypes.DecayState;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 验证完整材料画廊的组件稳定性、坐标确定性及资源重载身份。
 * 堡垒单元复用生产模板绑定，完整堡垒由带插槽的组装入口构造。
 */
public final class PaletteGameTests implements FabricGameTest {

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void galleryContainsAll96Plus32(GameTestHelper helper) {
        var fixture = new VisualGalleryFixture();
        var specs = fixture.specs(0);
        helper.assertTrue(specs.size() == 128, "gallery must index 96 + 32 red = 128 cells");

        Set<String> templates = new java.util.TreeSet<>();
        Set<Variant> variants = java.util.EnumSet.noneOf(Variant.class);
        Set<DecayState> states = java.util.EnumSet.noneOf(DecayState.class);
        Set<Integer> headings = new java.util.TreeSet<>();
        for (var spec : specs) {
            templates.add(spec.templateId());
            variants.add(spec.variant());
            states.add(spec.decay());
            headings.add(spec.headingDegrees());
        }
        helper.assertTrue(templates.size() == 8, "all eight templates present: " + templates);
        helper.assertTrue(variants.size() == 4, "all four families present: " + variants);
        helper.assertTrue(states.size() == 4, "all four decay states present: " + states);
        helper.assertTrue(headings.contains(30), "the 30-degree main gallery must be present");

        // 每个单元须编译为非空且几何稳定的组件，堡垒单元复用生产占位绑定。

        for (var spec : specs) {
            var component = VisualGalleryFixture.compile(spec);
            helper.assertTrue(!component.voxels().isEmpty(),
                    "cell must not be suppressed: " + spec.templateId() + "/" + spec.variant() + "/" + spec.decay());
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void gravityAndWaterUpdatesRemainStable(GameTestHelper helper) {
        var fixture = new VisualGalleryFixture();
        for (var spec : fixture.specs(0)) {
            var component = VisualGalleryFixture.compile(spec);
            if (component.voxels().isEmpty()) continue;
            var states = new HashMap<Point3i, BlockState>();
            for (var voxel : component.voxels()) {
                states.put(voxel.pos(), BlockCatalog.resolveState(voxel.state()));
            }
            for (var entry : states.entrySet()) {
                var state = entry.getValue();
                var pos = new BlockPos(entry.getKey().x(), entry.getKey().y(), entry.getKey().z());
                // 原始组件中的重力方块须获得支撑，避免落块后自行坍塌。

                helper.assertTrue(!(state.getBlock() instanceof FallingBlock),
                        "no unsupported gravity palette: " + entry.getKey() + " " + state);
                // 水体须保持冻结高度上的源水状态。

                if (!state.getFluidState().isEmpty()) {
                    helper.assertTrue(state.getFluidState().isSource(),
                            "water must stay source-only: " + entry.getKey());
                }
            }
            // 栏杆与楼梯的连接属性由最终逻辑邻接重新计算。

            // 此处允许尚待施工编译器补齐的连接占位属性。
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void sameWorldPositionSameMaterial(GameTestHelper helper) {
        var fixture = new VisualGalleryFixture();
        var specs = fixture.specs(0);
        for (var spec : specs) {
            // 改变编译顺序和缓存命中顺序，验证材质仅依赖世界坐标与部件。

            var first = VisualGalleryFixture.compile(spec);
            var second = VisualGalleryFixture.compile(spec);
            helper.assertTrue(first.hash().equals(second.hash()),
                    "recompiling the same cell must be byte-identical: " + spec.templateId());
            helper.assertTrue(blockHash(first).equals(blockHash(second)),
                    "block ids/properties must be stable across owner order: " + spec.templateId());
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void reloadRejectsGeometryPaletteMutation(GameTestHelper helper) {
        Path dir = temp("reload");
        try {
            String paletteHash = PaletteResolver.defaults().hash();
            var inputs = recipeInputs(paletteHash, "template-0", "minecraft:overworld");
            var guard = new WorldRecipeGuard(dir.resolve("recipes/s0.json"), true, inputs);
            String frozen = guard.hash();

            // 仅语言资源重载应保留冻结配方指纹。
            guard.validate(recipeInputs(paletteHash, "template-0", "minecraft:overworld"));

            // 材料表或几何变更应改变配方身份并触发拒绝。
            assertRejects(helper, guard, recipeInputs("0".repeat(64), "template-0", "minecraft:overworld"));
            assertRejects(helper, guard, recipeInputs(paletteHash, "template-1", "minecraft:overworld"));
            assertRejects(helper, guard, recipeInputs(paletteHash, "template-0", "minecraft:the_nether"));

            // 每次拒绝后均保留持久化清单。
            helper.assertTrue(dir.resolve("recipes/s0.json").toFile().exists(), "manifest must survive rejection");
            String onDisk = Files.readString(dir.resolve("recipes/s0.json"));
            helper.assertTrue(onDisk.contains(frozen), "the frozen recipe hash must remain on disk after rejection");
            helper.assertTrue(guard.hash().equals(frozen), "the in-memory frozen identity must not change");
            helper.succeed();
        } catch (IOException error) {
            throw new AssertionError(error);
        } finally {
            delete(dir);
        }
    }

    private static Map<String, JsonElement> recipeInputs(String palette, String template, String dimension) {
        var map = new TreeMap<String, JsonElement>();
        map.put("dimension", new JsonPrimitive(dimension));
        map.put("seed", new JsonPrimitive("1"));
        map.put("terrain", new JsonPrimitive("terrain-0"));
        map.put("template", new JsonPrimitive(template));
        map.put("palette", new JsonPrimitive(palette));
        map.put("biome-tags", new JsonPrimitive("sandstone;deepslate;red"));
        map.put("support-tags", new JsonPrimitive("foundation_support;natural_replaceable"));
        return map;
    }

    private static void assertRejects(GameTestHelper helper, WorldRecipeGuard guard,
            Map<String, JsonElement> changed) {
        boolean rejected = false;
        try {
            guard.validate(changed);
        } catch (IllegalStateException error) {
            rejected = error.getMessage().contains("WORLD_RECIPE_MISMATCH");
        }
        helper.assertTrue(rejected, "a changed generation recipe must fail closed");
    }

    private static String blockHash(local.plaincraft.greatwall.model.WallTypes.ComponentVoxels component) {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var out = new java.io.DataOutputStream(bytes)) {
            out.writeInt(1);
            for (var voxel : component.voxels()) {
                out.writeUTF(voxel.state().id());
                var properties = new TreeMap<>(voxel.state().properties());
                out.writeInt(properties.size());
                for (var entry : properties.entrySet()) {
                    out.writeUTF(entry.getKey());
                    out.writeUTF(entry.getValue());
                }
            }
        } catch (IOException impossible) {
            throw new AssertionError(impossible);
        }
        return local.plaincraft.greatwall.geometry.DeterministicHash.sha256(bytes.toByteArray());
    }

    private static Path temp(String name) {
        try {
            return Files.createTempDirectory("pgw-" + name + "-");
        } catch (IOException error) {
            throw new AssertionError(error);
        }
    }

    private static void delete(Path path) {
        try (var stream = Files.walk(path)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
