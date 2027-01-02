package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import local.plaincraft.greatwall.model.WallTypes.Axis;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 验证根选址缓存拒绝身份不匹配的记录，并在读写失败时保留正常选址路径。 */
class RootSearchCacheTest {
    private static final String TERRAIN = "a".repeat(64);
    private static final String PALETTE = "b".repeat(64);
    private static final String TEMPLATES = "c".repeat(64);
    private static final String PARAMETERS = "0".repeat(64);

    private static RootSearchCache.Identity identity(long seed, int spawnX) {
        return RootSearchCache.identityOf(seed, "minecraft:overworld", new Point3i(spawnX, 116, 866),
                TERRAIN, PALETTE, TEMPLATES, PARAMETERS);
    }

    private static Axis axis() {
        return new Axis(new Point3i(500, 116, 866), 822542724, 690177492);
    }

    @Test
    void roundTripsTheAxisItStored(@TempDir Path world) {
        var identity = identity(17L, 0);
        RootSearchCache.write(world, RootSearchCache.of(identity, axis(), 1, 6, 2));

        var read = RootSearchCache.read(world, identity);
        assertTrue(read.isPresent(), "a written entry must read back");
        assertEquals(TERRAIN, RootSearchCache.terrainHint(world, 17L, identity.dimension()).orElseThrow());
        assertTrue(RootSearchCache.terrainHint(world, 18L, identity.dimension()).isEmpty());
        assertTrue(RootSearchCache.terrainHint(world, 17L, "minecraft:the_nether").isEmpty());
        var restored = RootSearchCache.axisOf(read.get());
        assertEquals(axis(), restored, "the axis must survive exactly; a drift here places the wall elsewhere");
        assertEquals(1, read.get().radiusIndex());
        assertEquals(6, read.get().angleIndex());
        assertEquals(2, read.get().axisIndex());
    }

    @Test
    void anEntryForDifferentTerrainIsRefused(@TempDir Path world) {
        RootSearchCache.write(world, RootSearchCache.of(identity(17L, 0), axis(), 1, 6, 2));

        // 只改变地形摘要，验证缓存身份失效。
        var changedTerrain = RootSearchCache.identityOf(17L, "minecraft:overworld", new Point3i(0, 116, 866),
                "d".repeat(64), PALETTE, TEMPLATES, PARAMETERS);
        assertTrue(RootSearchCache.read(world, changedTerrain).isEmpty(),
                "a changed terrain hash must invalidate the entry");
    }

    @Test
    void everyIdentityFieldIsPartOfTheMatch(@TempDir Path world) {
        var identity = identity(17L, 0);
        RootSearchCache.write(world, RootSearchCache.of(identity, axis(), 1, 6, 2));

        assertTrue(RootSearchCache.read(world, identity(18L, 0)).isEmpty(), "a different seed must not match");
        assertTrue(RootSearchCache.read(world, identity(17L, 32)).isEmpty(), "a different spawn must not match");
        assertTrue(RootSearchCache.read(world, RootSearchCache.identityOf(17L, "minecraft:the_nether",
                new Point3i(0, 116, 866), TERRAIN, PALETTE, TEMPLATES, PARAMETERS)).isEmpty(),
                "a different dimension must not match");
        assertTrue(RootSearchCache.read(world, RootSearchCache.identityOf(17L, "minecraft:overworld",
                new Point3i(0, 116, 866), TERRAIN, PALETTE, "e".repeat(64), PARAMETERS)).isEmpty(),
                "a different palette hash must not match");
        assertTrue(RootSearchCache.read(world, RootSearchCache.identityOf(17L, "minecraft:overworld",
                new Point3i(0, 116, 866), TERRAIN, "f".repeat(64), TEMPLATES, PARAMETERS)).isEmpty(),
                "a different templates hash must not match");
        // 墙长和采样网格改变时，旧选址缓存应失效。
        assertTrue(RootSearchCache.read(world, RootSearchCache.identityOf(17L, "minecraft:overworld",
                new Point3i(0, 116, 866), TERRAIN, PALETTE, TEMPLATES, "1".repeat(64))).isEmpty(),
                "a different parameters hash must not match");
    }

    @Test
    void aMissingFileIsNotAHitAndNotAFailure(@TempDir Path world) {
        assertTrue(RootSearchCache.read(world, identity(17L, 0)).isEmpty());
        assertFalse(Files.exists(RootSearchCache.file(world)));
    }

    @Test
    void malformedFilesAreIgnoredRatherThanThrown(@TempDir Path world) throws Exception {
        Path file = RootSearchCache.file(world);
        Files.createDirectories(file.getParent());
        for (String malformed : new String[] {"", "{", "null", "[]", "{\"version\":1}",
                "{\"version\":99}", "not json at all"}) {
            Files.writeString(file, malformed, StandardCharsets.UTF_8);
            assertTrue(RootSearchCache.read(world, identity(17L, 0)).isEmpty(),
                    "malformed content must read as a miss, not throw: " + malformed);
        }
    }

    @Test
    void anEditedPayloadIsDetectedByTheChecksum(@TempDir Path world) throws Exception {
        var identity = identity(17L, 0);
        RootSearchCache.write(world, RootSearchCache.of(identity, axis(), 1, 6, 2));
        Path file = RootSearchCache.file(world);

        String text = Files.readString(file, StandardCharsets.UTF_8);
        // 修改轴线后保留原校验和，模拟内容损坏。
        String edited = text.replace("\"axisOriginX\": 500", "\"axisOriginX\": 501");
        assertNotEquals(text, edited, "the fixture must actually change the payload");
        Files.writeString(file, edited, StandardCharsets.UTF_8);

        assertTrue(RootSearchCache.read(world, identity).isEmpty(),
                "an edited payload must be rejected rather than silently used");
        assertTrue(RootSearchCache.terrainHint(world, 17L, identity.dimension()).isEmpty());
    }

    @Test
    void anUnwritableLocationDoesNotThrow(@TempDir Path world) throws Exception {
        // 使用普通文件占据缓存目录位置，验证写入失败被组件自行处理。
        Path blocker = world.resolve("greatwall");
        Files.writeString(blocker, "not a directory", StandardCharsets.UTF_8);
        RootSearchCache.write(world, RootSearchCache.of(identity(17L, 0), axis(), 1, 6, 2));
        assertTrue(RootSearchCache.read(world, identity(17L, 0)).isEmpty());
    }

    @Test
    void describeReportsTheCachedAxisWithoutThrowing(@TempDir Path world) {
        assertEquals(1, RootSearchCache.describe(world).size(), "a missing cache still describes something");
        RootSearchCache.write(world, RootSearchCache.of(identity(17L, 0), axis(), 1, 6, 2));
        assertTrue(RootSearchCache.describe(world).getFirst().contains("radiusIndex=1"));
    }
}
