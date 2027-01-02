package local.plaincraft.greatwall.terrain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.OptionalInt;
import java.util.Map;

import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.Quality;
import local.plaincraft.greatwall.model.WallTypes.SupportLayer;
import local.plaincraft.greatwall.model.WallTypes.BlockSpec;
import local.plaincraft.greatwall.planning.PlanningColumnView;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 验证地形身份不匹配或缓存文件不完整时拒绝复用。 */
class FineSampleCacheTest {

    @Test void boundedReadsValidateChecksumsAtBufferEdges(@TempDir Path dir) throws IOException {
        for (int bodyLength : new int[]{256, 65528, 65529, 65530, 65531, 65532, 65533, 65534,
                65535, 65536, 65537, 131071, 131072, 131073}) {
            Path file = dir.resolve("body-" + bodyLength + ".bin");
            int count = bodyLength > 65537 ? 2000 : 1;
            var entries = new java.util.ArrayList<FineSampleCache.Entry>();
            for (int i = 0; i < count; i++) entries.add(new FineSampleCache.Entry(i, -i, reference(64 + i % 32)));
            assertTrue(FineSampleCache.load(file, "i").tryStore(entries));
            String identity = "i".repeat(Math.toIntExact(1 + bodyLength - (Files.size(file) - Long.BYTES)));
            Files.delete(file);
            assertTrue(FineSampleCache.load(file, identity).tryStore(entries));
            byte[] valid = Files.readAllBytes(file);
            assertEquals(bodyLength, valid.length - Long.BYTES);
            var loaded = FineSampleCache.load(file, identity);
            assertEquals(count, loaded.size(), "正文与尾部跨缓冲边界时也必须完整校验");
            for (var entry : entries) assertEquals(entry.sample(), loaded.get(entry.x(), entry.z()));

            // 将额外字节插入正文并重算 CRC，解析后的正文 EOF 检查仍须拒绝多余内容。
            byte[] extraBody = java.util.Arrays.copyOf(valid, valid.length + 1);
            System.arraycopy(valid, bodyLength, extraBody, bodyLength + 1, Long.BYTES);
            extraBody[bodyLength] = 42;
            rewriteChecksum(extraBody);
            Files.write(file, extraBody);
            assertEquals(0, FineSampleCache.load(file, identity).size());
            for (int missing = 1; missing <= Long.BYTES; missing++) {
                Files.write(file, java.util.Arrays.copyOf(valid, valid.length - missing));
                assertEquals(0, FineSampleCache.load(file, identity).size(), "截断尾部不能发布任何列");
            }
            Files.write(file, valid);
            assertEquals(count, FineSampleCache.load(file, identity).size());
        }
    }

    @Test void validChecksumsCannotBypassCountBoundsOrShortBodies(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("bounded-invalid.bin");
        assertTrue(FineSampleCache.load(file, "identity").tryStore(
                List.of(new FineSampleCache.Entry(4, 4, reference(64)))));
        byte[] valid = Files.readAllBytes(file);
        int biomeCountOffset, countOffset;
        try (var bytes = new java.io.ByteArrayInputStream(valid);
             var data = new java.io.DataInputStream(bytes)) {
            data.readInt();
            data.readInt();
            data.readUTF();
            biomeCountOffset = valid.length - bytes.available();
            int biomes = data.readInt();
            for (int i = 0; i < biomes; i++) data.readUTF();
            countOffset = valid.length - bytes.available();
        }
        for (int[] field : List.of(new int[]{biomeCountOffset, -1}, new int[]{biomeCountOffset, 65537},
                new int[]{countOffset, -1}, new int[]{countOffset, 8000001},
                new int[]{countOffset, 1000})) {
            byte[] invalid = valid.clone();
            java.nio.ByteBuffer.wrap(invalid).putInt(field[0], field[1]);
            rewriteChecksum(invalid);
            Files.write(file, invalid);
            assertEquals(0, FineSampleCache.load(file, "identity").size());
        }
        for (int length = 0; length < Long.BYTES; length++) {
            Files.write(file, java.util.Arrays.copyOf(valid, length));
            assertEquals(0, FineSampleCache.load(file, "identity").size());
        }
        Files.write(file, valid);
        assertEquals(reference(64), FineSampleCache.load(file, "identity").get(4, 4));
    }

    private static void rewriteChecksum(byte[] bytes) {
        var checksum = new java.util.zip.CRC32C();
        checksum.update(bytes, 0, bytes.length - Long.BYTES);
        java.nio.ByteBuffer.wrap(bytes).putLong(bytes.length - Long.BYTES, checksum.getValue());
    }

    @Test void bufferedWritesChecksumOnlyTheBodyAndEmptyStoresKeepTheFile(@TempDir Path dir) throws IOException {
        for (int count : new int[]{0, 1, 2048, 8192}) {
            Path file = dir.resolve("buffered-" + count + ".bin");
            var writer = FineSampleCache.load(file, "identity");
            assertTrue(writer.tryStore(List.of()));
            org.junit.jupiter.api.Assertions.assertFalse(Files.exists(file));
            if (count == 0) continue;
            var entries = new java.util.ArrayList<FineSampleCache.Entry>();
            for (int i = 0; i < count; i++) entries.add(new FineSampleCache.Entry(i, -i, mixedSample(64 + i % 32, i)));
            assertTrue(writer.tryStore(entries));
            byte[] written = Files.readAllBytes(file);
            assertEquals(count > 1, written.length > (1 << 16));
            var checksum = new java.util.zip.CRC32C();
            checksum.update(written, 0, written.length - Long.BYTES);
            assertEquals(checksum.getValue(), java.nio.ByteBuffer.wrap(written).getLong(written.length - Long.BYTES),
                    "尾部必须保存全部正文的 CRC，不能漏掉尚未刷出的正文或计入尾部自身");
            var reloaded = FineSampleCache.load(file, "identity");
            assertEquals(count, reloaded.size());
            assertEquals(entries.getLast().sample(), reloaded.get(count - 1, 1 - count));
            assertTrue(writer.tryStore(List.of()));
            org.junit.jupiter.api.Assertions.assertArrayEquals(written, Files.readAllBytes(file));
        }
    }

    @Test void decodedSupportLayersAreSharedAcrossColumnsAndReads(@TempDir Path dir) {
        var entries = new java.util.ArrayList<FineSampleCache.Entry>();
        var stone = new BlockSpec("minecraft:stone", Map.of());
        var log = new BlockSpec("minecraft:oak_log", Map.of("axis", "x"));
        for (int i = 0; i < 4096; i++) {
            var support = List.of(new SupportLayer(stone, true), new SupportLayer(log, i % 2 == 0),
                    new SupportLayer(stone, false));
            var sample = new ColumnSample(60 + i % 40, OptionalInt.empty(), OptionalInt.of(59 + i % 40),
                    "minecraft:plains", Quality.REFERENCE, false, support);
            entries.add(new FineSampleCache.Entry(i - 2048, -i, sample));
        }
        Path file = dir.resolve("shared-support.bin");
        assertTrue(FineSampleCache.load(file, "identity").tryStore(entries));
        var loaded = FineSampleCache.load(file, "identity");
        var identities = new java.util.IdentityHashMap<SupportLayer, Boolean>();
        for (int pass = 0; pass < 2; pass++) for (var entry : entries) {
            var decoded = loaded.get(entry.x(), entry.z());
            assertEquals(entry.sample(), decoded);
            for (var layer : decoded.foundationSupport()) identities.put(layer, Boolean.TRUE);
            org.junit.jupiter.api.Assertions.assertThrows(UnsupportedOperationException.class,
                    () -> decoded.foundationSupport().clear());
        }
        System.out.println("FINE_SAMPLE_DECODE columns=" + entries.size() + " reads=" + loaded.hits()
                + " supportReferences=" + loaded.hits() * 3 + " distinctSupportLayers=" + identities.size());
        assertEquals(4, identities.size(), "同一不可变状态与承重标志只需解码一次");
        assertEquals(8192, loaded.hits());
        assertEquals(0, loaded.misses());
    }

    @Test void invalidSupportRecordsWithValidChecksumsDiscardTheWholeCache(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("invalid-support.bin");
        var stone = new SupportLayer(new BlockSpec("minecraft:stone", Map.of()), true);
        var sample = new ColumnSample(64, OptionalInt.empty(), OptionalInt.of(63),
                "minecraft:plains", Quality.REFERENCE, false, List.of(stone, stone, stone));
        assertTrue(FineSampleCache.load(file, "identity").tryStore(List.of(new FineSampleCache.Entry(4, 4, sample))));
        byte[] valid = Files.readAllBytes(file);
        int supportOffset;
        try (var data = new RandomAccessFile(file.toFile(), "r")) {
            data.readInt();
            data.readInt();
            data.readUTF();
            int biomes = data.readInt();
            for (int i = 0; i < biomes; i++) data.readUTF();
            assertEquals(1, data.readInt());
            supportOffset = Math.toIntExact(data.getFilePointer() + Long.BYTES + 4L * Integer.BYTES + 2);
        }
        for (int[] record : List.of(new int[]{-2, 0, 0, 7}, new int[]{-1, 0, 0, 7},
                new int[]{1, 0, 0, 7}, new int[]{-1, -1, -1, 1}, new int[]{0, 0, 0, 8})) {
            byte[] invalid = valid.clone();
            var bytes = java.nio.ByteBuffer.wrap(invalid);
            for (int layer = 0; layer < 3; layer++) bytes.putInt(supportOffset + layer * Integer.BYTES, record[layer]);
            bytes.put(supportOffset + 3 * Integer.BYTES, (byte) record[3]);
            var checksum = new java.util.zip.CRC32C();
            checksum.update(invalid, 0, invalid.length - Long.BYTES);
            bytes.putLong(invalid.length - Long.BYTES, checksum.getValue());
            Files.write(file, invalid);
            var rejected = FineSampleCache.load(file, "identity");
            assertEquals(0, rejected.size(), "坏支撑不能发布任何已提前解码的列");
            assertNull(rejected.get(4, 4));
        }
    }

    @Test void incrementalMergesMatchCompleteWritesForMixedKeysAndSupport(@TempDir Path dir) throws IOException {
        var random = new java.util.Random(20261225L);
        var previous = new java.util.TreeMap<Long, FineSampleCache.Entry>();
        var file = dir.resolve("incremental.bin");
        var cache = FineSampleCache.load(file, "identity");
        for (int round = 0; round < 8; round++) {
            var updates = new java.util.ArrayList<FineSampleCache.Entry>();
            updates.add(new FineSampleCache.Entry(Integer.MIN_VALUE, Integer.MIN_VALUE, mixedSample(60 + round, round)));
            updates.add(new FineSampleCache.Entry(Integer.MAX_VALUE, Integer.MAX_VALUE, mixedSample(80 + round, round + 1)));
            for (int i = 0; i < 40; i++) {
                int x = random.nextInt(13) - 6, z = random.nextInt(13) - 6;
                updates.add(new FineSampleCache.Entry(x, z, mixedSample(64 + i, i)));
                updates.add(new FineSampleCache.Entry(x, z, reference(200)));
                updates.add(new FineSampleCache.Entry(x, z, new ColumnSample(300, OptionalInt.empty(),
                        OptionalInt.empty(), "minecraft:plains", Quality.COARSE, false)));
            }
            var expected = new java.util.TreeMap<Long, FineSampleCache.Entry>();
            for (var update : updates) if (update.sample().quality() == Quality.REFERENCE)
                expected.putIfAbsent(FineSampleCache.pack(update.x(), update.z()), update);
            previous.forEach(expected::putIfAbsent);

            // 故意复用最初的空实例，保存必须合并最新磁盘，不能依赖本实例旧列。
            assertTrue(cache.tryStore(updates));
            var complete = dir.resolve("complete-" + round + ".bin");
            assertTrue(FineSampleCache.load(complete, "identity").tryStore(expected.values()));
            org.junit.jupiter.api.Assertions.assertArrayEquals(Files.readAllBytes(complete), Files.readAllBytes(file),
                    "增量与完整写入的字典、列顺序、支撑位和校验和应逐字节相同");
            var reopened = FineSampleCache.load(file, "identity");
            assertEquals(expected.size(), reopened.size());
            for (var entry : expected.values()) assertEquals(entry.sample(), reopened.get(entry.x(), entry.z()));
            previous = expected;
        }
    }

    private static ColumnSample mixedSample(int y, int variant) {
        var log = new SupportLayer(new BlockSpec("minecraft:oak_log",
                Map.of("axis", variant % 2 == 0 ? "x" : "y")), true);
        var air = new SupportLayer(new BlockSpec("minecraft:cave_air", Map.of()), false);
        return new ColumnSample(y, variant % 2 == 0 ? OptionalInt.of(y + 1) : OptionalInt.empty(),
                OptionalInt.of(y), variant % 2 == 0 ? "minecraft:river" : "minecraft:plains",
                Quality.REFERENCE, false, variant % 3 == 0 ? List.of() : List.of(log, air, log));
    }

    @Test void capturedSupportStatesAndGapsSurviveWarmReload(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("support.bin");
        var stone = new SupportLayer(new BlockSpec("minecraft:stone", Map.of()), true);
        var air = new SupportLayer(new BlockSpec("minecraft:cave_air", Map.of()), false);
        var support = List.of(stone, air, stone);
        var thinBed = new ColumnSample(64, OptionalInt.of(65), OptionalInt.of(64),
                "minecraft:river", Quality.REFERENCE, false, support);
        assertTrue(FineSampleCache.load(file, "identity").tryStore(List.of(new FineSampleCache.Entry(7, 8, thinBed))));
        var warm = FineSampleCache.load(file, "identity").get(7, 8);
        assertEquals(thinBed, warm);
        assertEquals(support, warm.foundationSupport());
        org.junit.jupiter.api.Assertions.assertFalse(warm.hasContinuousFoundation());
        // 没有支撑字段的旧缓存整文件作废，不能按高度补成连续石层。
        try (var data = new RandomAccessFile(file.toFile(), "rw")) {
            data.seek(Integer.BYTES);
            data.writeInt(2);
        }
        assertEquals(0, FineSampleCache.load(file, "identity").size());
    }

    @Test void onlyThinUnderwaterColumnsOfLegacyCachesNeedADeeperSample(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("thin-ocean.bin");
        var stone = new SupportLayer(new BlockSpec("minecraft:stone", Map.of()), true);
        var water = new SupportLayer(new BlockSpec("minecraft:water", Map.of()), false);
        var weak = new ColumnSample(13, OptionalInt.of(63), OptionalInt.of(13),
                "minecraft:ocean", Quality.REFERENCE, false, List.of(stone, water, water));
        var sound = new ColumnSample(13, OptionalInt.of(63), OptionalInt.of(13),
                "minecraft:ocean", Quality.REFERENCE, false, List.of(stone, stone, stone));
        FineSampleCache.load(file, "same").store(List.of(new FineSampleCache.Entry(-3031, -7021, weak),
                new FineSampleCache.Entry(-3032, -7021, sound)));
        var legacy = Files.readAllBytes(file);
        for (int format : List.of(3, 4)) {
            java.nio.ByteBuffer.wrap(legacy).putInt(4, format);
            rewriteChecksum(legacy);
            Files.write(file, legacy);
            var previous = FineSampleCache.load(file, "same");
            assertNull(previous.get(-3031, -7021));
            assertEquals(sound, previous.get(-3032, -7021));
        }
        var cache = FineSampleCache.load(file, "same");
        var deep = new ColumnSample(13, OptionalInt.of(63), OptionalInt.of(13),
                "minecraft:ocean", Quality.REFERENCE, false,
                List.of(stone, water, water, water, water, stone, stone, stone));
        cache.store(List.of(new FineSampleCache.Entry(-3031, -7021, deep)));
        FineSampleCache.load(file, "same").store(List.of(new FineSampleCache.Entry(1, 2, reference(64))));
        var reloaded = FineSampleCache.load(file, "same");
        assertEquals(sound, reloaded.get(-3032, -7021));
        assertEquals(deep, reloaded.get(-3031, -7021));
        var view = new PlanningColumnView(-3031, -7021, deep);
        assertEquals(8, view.highestNonPlantFeet());
        assertTrue(SurfaceProbe.supportsFoundation(view, 8));
        for (int y = 8; y <= 11; y++) assertTrue(view.water(y));
        assertTrue(view.solidSupport(12));
        assertTrue(view.water(13));
    }

    @Test void deepCavitiesKeepTheirFullDepthAcrossCacheMerges(@TempDir Path dir) {
        var file = dir.resolve("deep.bin");
        var stone = new SupportLayer(new BlockSpec("minecraft:stone", Map.of()), true);
        var water = new SupportLayer(new BlockSpec("minecraft:water", Map.of()), false);
        var layers = new java.util.ArrayList<SupportLayer>();
        layers.add(stone);
        layers.addAll(java.util.Collections.nCopies(300, water));
        layers.addAll(List.of(stone, stone, stone));
        var sample = new ColumnSample(12, OptionalInt.of(63), OptionalInt.of(12),
                "minecraft:deep_ocean", Quality.REFERENCE, false, layers);
        FineSampleCache.load(file, "deep").store(List.of(new FineSampleCache.Entry(1, 2, sample)));
        FineSampleCache.load(file, "deep").store(List.of(new FineSampleCache.Entry(3, 4, reference(64))));
        var restored = FineSampleCache.load(file, "deep").get(1, 2);
        assertEquals(sample, restored);
        assertEquals(-289, new PlanningColumnView(1, 2, restored).highestNonPlantFeet());
    }

    @Test void validLookingHeightDamageAndTrailingBytesInvalidateTheWholeCache(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("checksummed.bin");
        FineSampleCache.load(file, "identity").store(List.of(new FineSampleCache.Entry(4, 4, reference(64))));
        byte[] valid = Files.readAllBytes(file);
        byte[] damaged = valid.clone();
        damaged[damaged.length - Long.BYTES - 15] ^= 1;
        for (byte[] invalid : List.of(damaged, java.util.Arrays.copyOf(valid, valid.length + 1))) {
            Files.write(file, invalid);
            assertEquals(0, FineSampleCache.load(file, "identity").size());
        }
        Files.write(file, valid);
        assertEquals(reference(64), FineSampleCache.load(file, "identity").get(4, 4));
    }

    @Test void coarseColumnsCannotReplaceReferenceEvidenceAndMinimumPackedKeySurvives(@TempDir Path dir) {
        Path file = dir.resolve("quality.bin");
        var cache = FineSampleCache.load(file, "identity");
        cache.store(List.of(new FineSampleCache.Entry(Integer.MIN_VALUE, 0, reference(64)),
                new FineSampleCache.Entry(1, 0, new ColumnSample(200, OptionalInt.empty(), OptionalInt.empty(),
                        "minecraft:plains", Quality.COARSE, false))));
        var loaded = FineSampleCache.load(file, "identity");
        assertEquals(1, loaded.size());
        assertEquals(reference(64), loaded.get(Integer.MIN_VALUE, 0));
        assertNull(loaded.get(1, 0));
    }

    @Test void simultaneousWritersPublishCompleteRecordsAndLeaveNoTemporaryFiles(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("parallel.bin");
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var jobs = workers.invokeAll(List.<java.util.concurrent.Callable<Boolean>>of(
                    () -> FineSampleCache.load(file, "identity").tryStore(List.of(new FineSampleCache.Entry(4, 4, reference(64)))),
                    () -> FineSampleCache.load(file, "identity").tryStore(List.of(new FineSampleCache.Entry(4, 4, reference(80))))));
            for (var job : jobs) assertTrue(job.get());
        }
        var loaded = FineSampleCache.load(file, "identity");
        assertEquals(1, loaded.size());
        assertTrue(List.of(reference(64), reference(80)).contains(loaded.get(4, 4)));
        try (var files = Files.list(dir)) {
            assertEquals(List.of(file), files.toList());
        }
    }

    @Test void successiveStoresRetainEarlierCommittedColumns(@TempDir Path dir) {
        Path file = dir.resolve("successive.bin");
        var cache = FineSampleCache.load(file, "identity");
        assertTrue(cache.tryStore(List.of(new FineSampleCache.Entry(1, 2, reference(64)))));
        assertTrue(cache.tryStore(List.of(new FineSampleCache.Entry(3, 4, reference(80)))));

        var loaded = FineSampleCache.load(file, "identity");
        assertEquals(2, loaded.size(), "后续增量不能撤回先前已成功提交的列");
        assertEquals(reference(64), loaded.get(1, 2));
        assertEquals(reference(80), loaded.get(3, 4));
    }

    @Test void staleWritersMergeTheLatestCommittedFileAndFreshColumnsWin(@TempDir Path dir) {
        Path file = dir.resolve("stale-writers.bin");
        assertTrue(FineSampleCache.load(file, "identity").tryStore(
                List.of(new FineSampleCache.Entry(1, 2, reference(60)))));
        var first = FineSampleCache.load(file, "identity");
        var second = FineSampleCache.load(file, "identity");
        assertTrue(first.tryStore(List.of(new FineSampleCache.Entry(1, 2, reference(64)),
                new FineSampleCache.Entry(3, 4, reference(70)))));
        assertTrue(second.tryStore(List.of(new FineSampleCache.Entry(3, 4, reference(80)),
                new FineSampleCache.Entry(5, 6, reference(90)))));

        var loaded = FineSampleCache.load(file, "identity");
        assertEquals(3, loaded.size(), "持有旧快照的写者不能覆盖其他写者已提交的新列");
        assertEquals(reference(64), loaded.get(1, 2));
        assertEquals(reference(80), loaded.get(3, 4));
        assertEquals(reference(90), loaded.get(5, 6));
    }

    @Test void mergingACommittedFileNeverImportsAnotherIdentity(@TempDir Path dir) {
        Path file = dir.resolve("worlds.bin");
        var first = FineSampleCache.load(file, "world-a");
        var second = FineSampleCache.load(file, "world-b");
        assertTrue(first.tryStore(List.of(new FineSampleCache.Entry(1, 2, reference(64)))));
        assertTrue(second.tryStore(List.of(new FineSampleCache.Entry(3, 4, reference(80)))));

        var loaded = FineSampleCache.load(file, "world-b");
        assertEquals(1, loaded.size());
        assertNull(loaded.get(1, 2));
        assertEquals(reference(80), loaded.get(3, 4));
        assertEquals(0, FineSampleCache.load(file, "world-a").size());
    }

    @Test void failedAtomicReplacementPreservesTheTargetAndCanRetry(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("blocked.bin");
        var cache = FineSampleCache.load(file, "identity");
        assertTrue(cache.tryStore(List.of(new FineSampleCache.Entry(1, 2, reference(64)))));
        var loaded = FineSampleCache.load(file, "identity");
        Path previous = dir.resolve("previous.bin");
        Files.move(file, previous);
        byte[] original = Files.readAllBytes(previous);
        // 非空目录占用正式目标，让真实原子替换失败，验证不会删除目标或遗留临时文件。
        Files.createDirectory(file);
        Path occupant = file.resolve("occupied");
        Files.writeString(occupant, "keep");
        var fresh = List.of(new FineSampleCache.Entry(3, 4, reference(80)));
        org.junit.jupiter.api.Assertions.assertFalse(loaded.tryStore(fresh));
        assertEquals("keep", Files.readString(occupant));
        org.junit.jupiter.api.Assertions.assertArrayEquals(original, Files.readAllBytes(previous));
        try (var files = Files.list(dir)) {
            org.junit.jupiter.api.Assertions.assertFalse(files.anyMatch(path -> path.toString().endsWith(".tmp")));
        }
        Files.delete(occupant);
        Files.delete(file);
        assertTrue(loaded.tryStore(fresh));
        var retried = FineSampleCache.load(file, "identity");
        assertEquals(reference(64), retried.get(1, 2));
        assertEquals(reference(80), retried.get(3, 4));
    }

    private static ColumnSample reference(int groundTopY) {
        return new ColumnSample(groundTopY, OptionalInt.of(groundTopY + 1), OptionalInt.empty(),
                "minecraft:plains", Quality.REFERENCE, false);
    }

    @Test
    void storedColumnsSurviveAReload(@TempDir Path dir) {
        Path file = dir.resolve("fine-columns.bin");
        var cache = FineSampleCache.load(file, "identity");
        assertEquals(0, cache.size());
        assertTrue(cache.persistent(), "a missing file must still leave the cache writable");

        cache.store(List.of(
                new FineSampleCache.Entry(10, -20, reference(64)),
                new FineSampleCache.Entry(-3, 7, reference(70))));
        assertTrue(Files.isRegularFile(file), "the first run must persist what it sampled");

        var reloaded = FineSampleCache.load(file, "identity");
        assertEquals(2, reloaded.size());
        var column = reloaded.get(10, -20);
        assertNotNull(column);
        assertEquals(64, column.groundTopY());
        assertEquals(OptionalInt.of(65), column.waterTopY());
        assertEquals(OptionalInt.empty(), column.bedTopY());
        assertEquals("minecraft:plains", column.biomeKey());
        assertEquals(Quality.REFERENCE, column.quality());
        assertEquals(1, reloaded.hits());
        assertNull(reloaded.get(10, -19));
        assertEquals(1, reloaded.misses());
    }

    @Test
    void columnsWhoseValueDependsOnTheWalkStartAreNotPersisted(@TempDir Path dir) {
        Path file = dir.resolve("fine-columns.bin");
        var cache = FineSampleCache.load(file, "identity");
        cache.store(List.of(
                new FineSampleCache.Entry(0, 0, new ColumnSample(64, OptionalInt.empty(), OptionalInt.empty(),
                        "minecraft:plains", Quality.CENSORED, false)),
                new FineSampleCache.Entry(1, 0, new ColumnSample(64, OptionalInt.empty(), OptionalInt.empty(),
                        "minecraft:plains", Quality.REFERENCE, true)),
                new FineSampleCache.Entry(2, 0, reference(66))));

        var reloaded = FineSampleCache.load(file, "identity");
        assertEquals(1, reloaded.size(), "only the plain reference column may be reused");
        assertNotNull(reloaded.get(2, 0));
        assertNull(reloaded.get(0, 0));
        assertNull(reloaded.get(1, 0));
    }

    @Test
    void anotherIdentityIsIgnoredRatherThanTrusted(@TempDir Path dir) {
        Path file = dir.resolve("fine-columns.bin");
        FineSampleCache.load(file, "identity-a")
                .store(List.of(new FineSampleCache.Entry(4, 4, reference(64))));

        var other = FineSampleCache.load(file, "identity-b");
        assertEquals(0, other.size());
        assertNull(other.get(4, 4));
        assertTrue(other.persistent());
    }

    @Test
    void aTruncatedFileIsIgnoredRatherThanTrusted(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("fine-columns.bin");
        FineSampleCache.load(file, "identity")
                .store(List.of(new FineSampleCache.Entry(4, 4, reference(64))));
        byte[] bytes = Files.readAllBytes(file);
        Files.write(file, java.util.Arrays.copyOf(bytes, bytes.length - 6));

        var damaged = FineSampleCache.load(file, "identity");
        assertEquals(0, damaged.size());
        assertNull(damaged.get(4, 4));
    }

    @Test
    void aCacheThatIsNotPersistentNeverAnswers() {
        var none = FineSampleCache.none();
        none.store(List.of(new FineSampleCache.Entry(1, 1, reference(64))));
        assertEquals(0, none.size());
        assertNull(none.get(1, 1));
    }

    @Test
    void invalidQualityDiscardsTheCacheAndAllowsFreshSamples(@TempDir Path dir) throws IOException {
        for (int quality : new int[] {-1, Quality.values().length, 127}) {
            Path file = dir.resolve("bad-quality-" + quality + ".bin");
            FineSampleCache.load(file, "identity")
                    .store(List.of(new FineSampleCache.Entry(4, 4, reference(64))));
            try (var data = new RandomAccessFile(file.toFile(), "rw")) {
                data.readInt();
                data.readInt();
                data.readUTF();
                int biomes = data.readInt();
                for (int i = 0; i < biomes; i++) data.readUTF();
                assertEquals(1, data.readInt());
                // 跳过首列的坐标键与三份高度，随后是待验证的质量字节。
                data.seek(data.getFilePointer() + Long.BYTES + 3L * Integer.BYTES);
                data.writeByte(quality);
            }

            var damaged = FineSampleCache.load(file, "identity");
            assertEquals(0, damaged.size(), "非法质量必须在载入时判坏，quality=" + quality);
            assertNull(damaged.get(4, 4));
            assertTrue(damaged.tryStore(List.of(new FineSampleCache.Entry(4, 4, reference(72)))));
            assertEquals(reference(72), FineSampleCache.load(file, "identity").get(4, 4));
        }
    }
}
