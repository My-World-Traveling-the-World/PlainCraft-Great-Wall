package local.plaincraft.greatwall.persistence;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.InflaterInputStream;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.diagnostics.CodecIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 正式记录必须完整往返，修订只允许替换本次明确读取过的版本。 */
class CompressedPlanRevisionTest {
    @TempDir Path root;

    @Test void compressedRecordPreservesEveryFieldAndIndependentCanonicalBytes() throws Exception {
        var plan = StreamingEvidenceBudgetTest.plan(4096);
        var store = ChunkEvidenceStore.production(root);
        store.persistPlan(plan);
        byte[] record = Files.readAllBytes(record());
        byte[] expected = StreamingEvidenceBudgetTest.referencePlan(plan);
        assertEquals(2, ByteBuffer.wrap(record).getInt(4));
        assertTrue(record.length < expected.length / 4, "完整字段的重复数据应实际压缩");
        try (var in = new InflaterInputStream(new ByteArrayInputStream(record, 52, record.length - 52))) {
            assertArrayEquals(expected, in.readAllBytes());
        }
        var reopened = ChunkEvidenceStore.production(root).readPlan(plan.owner()).orElseThrow();
        assertEquals(plan, reopened);
        assertFalse(reopened.blockEntities().isEmpty());
        assertFalse(reopened.fluidTicks().isEmpty());
        assertFalse(reopened.postprocess().isEmpty());
        assertFalse(reopened.metadata().spawnSlots().isEmpty());
        assertFalse(reopened.metadata().realizedStates().isEmpty());
    }

    @Test void corruptionTruncationAndTrailingBytesAreRejected() throws Exception {
        var plan = StreamingEvidenceBudgetTest.plan(128);
        var store = ChunkEvidenceStore.production(root);
        store.persistPlan(plan);
        Path path = record();
        byte[] valid = Files.readAllBytes(path);
        var flipped = valid.clone();
        flipped[flipped.length - 4] ^= 0x40;
        for (byte[] bad : List.of(flipped, Arrays.copyOf(valid, valid.length - 1),
                Arrays.copyOf(valid, valid.length + 1))) {
            Files.write(path, bad);
            assertThrows(IOException.class, () -> store.readPlan(plan.owner()));
            assertThrows(IOException.class, () -> store.persistPlan(plan));
        }
        Files.write(path, valid);
        assertEquals(plan, store.readPlan(plan.owner()).orElseThrow());
    }

    @Test void onlyOneConcurrentRevisionCanReplaceTheObservedPlan() throws Exception {
        var original = StreamingEvidenceBudgetTest.plan(1);
        var first = StreamingEvidenceBudgetTest.plan(2);
        var second = StreamingEvidenceBudgetTest.plan(3);
        var store = ChunkEvidenceStore.production(root);
        store.persistPlan(original);
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var futures = workers.invokeAll(List.<Callable<Boolean>>of(
                    () -> { start.countDown(); start.await(); return revise(store, first, original.hash()); },
                    () -> { start.await(); return revise(store, second, original.hash()); }));
            assertEquals(1, futures.stream().filter(f -> {
                try { return f.get(); } catch (Exception failure) { throw new AssertionError(failure); }
            }).count());
        }
        var accepted = store.readPlan(original.owner()).orElseThrow();
        assertTrue(accepted.equals(first) || accepted.equals(second));
        store.revisePlan(accepted, original.hash());
        assertThrows(IOException.class, () -> store.persistPlan(original));
        assertEquals(accepted, ChunkEvidenceStore.production(root).readPlan(original.owner()).orElseThrow());
    }

    @Test void failedReplacementLeavesThePreviousRecordAndRemovesItsTemporaryFile() throws Exception {
        var original = StreamingEvidenceBudgetTest.plan(1);
        var store = ChunkEvidenceStore.production(root);
        store.persistPlan(original);
        Path path = record();
        byte[] before = Files.readAllBytes(path);
        assertThrows(IOException.class, () -> AuthoritativeRecords.persist(path, 0x50475031,
                CanonicalCodec.WRITE_PLAN_LIMIT, true, out -> {
                    out.write(4);
                    throw new IOException("模拟编码中断");
                }, CodecIO.sha256(new byte[] {4}), original.hash()));
        assertArrayEquals(before, Files.readAllBytes(path));
        assertEquals(original, store.readPlan(original.owner()).orElseThrow());
        try (var files = Files.walk(root)) {
            assertFalse(files.anyMatch(p -> p.toString().endsWith(".tmp")));
        }
    }

    private Path record() throws IOException {
        try (var files = Files.walk(root)) {
            return files.filter(p -> p.getFileName().toString().equals("build-proof.bin")).findFirst().orElseThrow();
        }
    }

    private static boolean revise(ChunkEvidenceStore store,
            local.plaincraft.greatwall.model.WallTypes.ChunkWritePlan plan, String old) throws IOException {
        try { store.revisePlan(plan, old); return true; }
        catch (IOException stale) {
            assertTrue(stale.getMessage().contains("revision"));
            return false;
        }
    }
}
