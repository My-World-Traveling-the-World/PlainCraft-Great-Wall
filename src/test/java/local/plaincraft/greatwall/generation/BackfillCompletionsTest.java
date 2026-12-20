package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BackfillCompletionsTest {
    @Test
    void positionAloneDoesNotProveTheCurrentPlanCompleted() {
        var key = new ChunkKey("minecraft:overworld", 1, 2);
        var completed = new BackfillCompletions();
        assertFalse(completed.matches(key, "old"));
        completed.record(key, "old");
        assertTrue(completed.matches(key, "old"));
        assertFalse(completed.matches(key, "new"));
        assertTrue(completed.forget(key));
        assertFalse(completed.matches(key, "old"));
        completed.record(key, "new");
        assertTrue(completed.matches(key, "new"));
    }

    @Test
    void loadHintQueuesForVerificationRatherThanRecordingCompletion() throws Exception {
        var source = Files.readString(Path.of("src/main/java/local/plaincraft/greatwall/generation/WallBodyBackfill.java"));
        var onLoad = method(source, "public static void onChunkLoaded(");
        // Test 不启动 LevelChunk；对真实事件入口钉住不得直接结案，哈希匹配行为由组件验证。
        assertFalse(onLoad.contains("state.completed.record("));
        assertTrue(onLoad.contains("state.doneHint.remove(key) || plan != null) state.pending.add(key)"));
        var enqueue = method(source, "public static void enqueueCompiled(");
        assertTrue(enqueue.contains("state.completed.matches(key, entry.getValue())"));
        assertTrue(enqueue.contains("getChunkNow(key.x(), key.z()) == null"));
    }

    @Test
    void lateReadChecksOriginalWorldAndStoreBeforeEnteringQueue() throws Exception {
        var source = Files.readString(Path.of("src/main/java/local/plaincraft/greatwall/generation/WallBodyBackfill.java"));
        var read = method(source, "private static void requestPlanRead(");
        assertTrue(read.contains("STATES.get(level) == state && planStore == store"));
        assertTrue(read.contains("WallWorldgenPlanCache.isReadSessionCurrent(level, session)"));
        assertTrue(read.contains("session.finishRead(key, ticket, current ? loaded : null)"));
        assertFalse(read.contains("state(level)"));
    }

    @Test
    void completionHintsUseBatchedWritesAndFlushBeforeReset(@TempDir Path root) throws Exception {
        var hints = new BackfillHints();
        hints.open(root);
        Path file = root.resolve("backfilled.txt");
        for (int x = 0; x < 63; x++) hints.record(key(x));
        hints.record(key(0));
        assertFalse(Files.exists(file));
        hints.record(key(63));
        assertEquals(64, Files.readAllLines(file).size());
        hints.record(key(64));
        hints.close();
        assertEquals(65, Files.readAllLines(file).size());
        assertFalse(hints.contains(key(64)));
    }

    @Test
    void requeueBeforeFirstBatchCannotRestoreStaleHintsAtClose(@TempDir Path root) throws Exception {
        var hints = new BackfillHints();
        hints.open(root);
        hints.record(key(-3));
        hints.record(key(5));
        hints.forget(List.of(key(-3)));
        assertFalse(Files.exists(root.resolve("backfilled.txt")), "只撤销待写项无需重写文件");
        hints.close();
        assertEquals(List.of("5_-2"), Files.readAllLines(root.resolve("backfilled.txt")));
    }

    @Test
    void mixedRequeuePersistsRemainingHintsOnceAndAcceptsNewCompletions(@TempDir Path root) throws Exception {
        var file = root.resolve("backfilled.txt");
        Files.write(file, List.of("-4_-2", "9_-2"));
        var hints = new BackfillHints();
        hints.open(root);
        hints.record(key(7));
        hints.record(key(8));
        hints.forget(List.of(key(-4), key(7)));
        assertEquals(Set.of("8_-2", "9_-2"), new HashSet<>(Files.readAllLines(file)));
        hints.record(key(-4));
        hints.open(root);
        var seeded = new HashSet<ChunkKey>();
        hints.seed("minecraft:overworld", seeded);
        assertEquals(Set.of(key(-4), key(8), key(9)), seeded);
        assertEquals(3, Files.readAllLines(file).size());
    }

    @Test
    void failedFlushCannotLeakHintsToAnotherSave(@TempDir Path root) throws Exception {
        var hints = new BackfillHints();
        Path first = Files.createDirectory(root.resolve("first"));
        hints.open(first);
        hints.record(key(1));
        Files.createDirectory(first.resolve("backfilled.txt"));
        Path second = Files.createDirectory(root.resolve("second"));
        hints.open(second);
        assertFalse(hints.contains(key(1)));
        hints.record(key(2));
        hints.close();
        assertEquals(List.of("2_-2"), Files.readAllLines(second.resolve("backfilled.txt")));
    }

    @Test
    void failedReadPreservesTheOriginalEvidence(@TempDir Path root) throws Exception {
        var file = root.resolve("backfilled.txt");
        byte[] truncated = { '3', '_', '4', '\n', (byte) 0xe4 };
        Files.write(file, truncated);
        var hints = new BackfillHints();
        hints.open(root);
        assertTrue(hints.readFailed());
        hints.record(key(5));
        hints.forget(List.of(key(5)));
        hints.close();
        assertArrayEquals(truncated, Files.readAllBytes(file));
    }

    private static ChunkKey key(int x) {
        return new ChunkKey("minecraft:overworld", x, -2);
    }

    private static String method(String source, String signature) {
        int start = source.indexOf(signature);
        assertTrue(start >= 0, signature);
        int end = source.indexOf("\n    }", start);
        assertTrue(end > start, signature);
        return source.substring(start, end);
    }
}
