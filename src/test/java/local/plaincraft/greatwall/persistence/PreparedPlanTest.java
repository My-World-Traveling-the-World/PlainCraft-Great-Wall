package local.plaincraft.greatwall.persistence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.model.WallTypes.ChunkWritePlan;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PreparedPlanTest {
    @TempDir Path root;

    @Test void restoreSkipsEncodingButRechecksReplacementAndOtherStores() throws Exception {
        var plan = StreamingEvidenceBudgetTest.plan(6);
        var disk = ChunkEvidenceStore.production(root.resolve("original"));
        disk.persistPlan(plan);
        var other = ChunkEvidenceStore.production(root.resolve("other"));
        var reader = ChunkEvidenceStore.production(root.resolve("original"));
        try (var proof = reader.restorePlan(plan.owner(), plan.recipeHash(), plan.hash())) {
            assertNotNull(proof);
            assertFalse(proof.buffered());
            reader.persistPrepared(proof);
            assertEquals(0L, reader.planWriteCosts().get("written"));
            other.persistPrepared(proof);
            assertEquals(plan, other.readPlan(plan.owner()).orElseThrow());
            Files.delete(proof.source().path());
            reader.persistPrepared(proof);
            assertEquals(1L, reader.planWriteCosts().get("written"));
            Files.delete(proof.source().path());
            var replacement = StreamingEvidenceBudgetTest.plan(7);
            disk.persistPlan(replacement);
            assertThrows(IOException.class, () -> reader.persistPrepared(proof));
            assertEquals(replacement, disk.readPlan(plan.owner()).orElseThrow());
        }
    }

    @Test void compressedEvidenceMatchesStreamingByteForByteIncludingEmptyOwners() throws Exception {
        var large = StreamingEvidenceBudgetTest.plan(65000);
        var empty = new ChunkWritePlan(large.owner(), large.recipeHash(), large.inputHash(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), "0".repeat(64));
        for (var plan : List.of(withHash(empty, CanonicalCodec.writePlanHash(empty)), large)) {
            var directory = root.resolve(plan.hash());
            ChunkEvidenceStore.production(directory.resolve("stream")).persistPlan(plan);
            var disk = ChunkEvidenceStore.production(directory.resolve("parallel"));
            try (var batch = new PreparedPlan.Batch(1024 * 1024)) {
                try (var proof = batch.prepare(plan, () -> {})) {
                    assertTrue(proof.buffered());
                    disk.persistPrepared(proof);
                    disk.persistPrepared(proof);
                    assertEquals(plan, disk.readPlan(plan.owner()).orElseThrow());
                    assertArrayEquals(record(directory.resolve("stream")), record(directory.resolve("parallel")));
                }
                assertEquals(0, batch.usedBytes());
            }
        }
    }

    @Test void outOfOrderWorkersFallbackWithoutWaitingOrRefusingThePlan() throws Exception {
        var plan = StreamingEvidenceBudgetTest.plan(1024);
        long onePlan;
        try (var batch = new PreparedPlan.Batch(1024 * 1024); var proof = batch.prepare(plan, () -> {})) {
            onePlan = batch.usedBytes();
        }
        var batch = new PreparedPlan.Batch(onePlan);
        try (batch; var pool = Executors.newFixedThreadPool(2)) {
            var later = pool.submit(() -> batch.prepare(plan, () -> {})).get();
            try (var earlier = pool.submit(() -> batch.prepare(plan, () -> {})).get()) {
                assertFalse(earlier.buffered());
                var disk = ChunkEvidenceStore.production(root);
                disk.persistPrepared(earlier);
                disk.persistPrepared(later);
                assertEquals(plan, disk.readPlan(plan.owner()).orElseThrow());
            }
            assertEquals(onePlan, batch.peakBytes());
            assertEquals(1, batch.streamed());
            assertEquals(1, batch.encoded());
        }
        assertEquals(0, batch.usedBytes(), "中途退出时也应释放未提交结果");
    }

    @Test void interruptionAndHashMismatchReleasePartialOutputAndSameNameCannotOverwrite() throws Exception {
        var plan = StreamingEvidenceBudgetTest.plan(4096);
        var wrong = withHash(plan, "0".repeat(64));
        var calls = new AtomicInteger();
        try (var batch = new PreparedPlan.Batch(1024 * 1024)) {
            assertThrows(CancellationException.class, () -> batch.prepare(plan, () -> {
                if (calls.incrementAndGet() == 3) throw new CancellationException();
            }));
            assertTrue(batch.peakBytes() > 0);
            assertEquals(0, batch.usedBytes());
            assertThrows(IOException.class, () -> batch.prepare(wrong, () -> {}));
            assertEquals(0, batch.usedBytes());
            var disk = ChunkEvidenceStore.production(root);
            disk.persistPlan(plan);
            byte[] original = record(root);
            try (var different = batch.prepare(StreamingEvidenceBudgetTest.plan(2), () -> {})) {
                assertThrows(IOException.class, () -> disk.persistPrepared(different));
            }
            assertArrayEquals(original, record(root));
        }
    }

    private static byte[] record(Path root) throws IOException {
        try (var files = Files.walk(root)) {
            return Files.readAllBytes(files.filter(p -> p.endsWith("build-proof.bin")).findFirst().orElseThrow());
        }
    }

    private static ChunkWritePlan withHash(ChunkWritePlan plan, String hash) {
        return new ChunkWritePlan(plan.owner(), plan.recipeHash(), plan.inputHash(), plan.voxels(), plan.proofs(),
                plan.blockEntities(), plan.postprocess(), plan.fluidTicks(), plan.walkwayFeet(), plan.metadata(), hash);
    }
}
