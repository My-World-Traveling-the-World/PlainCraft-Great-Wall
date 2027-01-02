package local.plaincraft.greatwall.lifecycle;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonWriter;
import com.mojang.serialization.JsonOps;
import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.DigestOutputStream;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.geometry.DeterministicHash;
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
        return Map.copyOf(captureBase(level, resources));
    }

    private static TreeMap<String, JsonElement> captureBase(ServerLevel level, ResourceManager resources) throws IOException {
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
        return inputs;
    }

    /** 在服务端线程冻结地形与资源输入，避免遍历群系源内部的实例集合。 */
    public static Map<String, JsonElement> captureProduction(ServerLevel level, ResourceManager resources) throws IOException {
        return Map.copyOf(productionInputs(level, resources));
    }

    static TreeMap<String, JsonElement> productionInputs(ServerLevel level, ResourceManager resources) throws IOException {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("production inputs freeze on server owner");
        var inputs = captureBase(level, resources);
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
        return inputs;
    }

    private static final String ERDTREE = "actual-mod:plaincraft_erdtree_sanctuary";
    private static final String TREK = "actual-mod:plaincraft_trek_structure_optimizer";
    private static final String MENU_ID = "plaincraft-worldgen-config-menu";
    private static final String MENU = "actual-mod:" + MENU_ID;
    private static final List<String> LEGACY_MENUS = List.of(
            "0.3.4-local", "0.3.5-local", "0.3.6-local", "0.3.7-local", "0.3.8-local");
    private static final Map<String, JsonElement> PREVIOUS = Map.of(
            ERDTREE, new JsonPrimitive("0.7.24"), TREK, new JsonPrimitive("0.1.2-local"));
    private static final Map<String, JsonElement> OPTIMIZED = Map.of(
            ERDTREE, new JsonPrimitive("0.7.25"), TREK, new JsonPrimitive("0.1.3-local"));

    /** 旧档可能计入客户端菜单版本。只复用与存档完整吻合的身份，采样通道和缓存共用该摘要。 */
    static String terrainHash(TreeMap<String, JsonElement> inputs, String expected) {
        String actual = DeterministicHash.sha256Text(out -> {
            var json = new JsonWriter(out);
            writePrefix(json, inputs);
            json.endObject();
        });
        if (expected == null || actual.equals(expected)) return actual;

        var matched = matchingLegacyVersions(inputs, expected);
        if (matched.isEmpty()) return actual;
        GreatWallMod.LOGGER.info("[GreatWall] WALL_TERRAIN_VERSION_MATCH versions={} terrain={}", matched, expected);
        return expected;
    }

    private static Map<String, JsonElement> matchingLegacyVersions(TreeMap<String, JsonElement> inputs, String expected) {
        var candidates = new ArrayList<Map<String, JsonElement>>();
        var alternate = alternateVersions(inputs);
        if (!alternate.isEmpty()) candidates.add(alternate);
        for (String menu : LEGACY_MENUS) {
            var version = new JsonPrimitive(menu);
            candidates.add(Map.of(MENU, version));
            if (!alternate.isEmpty()) {
                var combined = new TreeMap<>(alternate);
                combined.put(MENU, version);
                candidates.add(combined);
            }
        }
        // 每个历史组合的前缀都含有模组版本，逗号和后续大型资源只需编码一次。
        var prefix = inputs.headMap(TREK, true);
        var remaining = inputs.tailMap(TREK, false);
        var primary = candidates.removeLast();
        var peers = new ArrayList<DigestOutputStream>();
        OutputStream copies = OutputStream.nullOutputStream();
        for (int i = 0; i < candidates.size(); i++) {
            var peer = new DigestOutputStream(copies, DeterministicHash.sha256Digest());
            peer.on(false);
            peers.add(peer);
            copies = peer;
        }
        String primaryHash = DeterministicHash.sha256Text(copies, out -> {
            var json = new JsonWriter(out);
            var primaryFields = new TreeMap<>(prefix);
            primaryFields.putAll(primary);
            writePrefix(json, primaryFields);
            json.flush();
            for (int i = 0; i < candidates.size(); i++) {
                var fields = new TreeMap<>(prefix);
                fields.putAll(candidates.get(i));
                var text = new StringWriter();
                writePrefix(new JsonWriter(text), fields);
                var peer = peers.get(i);
                peer.getMessageDigest().update(text.toString().getBytes(StandardCharsets.UTF_8));
                peer.on(true);
            }
            for (var entry : remaining.entrySet()) {
                writeCanonical(json.name(entry.getKey()), entry.getValue());
            }
            json.endObject();
        });
        if (primaryHash.equals(expected)) return primary;
        for (int i = 0; i < candidates.size(); i++) {
            if (HexFormat.of().formatHex(peers.get(i).getMessageDigest().digest()).equals(expected)) return candidates.get(i);
        }
        return Map.of();
    }

    private static void writePrefix(JsonWriter out, Map<String, JsonElement> fields) throws IOException {
        out.setLenient(true);
        out.beginObject();
        for (var entry : fields.entrySet()) writeCanonical(out.name(entry.getKey()), entry.getValue());
    }

    private static Map<String, JsonElement> alternateVersions(Map<String, JsonElement> inputs) {
        if (inputs.entrySet().containsAll(OPTIMIZED.entrySet())) return PREVIOUS;
        if (inputs.entrySet().containsAll(PREVIOUS.entrySet())) return OPTIMIZED;
        return Map.of();
    }

    /** 与 WorldRecipeGuard 的 JSON 顺序和转义一致，直接输出到摘要，避免复制整套世界生成资源。 */
    private static void writeCanonical(JsonWriter out, JsonElement value) throws IOException {
        if (value.isJsonObject()) {
            out.beginObject();
            var fields = new ArrayList<>(value.getAsJsonObject().entrySet());
            fields.sort(Map.Entry.comparingByKey());
            for (var field : fields) {
                out.name(field.getKey());
                writeCanonical(out, field.getValue());
            }
            out.endObject();
        } else if (value.isJsonArray()) {
            out.beginArray();
            for (var item : value.getAsJsonArray()) writeCanonical(out, item);
            out.endArray();
        } else if (value.isJsonNull()) {
            out.nullValue();
        } else {
            var primitive = value.getAsJsonPrimitive();
            if (primitive.isNumber()) out.value(primitive.getAsNumber());
            else if (primitive.isBoolean()) out.value(primitive.getAsBoolean());
            else out.value(primitive.getAsString());
        }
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
        var digest = DeterministicHash.sha256Digest();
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
                || id.equals("roadweaver") || id.equals("fabric-api") || id.equals(MENU_ID)) return;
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
