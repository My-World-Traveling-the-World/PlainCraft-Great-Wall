package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonElement;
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

    private static String modFingerprint(String peerVersion, String terrainVersion) {
        var inputs = new TreeMap<String, JsonElement>();
        for (String id : List.of("roadweaver", "streamsreflowing", "plaincraft_great_wall", "fabric-api", "c2me")) {
            GenerationResourceFingerprint.addGenerationMod(inputs, id, id, peerVersion);
        }
        GenerationResourceFingerprint.addGenerationMod(inputs, "terralith", "Terralith", terrainVersion);
        return WorldRecipeGuard.fingerprint(inputs);
    }
}
