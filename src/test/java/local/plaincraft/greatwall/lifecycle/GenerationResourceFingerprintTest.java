package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.PathPackResources;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GenerationResourceFingerprintTest {
    @Test void onlyEffectiveStructureNbtChangesTheResourceFingerprint(@TempDir Path packs) throws IOException {
        var base = packs.resolve("base");
        var override = packs.resolve("override");
        writeStructure(base, 1);
        writeStructure(override, 2);
        var before = fingerprint(base, override);
        writeStructure(base, 3);
        assertEquals(before, fingerprint(base, override));
        writeStructure(override, 4);
        assertNotEquals(before, fingerprint(base, override));
    }

    private static void writeStructure(Path pack, int height) throws IOException {
        var folder = Files.createDirectories(pack.resolve("data/fixture/structure/village"));
        var tag = new CompoundTag();
        tag.putIntArray("size", new int[]{8, height, 8});
        NbtIo.writeCompressed(tag, folder.resolve("house.nbt"));
    }

    private static String fingerprint(Path base, Path override) throws IOException {
        var inputs = new TreeMap<String, JsonElement>();
        try (var resources = new MultiPackResourceManager(PackType.SERVER_DATA,
                List.of(pack(base), pack(override)))) {
            GenerationResourceFingerprint.captureServerData(resources, inputs);
        }
        assertEquals(1, inputs.size());
        return WorldRecipeGuard.fingerprint(inputs);
    }

    private static PathPackResources pack(Path root) {
        var name = root.getFileName().toString();
        var location = new PackLocationInfo(name, Component.literal(name), PackSource.WORLD, Optional.empty());
        return new PathPackResources(location, root);
    }

    @Test void onlyTerrainModReleaseChangesTheVersionInputs() {
        var before = modFingerprint("1", "1");
        assertEquals(before, modFingerprint("2", "1"));
        assertNotEquals(before, modFingerprint("1", "2"));
    }

    @Test void clientMenuReleaseIsNotTerrainButOldWorldsKeepTheirExactDigest() {
        String menu = "plaincraft-worldgen-config-menu";
        var current = production("0.7.25", "0.1.3-local");
        var actual = WorldRecipeGuard.fingerprint(current);
        GenerationResourceFingerprint.addGenerationMod(current, menu, "Worldgen Config Menu", "0.4.0-local");
        assertFalse(current.containsKey("actual-mod:" + menu));
        assertEquals(actual, GenerationResourceFingerprint.terrainHash(current, null));
        for (var legacy : List.of(production("0.7.24", "0.1.2-local"), production("0.7.25", "0.1.3-local"))) {
            for (int patch = 4; patch <= 8; patch++) {
                legacy.put("actual-mod:" + menu, new JsonPrimitive("0.3." + patch + "-local"));
                String saved = WorldRecipeGuard.fingerprint(legacy);
                assertNotEquals(actual, saved);
                assertEquals(saved, GenerationResourceFingerprint.terrainHash(current, saved));
            }
            legacy.put("actual-mod:" + menu, new JsonPrimitive("0.3.9-local"));
            assertEquals(actual, GenerationResourceFingerprint.terrainHash(current, WorldRecipeGuard.fingerprint(legacy)));
        }
        assertEquals(actual, WorldRecipeGuard.fingerprint(current));
    }

    @Test void menuUpgradeCannotMaskChangesToAnyOtherFrozenInput() {
        var legacy = production("0.7.24", "0.1.2-local");
        legacy.put("actual-mod:plaincraft-worldgen-config-menu", new JsonPrimitive("0.3.6-local"));
        String saved = WorldRecipeGuard.fingerprint(legacy);
        var current = production("0.7.25", "0.1.3-local");
        for (String key : current.keySet()) {
            var changed = new TreeMap<>(current);
            changed.put(key, new JsonPrimitive("changed"));
            assertEquals(WorldRecipeGuard.fingerprint(changed), GenerationResourceFingerprint.terrainHash(changed, saved), key);
            changed.remove(key);
            assertEquals(WorldRecipeGuard.fingerprint(changed), GenerationResourceFingerprint.terrainHash(changed, saved), key);
        }
    }

    @Test void formerMenuOnlyWorldKeepsIdentityWithoutEitherPerformanceMod() {
        var current = new TreeMap<String, JsonElement>();
        current.put("seed", new JsonPrimitive(17));
        var legacy = new TreeMap<>(current);
        legacy.put("actual-mod:plaincraft-worldgen-config-menu", new JsonPrimitive("0.3.8-local"));
        String saved = WorldRecipeGuard.fingerprint(legacy);
        assertEquals(saved, GenerationResourceFingerprint.terrainHash(current, saved));
        String actual = WorldRecipeGuard.fingerprint(current);
        assertEquals(actual, GenerationResourceFingerprint.terrainHash(current, actual));
    }

    @Test void bothPublishedPairsRetainTheirOriginalTerrainIdentityOnReopenAndReload() {
        var prior = production("0.7.24", "0.1.2-local");
        var next = production("0.7.25", "0.1.3-local");
        String first = WorldRecipeGuard.fingerprint(prior);
        String second = WorldRecipeGuard.fingerprint(next);
        assertNotEquals(first, second);
        for (var loaded : List.of(prior, next)) {
            var actual = WorldRecipeGuard.fingerprint(loaded);
            assertEquals(actual, GenerationResourceFingerprint.terrainHash(loaded, null));
            for (String expected : List.of(first, second)) {
                String selected = GenerationResourceFingerprint.terrainHash(loaded, expected);
                assertEquals(expected, selected);
                assertEquals(selected, GenerationResourceFingerprint.terrainHash(loaded, selected));
                assertEquals(actual, WorldRecipeGuard.fingerprint(loaded));
            }
        }
    }

    @Test void compatibilityRequiresTheEntireInputAndTheReviewedPair() {
        String expected = WorldRecipeGuard.fingerprint(production("0.7.24", "0.1.2-local"));
        var current = production("0.7.25", "0.1.3-local");
        for (String key : current.keySet()) {
            var changed = new TreeMap<>(current);
            changed.put(key, new JsonPrimitive("changed"));
            assertNotEquals(expected, GenerationResourceFingerprint.terrainHash(changed, expected), key);
            changed.remove(key);
            assertNotEquals(expected, GenerationResourceFingerprint.terrainHash(changed, expected), key);
        }
        for (var other : List.of(production("0.7.26", "0.1.3-local"), production("0.7.25", "0.1.4-local"),
                production("0.7.24", "0.1.3-local"), production("0.7.25", "0.1.2-local"))) {
            assertNotEquals(expected, GenerationResourceFingerprint.terrainHash(other, expected));
        }
    }

    private static TreeMap<String, JsonElement> production(String erdtree, String trek) {
        var inputs = new TreeMap<String, JsonElement>();
        GenerationResourceFingerprint.addGenerationMod(inputs, "plaincraft_erdtree_sanctuary", "", erdtree);
        GenerationResourceFingerprint.addGenerationMod(inputs, "plaincraft_trek_structure_optimizer", "", trek);
        GenerationResourceFingerprint.addGenerationMod(inputs, "terralith", "", "2.5");
        inputs.put("resource:fixture:worldgen/settings.json",
                JsonParser.parseString("{\"z\":[null,1e-8,2.00,false],\"a\":{\"x\":\"<水>&\\n\\\"\\u2028\"}}"));
        inputs.put("structure:fixture:village", new JsonPrimitive("1".repeat(64)));
        inputs.put("expanded:biome:fixture", JsonParser.parseString("[\"plains\",\"river\"]"));
        inputs.put("seed", new JsonPrimitive(-7247934432407399965L));
        inputs.put("river-water-rules", new JsonPrimitive("water-v1"));
        inputs.put("tree-bounds-sha256", new JsonPrimitive("2".repeat(64)));
        inputs.put("block-classification-sha256", new JsonPrimitive("3".repeat(64)));
        return inputs;
    }

    private static String modFingerprint(String peerVersion, String terrainVersion) {
        var inputs = new TreeMap<String, JsonElement>();
        for (String id : List.of("roadweaver", "streamsreflowing", "plaincraft_great_wall", "fabric-api", "c2me")) {
            GenerationResourceFingerprint.addGenerationMod(inputs, id, id, peerVersion);
        }
        GenerationResourceFingerprint.addGenerationMod(inputs, "terralith", "Terralith", terrainVersion);
        return WorldRecipeGuard.fingerprint(inputs);
    }
}
