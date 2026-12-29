package local.plaincraft.greatwall.persistence;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.planning.PlanningFixtures;
import local.plaincraft.greatwall.planning.PrefixSummaryIndex;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SegmentCacheTest {
    @TempDir Path directory;

    @Test void structureEvidenceInvalidatesOldDraftsButRetainsIdenticalEvidenceAfterReopen() throws Exception {
        var recipe = PlanningFixtures.recipe(9);
        var path = directory.resolve("cache");
        var cache = new SegmentCacheStore(path, recipe);
        var startup = PlanningFixtures.geometry(recipe, 0, Optional.empty());
        var remote = PlanningFixtures.geometry(recipe, 4, Optional.empty());
        cache.writeGeometry(startup);
        cache.writeGeometry(remote);
        cache.verifyStructureEvidence(4, "a".repeat(64));
        assertTrue(cache.readGeometry(remote.key()).isEmpty(), "旧草稿没有对应实扫身份");
        assertEquals(startup, cache.readGeometry(startup.key()).orElseThrow());
        cache.writeGeometry(remote);
        var reopened = new SegmentCacheStore(path, recipe);
        reopened.verifyStructureEvidence(4, "a".repeat(64));
        assertEquals(remote, reopened.readGeometry(remote.key()).orElseThrow());
        reopened.verifyStructureEvidence(4, "b".repeat(64));
        assertTrue(reopened.readGeometry(remote.key()).isEmpty());
        assertEquals(startup, reopened.readGeometry(startup.key()).orElseThrow());
    }

    @Test void remotePrefixResetPreservesGeometryAndTheStartupBoundaryCheckpoint() throws Exception {
        var recipe = PlanningFixtures.recipe(9);
        var cache = new SegmentCacheStore(directory.resolve("cache"), recipe);
        var prefix = PrefixSummaryIndex.origin();
        for (int segment = 0; segment < 512; segment++) {
            var geometry = PlanningFixtures.geometry(recipe, segment, Optional.empty());
            cache.writeGeometry(geometry);
            prefix = PrefixSummaryIndex.reduce(prefix, geometry);
            if (prefix.beforeSegment() % 256 == 0) cache.writePrefix(prefix, recipe.recipeHash());
        }
        assertTrue(cache.readPrefix(512, recipe.recipeHash()).isPresent());
        cache.invalidate(256, 256, recipe.recipeHash());
        assertTrue(cache.readPrefix(256, recipe.recipeHash()).isPresent());
        assertTrue(cache.readPrefix(512, recipe.recipeHash()).isEmpty());
        assertTrue(cache.readGeometry(PlanningFixtures.geometry(recipe, 511, Optional.empty()).key()).isPresent());
    }

    @Test void crcFailureRecomputesCacheOnly() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var cache = new SegmentCacheStore(directory.resolve("cache"), recipe);
        Path history = directory.resolve("history");
        Files.createDirectories(history); Files.writeString(history.resolve("HEAD"), "permanent");
        var value = PlanningFixtures.geometry(recipe, 0, Optional.empty());
        cache.writeGeometry(value);
        assertEquals(value, cache.readGeometry(value.key()).orElseThrow());
        Path blob;
        try (var files = Files.walk(directory.resolve("cache"))) { blob = files.filter(p -> p.toString().endsWith(".bin")).findFirst().orElseThrow(); }
        byte[] bytes = Files.readAllBytes(blob); bytes[bytes.length - 3] ^= 1; Files.write(blob, bytes);
        assertTrue(cache.readGeometry(value.key()).isEmpty());
        assertEquals(1, cache.corruptCount());
        assertEquals("permanent", Files.readString(history.resolve("HEAD")));
        cache.writeGeometry(value);
        assertEquals(value, cache.readGeometry(value.key()).orElseThrow());
    }

    @Test void matchingPointerAndHeaderStillRequireTheActualGeometryAndPlanHashes() throws Exception {
        var recipe = PlanningFixtures.recipe(13);
        var cache = new SegmentCacheStore(directory, recipe);
        var geometry = PlanningFixtures.geometry(recipe, 0, Optional.empty());
        var empty = new StationTable(List.of(), List.of(), PlanningFixtures.HASH);
        var stations = new StationTable(List.of(), List.of(), CanonicalCodec.hashStations(empty));
        var draft = new SegmentPlan(geometry, PrefixSummaryIndex.origin(), stations, List.of(), PlanningFixtures.HASH);
        var plan = new SegmentPlan(geometry, draft.prefix(), stations, List.of(),
                DeterministicHash.sha256(CanonicalCodec.plan(draft)));
        cache.writeGeometry(geometry);
        cache.writePlan(plan);
        assertThrows(IllegalArgumentException.class, () -> cache.writePlan(draft));
        assertEquals(plan, cache.readPlan(geometry.key()).orElseThrow());

        // 仅替换指针与包头摘要，压缩体和 CRC 均仍有效。
        Path volume = directory.resolve(recipe.recipeHash())
                .resolve(DeterministicHash.sha256(recipe.dimension().getBytes(StandardCharsets.UTF_8))).resolve("volume_0");
        for (String kind : List.of("geometry", "plan")) {
            Path pointer = volume.resolve("segment_0." + kind);
            byte[] envelope = Files.readAllBytes(volume.resolve("segment_0_" + Files.readString(pointer) + ".bin"));
            int hashOffset = rawLengthOffset(recipe) + 2 * Integer.BYTES + Long.BYTES;
            ByteBuffer.wrap(envelope).position(hashOffset).put(HexFormat.of().parseHex(PlanningFixtures.HASH));
            Files.write(volume.resolve("segment_0_" + PlanningFixtures.HASH + ".bin"), envelope);
            Files.writeString(pointer, PlanningFixtures.HASH);
            if (kind.equals("geometry")) assertTrue(cache.readGeometry(geometry.key()).isEmpty());
            else assertTrue(cache.readPlan(geometry.key()).isEmpty());
        }
        assertEquals(2, cache.corruptCount());
        cache.writeGeometry(geometry);
        cache.writePlan(plan);
        var reopened = new SegmentCacheStore(directory, recipe);
        assertEquals(geometry, reopened.readGeometry(geometry.key()).orElseThrow());
        assertEquals(plan, reopened.readPlan(geometry.key()).orElseThrow());
    }

    @Test void overflowingCheckpointLengthFallsBackToRecomputation() throws Exception {
        var recipe = PlanningFixtures.recipe(14);
        var cache = new SegmentCacheStore(directory, recipe);
        cache.writePrefix(new PrefixSummary(256, Long.MAX_VALUE, Optional.empty(), PlanningFixtures.HASH), recipe.recipeHash());
        cache.writePrefix(new PrefixSummary(512, Long.MAX_VALUE, Optional.empty(), PlanningFixtures.HASH), recipe.recipeHash());
        cache.writeGeometry(PlanningFixtures.geometry(recipe, 256, Optional.empty()));
        assertTrue(cache.readPrefix(512, recipe.recipeHash()).isEmpty());
        assertEquals(1, cache.corruptCount());
    }

    @Test void invalidPrefixCannotSkipGap() throws Exception {
        var recipe = PlanningFixtures.recipe(0);
        var cache = new SegmentCacheStore(directory.resolve("cache"), recipe);
        cache.writePrefix(new PrefixSummary(256, 123456, Optional.empty(), PlanningFixtures.HASH), recipe.recipeHash());
        assertTrue(cache.readPrefix(256, recipe.recipeHash()).isEmpty());
        var prefix = PrefixSummaryIndex.origin();
        for (int i = 0; i < 256; i++) {
            var g = PlanningFixtures.geometry(recipe, i, Optional.empty());
            cache.writeGeometry(g); prefix = PrefixSummaryIndex.reduce(prefix, g);
        }
        assertTrue(cache.readPrefix(256, recipe.recipeHash()).isEmpty());
        cache.writePrefix(prefix, recipe.recipeHash());
        assertEquals(prefix, cache.readPrefix(256, recipe.recipeHash()).orElseThrow());
        cache.invalidate(17, 18, recipe.recipeHash());
        assertTrue(cache.readPrefix(256, recipe.recipeHash()).isEmpty());
        assertTrue(cache.readGeometry(PlanningFixtures.geometry(recipe, 16, Optional.empty()).key()).isPresent());
    }

    @Test void malformedLengthsRejected() throws Exception {
        var recipe = PlanningFixtures.recipe(1);
        var cache = new SegmentCacheStore(directory.resolve("cache"), recipe);
        var value = PlanningFixtures.geometry(recipe, 0, Optional.empty());
        cache.writeGeometry(value);
        Path blob;
        try (var files = Files.walk(directory.resolve("cache"))) { blob = files.filter(p -> p.toString().endsWith(".bin")).findFirst().orElseThrow(); }
        byte[] bytes = Files.readAllBytes(blob);
        ByteBuffer.wrap(bytes).putInt(rawLengthOffset(recipe), Integer.MAX_VALUE);
        Files.write(blob, bytes);
        assertTrue(cache.readGeometry(value.key()).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> cache.invalidate(0, 4097, recipe.recipeHash()));
        assertThrows(IllegalArgumentException.class, () -> cache.readGeometry(new SegmentKey(PlanningFixtures.HASH, recipe.dimension(), 0)));
    }

    private static int rawLengthOffset(WorldRecipe recipe) {
        return 4 + 4 + 4 + 8 + 4 + recipe.dimension().getBytes(StandardCharsets.UTF_8).length + 32 + 8;
    }

    @Test void parallelVolumeWritersCannotLoseBlobs() throws Exception {
        var recipe = PlanningFixtures.recipe(1);
        var cache = new SegmentCacheStore(directory.resolve("cache"), recipe);
        var values = new ArrayList<SegmentGeometry>();
        for (int i = 0; i < 32; i++) values.add(PlanningFixtures.geometry(recipe, i, Optional.empty()));
        try (var workers = Executors.newFixedThreadPool(4)) {
            var jobs = new ArrayList<java.util.concurrent.Future<?>>();
            for (var value : values) jobs.add(workers.submit(() -> { cache.writeGeometry(value); return null; }));
            for (var job : jobs) job.get(20, TimeUnit.SECONDS);
        }
        for (var value : values) assertEquals(value, cache.readGeometry(value.key()).orElseThrow());
        try (var files = Files.walk(directory)) { assertFalse(files.anyMatch(p -> p.toString().endsWith(".tmp"))); }
    }

    @Test void aFailedPayloadRenamePreservesThePreviousPointerAndCanBeRetried() throws Exception {
        var recipe = PlanningFixtures.recipe(23);
        var root = directory.resolve("cache");
        var cache = new SegmentCacheStore(root, recipe);
        var original = PlanningFixtures.geometry(recipe, 0, Optional.empty());
        var replacement = PlanningFixtures.geometry(recipe, 0,
                Optional.of(new Terminal(0, 0, TerminalKind.WORLD_LIMIT)));
        cache.writeGeometry(original);
        Path pointer;
        try (var files = Files.walk(root)) {
            pointer = files.filter(path -> path.getFileName().toString().equals("segment_0.geometry"))
                    .findFirst().orElseThrow();
        }
        byte[] previous = Files.readAllBytes(pointer);
        // 用非空目录模拟目标被占用，使真正的原子重命名失败，无需挂钟或平台文件锁。
        Path blockedPayload = pointer.resolveSibling("segment_0_" + replacement.hash() + ".bin");
        Files.createDirectory(blockedPayload);
        Path occupant = blockedPayload.resolve("occupied");
        Files.writeString(occupant, "保留目标");
        assertThrows(java.io.IOException.class, () -> cache.writeGeometry(replacement));
        assertArrayEquals(previous, Files.readAllBytes(pointer));
        assertEquals(original, new SegmentCacheStore(root, recipe).readGeometry(original.key()).orElseThrow());
        assertNoTemporaryFiles(root);
        assertEquals("保留目标", Files.readString(occupant));

        Files.delete(occupant);
        Files.delete(blockedPayload);
        cache.writeGeometry(replacement);
        assertEquals(replacement, new SegmentCacheStore(root, recipe).readGeometry(original.key()).orElseThrow());
        assertNoTemporaryFiles(root);
    }

    @Test void aFailedPointerRenameLeavesNoTemporaryFileAndAReopenCanFinishTheWrite() throws Exception {
        var recipe = PlanningFixtures.recipe(24);
        var root = directory.resolve("cache");
        var cache = new SegmentCacheStore(root, recipe);
        var value = PlanningFixtures.geometry(recipe, 0, Optional.empty());
        cache.writeGeometry(value);
        Path pointer;
        try (var files = Files.walk(root)) {
            pointer = files.filter(path -> path.getFileName().toString().equals("segment_0.geometry"))
                    .findFirst().orElseThrow();
        }
        Files.delete(pointer);
        Files.createDirectory(pointer);
        Path occupant = pointer.resolve("occupied");
        Files.writeString(occupant, "保留目标");
        assertThrows(java.io.IOException.class, () -> cache.writeGeometry(value));
        assertNoTemporaryFiles(root);
        assertEquals("保留目标", Files.readString(occupant));

        Files.delete(occupant);
        Files.delete(pointer);
        var reopened = new SegmentCacheStore(root, recipe);
        assertTrue(reopened.readGeometry(value.key()).isEmpty());
        reopened.writeGeometry(value);
        assertEquals(value, reopened.readGeometry(value.key()).orElseThrow());
        assertNoTemporaryFiles(root);
    }

    private static void assertNoTemporaryFiles(Path root) throws Exception {
        try (var files = Files.walk(root)) {
            assertFalse(files.anyMatch(path -> path.getFileName().toString().endsWith(".tmp")));
        }
    }
}
