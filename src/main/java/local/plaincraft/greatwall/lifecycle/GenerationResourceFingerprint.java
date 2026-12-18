package local.plaincraft.greatwall.lifecycle;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.mojang.serialization.JsonOps;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;

public final class GenerationResourceFingerprint {
    private GenerationResourceFingerprint() {}

    public static Map<String, JsonElement> capture(ServerLevel level, ResourceManager resources) throws IOException {
        var inputs = new TreeMap<String, JsonElement>();
        inputs.put("probeAlgorithm", new JsonPrimitive(1));
        inputs.put("seed", new JsonPrimitive(level.getSeed()));
        inputs.put("dimension", new JsonPrimitive(level.dimension().location().toString()));
        inputs.put("minY", new JsonPrimitive(level.getMinBuildHeight()));
        inputs.put("maxYExclusive", new JsonPrimitive(level.getMaxBuildHeight()));
        var ops = RegistryOps.create(JsonOps.INSTANCE, level.registryAccess());
        var generator = level.getChunkSource().getGenerator();
        inputs.put("effectiveGenerator", ChunkGenerator.CODEC.encodeStart(ops, generator).getOrThrow());
        if (generator instanceof NoiseBasedChunkGenerator noise) {
            inputs.put("effectiveNoiseSettings", NoiseGeneratorSettings.DIRECT_CODEC
                    .encodeStart(ops, noise.generatorSettings().value()).getOrThrow());
        }
        captureServerData(resources, inputs);
        var config = FabricLoader.getInstance().getConfigDir().resolve("tectonic.json");
        if (FabricLoader.getInstance().isModLoaded("tectonic") && Files.isRegularFile(config)) {
            try (var reader = Files.newBufferedReader(config)) {
                inputs.put("config:tectonic", JsonParser.parseReader(reader));
            }
        }
        for (String id : new String[]{"minecraft", "tectonic", "lithostitched", "c2me-opts-accel-opencl"}) {
            FabricLoader.getInstance().getModContainer(id).ifPresent(mod ->
                    inputs.put("mod:" + id, new JsonPrimitive(mod.getMetadata().getVersion().getFriendlyString())));
        }
        return Map.copyOf(inputs);
    }

    /** 在服务端线程冻结地形与资源输入，避免遍历群系源内部的实例集合。 */
    public static Map<String, JsonElement> captureProduction(ServerLevel level, ResourceManager resources) throws IOException {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("production inputs freeze on server owner");
        var inputs = new TreeMap<>(capture(level, resources));
        inputs.remove("probeAlgorithm");
        inputs.put("wallAlgorithm", new JsonPrimitive(1));
        inputs.put("rootAlgorithm", new JsonPrimitive(2));
        inputs.put("rootStructureScreen",new JsonPrimitive("pre-recipe-native-references-v1"));
        inputs.put("naturalReplacementPolicy",new JsonPrimitive("explicit-ores-gravel-v1"));
        inputs.put("rootFoundationPolicy",new JsonPrimitive("surface-h-minus-1-2-3-v1"));
        inputs.put("groundEntrancePolicy",new JsonPrimitive("shared-level-floor-exterior-width-headroom-v1"));
        // 群系带的范围决定哪些列写入长城群系，属于生成配方。
        inputs.put("biomePolicy",new JsonPrimitive("route-union-hard-domain-thinY-v1"));
        inputs.put("biomeBandLow",new JsonPrimitive("[8,32)"));
        inputs.put("biomeBandEdge",new JsonPrimitive("[32,64)"));
        inputs.put("biomePaintBand",new JsonPrimitive("[-8,+32)"));
        BuiltInRegistries.BLOCK.getTags().forEach(pair -> {
            var values = new com.google.gson.JsonArray();
            pair.getSecond().stream().map(holder -> BuiltInRegistries.BLOCK.getKey(holder.value()).toString())
                    .sorted().forEach(values::add);
            inputs.put("expanded:block:" + pair.getFirst().location(), values);
        });
        var biomes = level.registryAccess().registryOrThrow(Registries.BIOME);
        biomes.getTags().forEach(pair -> {
            var values = new com.google.gson.JsonArray();
            pair.getSecond().stream().map(holder -> holder.unwrapKey().orElseThrow().location().toString())
                    .sorted().forEach(values::add);
            inputs.put("expanded:biome:" + pair.getFirst().location(), values);
        });
        for (var mod : FabricLoader.getInstance().getAllMods()) {
            var metadata = mod.getMetadata();
            addGenerationMod(inputs, metadata.getId(), metadata.getName(), metadata.getVersion().getFriendlyString());
        }
        return Map.copyOf(inputs);
    }

    /** 只读取数据包叠加后的有效资源。结构的外形还取决于模板内容，单靠池定义无法识别替换。 */
    static void captureServerData(ResourceManager resources, Map<String, JsonElement> inputs) throws IOException {
        for (String prefix : new String[]{"worldgen", "dimension", "dimension_type", "tags/worldgen",
                "tags/block", "plaincraft_great_wall", "lithostitched"}) {
            for (var entry : resources.listResources(prefix, name -> name.getPath().endsWith(".json")).entrySet()) {
                try (var reader = entry.getValue().openAsReader()) {
                    inputs.put("resource:" + entry.getKey(), JsonParser.parseReader(reader));
                }
            }
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        var buffer = new byte[16 * 1024];
        for (var entry : resources.listResources("structure", name -> name.getPath().endsWith(".nbt")).entrySet()) {
            try (var input = entry.getValue().open()) {
                for (int n; (n = input.read(buffer)) != -1;) digest.update(buffer, 0, n);
                inputs.put("structure:" + entry.getKey(), new JsonPrimitive(HexFormat.of().formatHex(digest.digest())));
            }
        }
    }

    private static final Set<String> WORLDGEN_MOD_IDS = Set.of(
            "biomeswevegone", "biomesoplenty", "towns_and_towers", "ctov", "terralith", "tanshugetrees",
            "plaincraft_tanshugetrees_worldgen_fix", "plaincraft-height-6000-patch", "plaincraft_erdtree_sanctuary");

    private static final String[] WORLDGEN_HINTS = {
            "worldgen", "world-gen", "world_gen", "terrain", "biome", "noise", "structure",
            "height", "cave", "river", "tree", "erdtree", "streams"};

    static void addGenerationMod(Map<String, JsonElement> inputs, String id, String name, String version) {
        // 协作模组的发布版本可能只改调度。长城按算法、模板和参数区分，河网由提供方给出水文规则。
        if (id.equals("plaincraft_great_wall") || id.equals("streamsreflowing")
                || id.equals("roadweaver") || id.equals("fabric-api")) return;
        if (affectsWorldgen(id, name)) inputs.put("actual-mod:" + id, new JsonPrimitive(version));
    }

    private static boolean affectsWorldgen(String id, String name) {
        if (WORLDGEN_MOD_IDS.contains(id)) return true;
        String lowerId = id.toLowerCase(java.util.Locale.ROOT);
        String lowerName = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        for (String hint : WORLDGEN_HINTS) {
            if (lowerId.contains(hint) || lowerName.contains(hint)) return true;
        }
        return false;
    }
}
