package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BackfillCompletionsTest {
    @Test void corruptHintsRebuildOnlyAfterTheAuthoritativeInventoryAndDoNotProveCompletion(@TempDir Path root)
            throws Exception {
        byte[] corrupt = {(byte) 0xc3, (byte) 0x28};
        var file = root.resolve("backfilled.txt");
        Files.write(file, corrupt);
        var hints = new BackfillHints();
        hints.open(root);
        assertTrue(hints.readFailed());
        assertFalse(hints.rebuildAfterInventory(List.of()));
        assertArrayEquals(corrupt, Files.readAllBytes(file));
        assertTrue(hints.rebuildAfterInventory(List.of(key(3), key(4))));
        assertFalse(hints.readFailed());
        assertFalse(hints.contains(key(3)));
        assertEquals(0, Files.size(file));
        try (var files = Files.list(root)) {
            var archived = files.filter(p -> p.getFileName().toString().startsWith("backfilled-corrupt-")).toList();
            assertEquals(1, archived.size());
            assertArrayEquals(corrupt, Files.readAllBytes(archived.getFirst()));
        }
        hints.record(key(3));
        hints.close();
        hints.open(root);
        assertTrue(hints.contains(key(3)));
        assertFalse(hints.contains(key(4)));
        hints.close();
    }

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
        int marker = onLoad.indexOf("PublishedPlanPainter.preserveCompleted(");
        assertTrue(marker >= 0 && onLoad.indexOf("state.work.finish(") > marker);
        assertTrue(onLoad.contains("preserveCompleted(level, FORCE_REPAIR.contains(key), marker, plan)"));
        assertTrue(onLoad.contains("state.work.retry(key)"));
        var enqueue = method(source, "public static void enqueueCompiled(");
        assertTrue(enqueue.contains("state.work.published(entry.getKey(), entry.getValue())"));
        assertFalse(enqueue.contains("getChunkSource()"));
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
    void queuedCompletionsStayVisibleAndCoalesceBeforeBackgroundIo(@TempDir Path root) throws Exception {
        var queue = new ArrayDeque<Runnable>();
        var hints = new BackfillHints(queue::add);
        hints.open(root);
        Path file = root.resolve("backfilled.txt");
        for (int x = 0; x < 128; x++) hints.record(key(x));
        assertTrue(hints.contains(key(127)));
        assertEquals(1, queue.size(), "同一存档最多保留一个写入任务");
        assertFalse(Files.exists(file), "施工完成回调只更新内存并交给后台");
        hints.forget(List.of(key(0)));
        assertFalse(hints.contains(key(0)));
        assertEquals(1, queue.size());
        queue.remove().run();
        assertEquals(127, Files.readAllLines(file).size());
        assertFalse(Files.readAllLines(file).contains("0_-2"));
        hints.close();
        assertTrue(queue.isEmpty());
    }

    @Test
    void persistedRevocationAndNewCompletionsShareTheNextBackgroundRewrite(@TempDir Path root) throws Exception {
        var queue = new ArrayDeque<Runnable>();
        var hints = new BackfillHints(queue::add);
        hints.open(root);
        Path file = root.resolve("backfilled.txt");
        for (int x = 0; x < 64; x++) hints.record(key(x));
        queue.remove().run();
        hints.forget(List.of(key(0)));
        hints.record(key(64));
        assertFalse(hints.contains(key(0)));
        assertTrue(hints.contains(key(64)));
        assertEquals(64, Files.readAllLines(file).size(), "实际重写等待后台任务领取");
        assertTrue(Files.readAllLines(file).contains("0_-2"));
        assertEquals(1, queue.size());
        queue.remove().run();
        var lines = Files.readAllLines(file);
        assertEquals(64, lines.size());
        assertFalse(lines.contains("0_-2"));
        assertTrue(lines.contains("64_-2"));
        hints.close();
    }

    @Test
    void failedBackgroundAppendRetriesTheWholeCurrentSnapshot(@TempDir Path root) throws Exception {
        var queue = new ArrayDeque<Runnable>();
        var hints = new BackfillHints(queue::add);
        hints.open(root);
        Path file = Files.createDirectory(root.resolve("backfilled.txt"));
        for (int x = 0; x < 64; x++) hints.record(key(x));
        queue.remove().run();
        assertTrue(hints.contains(key(63)));
        Files.delete(file);
        Files.write(file, List.of("0_-2"));
        hints.forget(List.of(key(0)));
        hints.record(key(64));
        assertEquals(1, queue.size());
        queue.remove().run();
        var lines = Files.readAllLines(file);
        assertEquals(64, lines.size(), "失败后的完整重写不能重复追加已经写出的行");
        assertEquals(64, new HashSet<>(lines).size());
        assertFalse(lines.contains("0_-2"));
        assertTrue(lines.contains("64_-2"));
        hints.close();
    }

    @Test
    void rejectedBackgroundSubmissionCanRetryAndCloseFlushesItsTail(@TempDir Path root) throws Exception {
        var attempts = new AtomicInteger();
        var queue = new ArrayDeque<Runnable>();
        var hints = new BackfillHints(task -> {
            if (attempts.getAndIncrement() == 0) throw new RejectedExecutionException("模拟后台队列拒绝");
            queue.add(task);
        });
        hints.open(root);
        for (int x = 0; x < 64; x++) hints.record(key(x));
        assertFalse(Files.exists(root.resolve("backfilled.txt")));
        assertTrue(hints.contains(key(63)));
        hints.record(key(63));
        assertEquals(1, queue.size(), "失败后的重复完工通知也能重新派发");
        queue.remove().run();
        hints.close();
        assertEquals(64, Files.readAllLines(root.resolve("backfilled.txt")).size());

        var closingRoot = Files.createDirectory(root.resolve("closing"));
        var stopped = new BackfillHints(task -> {
            throw new RejectedExecutionException("模拟停服时后台执行器已经关闭");
        });
        stopped.open(closingRoot);
        stopped.record(key(9));
        stopped.close();
        assertEquals(List.of("9_-2"), Files.readAllLines(closingRoot.resolve("backfilled.txt")));
    }

    @Test
    void closingWaitsForOutstandingIoAndNewSaveCannotReceiveOldHints(@TempDir Path root) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closing = new CountDownLatch(1);
        try (var io = Executors.newSingleThreadExecutor();
                var closer = Executors.newSingleThreadExecutor();
                var opener = Executors.newSingleThreadExecutor()) {
            var hints = new BackfillHints(task -> io.execute(() -> {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("后台夹具尚未放行");
                } catch (InterruptedException failure) {
                    throw new AssertionError(failure);
                }
                task.run();
            }));
            var first = Files.createDirectory(root.resolve("first"));
            hints.open(first);
            for (int x = 0; x < 64; x++) hints.record(key(x));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            hints.record(key(64));
            hints.forget(List.of(key(0)));
            assertFalse(hints.contains(key(0)));
            assertTrue(hints.contains(key(64)));
            var closed = closer.submit(() -> {
                closing.countDown();
                hints.close();
            });
            var second = Files.createDirectory(root.resolve("second"));
            var opened = opener.submit(() -> hints.open(second));
            try {
                assertTrue(closing.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> closed.get(100, TimeUnit.MILLISECONDS),
                        "停止阶段必须等已经派发的写入结案");
                assertThrows(TimeoutException.class, () -> opened.get(100, TimeUnit.MILLISECONDS),
                        "新存档不能在旧存档收尾写盘前读取提示");
            } finally {
                release.countDown();
            }
            closed.get(5, TimeUnit.SECONDS);
            opened.get(5, TimeUnit.SECONDS);
            var firstLines = Files.readAllLines(first.resolve("backfilled.txt"));
            assertEquals(64, firstLines.size());
            assertFalse(firstLines.contains("0_-2"));
            assertTrue(firstLines.contains("64_-2"));

            hints.record(key(-3));
            hints.close();
            assertEquals(List.of("-3_-2"), Files.readAllLines(second.resolve("backfilled.txt")));
            assertEquals(firstLines, Files.readAllLines(first.resolve("backfilled.txt")));
        }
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
