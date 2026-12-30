package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.model.WallTypes.ChunkWritePlan;
import org.junit.jupiter.api.Test;

class LoadedWallRepairsTest {
    private final Set<ChunkKey> loaded = new HashSet<>();
    private final LoadedWallRepairs work = new LoadedWallRepairs(loaded::contains);
    private final ChunkKey key = new ChunkKey("minecraft:overworld", -3, 7);

    @Test void emptyFringeNeverConsumesTheOnlyCursorOrErasesANewerPublication() {
        var hash = "a".repeat(64);
        var empty = new ChunkWritePlan(key, hash, hash, List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), hash);
        assertFalse(PublishedPlanPainter.missedFeature(empty, null));
        loaded.add(key);
        assertTrue(work.published(key, empty.hash()));
        assertTrue(work.dismissEmpty(empty, () -> true));
        assertTrue(work.owners.contains(key));
        assertFalse(work.completed.contains(key));
        assertFalse(work.beginRound());

        assertTrue(work.published(key, "updated"));
        assertFalse(work.dismissEmpty(empty, () -> false));
        assertTrue(work.beginRound());
        assertEquals(Set.of(key), work.pending);
    }

    @Test void onlyBlockedRoundsWaitAndNewArrivalsWakeTheQueueImmediately() {
        loaded.add(key);
        work.published(key, "v1");
        assertTrue(work.beginRound());
        for (int tick = 1; tick < 10; tick++) assertFalse(work.beginRound());
        assertTrue(work.beginRound(), "缺计划时仍有低频重查");
        var next = new ChunkKey(key.dimension(), key.x(), key.z() + 1);
        loaded.add(next);
        work.published(next, "v1");
        assertTrue(work.beginRound());
        assertTrue(work.finish(next, "v1", () -> true));
        assertTrue(work.beginRound(), "上一块结案后立刻处理剩余待办");
        assertFalse(work.beginRound());
        assertFalse(work.retry(key), "相同坐标重复加载只保留一份待办");
        assertTrue(work.beginRound());
    }

    @Test void publishedCorridorOnlyQueuesAlreadyLoadedOwners() {
        loaded.add(key);
        for (int i = -1000; i < 1316; i++) work.published(new ChunkKey(key.dimension(), i, 7), "v1");
        assertEquals(2316, work.owners.size());
        assertEquals(Set.of(key), work.pending);
        assertTrue(work.finish(key, "v1", () -> true));
        assertFalse(work.published(key, "v1"));
        assertTrue(work.pending.isEmpty());
    }

    @Test void missingOrInterruptedChunkCanResumeWithoutScanningRemoteOwners() {
        assertFalse(work.published(key, "v1"));
        loaded.add(key);
        assertTrue(work.retry(key));
        loaded.remove(key);
        work.unload(key);
        assertTrue(work.pending.isEmpty());
        assertFalse(work.published(key, "v1"), "卸载后异步计划才到达");
        assertFalse(work.completed.contains(key));
        loaded.add(key);
        assertTrue(work.retry(key));
        assertTrue(work.finish(key, "v1", () -> true));
        assertTrue(work.completed.matches(key, "v1"));
    }

    @Test void generationBeforeFullSettlesAndOldReceiptCannotHideRevision() {
        assertTrue(work.finish(key, "v1", () -> true));
        loaded.add(key);
        assertFalse(work.published(key, "v1"));
        assertTrue(work.published(key, "v2"));
        assertFalse(work.finish(key, "v1", () -> false));
        assertEquals(Set.of(key), work.pending);
        assertTrue(work.finish(key, "v2", () -> true));
        assertTrue(work.pending.isEmpty());
        assertTrue(work.retry(key), "重新加载时缺少完成章，必须重新检查");
    }

    @Test void oldFailuresCannotExhaustTheReplacementPlansRetries() {
        loaded.add(key);
        work.published(key, "v1");
        assertFalse(work.recordFailure(key, "v1", () -> true));
        assertFalse(work.recordFailure(key, "v1", () -> true));
        work.published(key, "v2");
        assertFalse(work.recordFailure(key, "v1", () -> false), "旧版最后一次失败晚于新计划发布");
        assertEquals(Set.of(key), work.pending);
        assertFalse(work.recordFailure(key, "v2", () -> true));
        work.published(key, "v2");
        assertFalse(work.recordFailure(key, "v2", () -> true));
        assertEquals(Set.of(key), work.pending);
        assertTrue(work.recordFailure(key, "v2", () -> true), "同版重复发布不重置重试次数");
        assertTrue(work.pending.isEmpty());
        assertFalse(work.completed.contains(key));
    }

    @Test void unloadAndCompletionClearPartialFailureCounts() {
        loaded.add(key);
        work.published(key, "v1");
        assertFalse(work.recordFailure(key, "v1", () -> true));
        assertFalse(work.recordFailure(key, "v1", () -> true));
        work.unload(key);
        assertTrue(work.retry(key));
        assertFalse(work.recordFailure(key, "v1", () -> true));
        assertFalse(work.recordFailure(key, "v1", () -> true));
        assertTrue(work.finish(key, "v1", () -> true));
        assertTrue(work.retry(key));
        assertFalse(work.recordFailure(key, "v1", () -> true));
        assertEquals(Set.of(key), work.pending);
    }
}
