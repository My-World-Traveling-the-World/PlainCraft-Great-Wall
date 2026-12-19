package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.generation.CorridorStructureScan.OwnedBox;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.junit.jupiter.api.Test;

class RemoteStructurePreparationTest {
    @Test void startupAndNeighbourRequestsWaitForInstalledEvidenceAndCoalesce() {
        var startup = new CompletableFuture<Void>();
        var calls = new AtomicInteger();
        Map<Long, CompletableFuture<Void>> scans = new ConcurrentHashMap<>();
        try (var preparation = new RemoteStructurePreparation(4, startup, segment -> {
            calls.incrementAndGet();
            return scans.computeIfAbsent(segment, ignored -> new CompletableFuture<>());
        })) {
            var original = preparation.prepare(3);
            var next = preparation.prepare(4);
            var duplicate = preparation.prepare(4);
            assertFalse(original.isDone());
            assertEquals(0, calls.get());
            startup.complete(null);
            assertTrue(original.isDone());
            assertFalse(next.isDone());
            assertEquals(1, calls.get());
            scans.get(4L).complete(null);
            assertTrue(next.isDone());
            assertTrue(duplicate.isDone());
            preparation.prepare(4).join();
            assertEquals(1, calls.get());
        }
    }

    @Test void outOfOrderCompletionRetainsTheMissingNeighbourAndFailedScanCanRetry() {
        var calls = new AtomicInteger();
        Map<Long, CompletableFuture<Void>> scans = new ConcurrentHashMap<>();
        try (var preparation = new RemoteStructurePreparation(4, CompletableFuture.completedFuture(null), segment -> {
            calls.incrementAndGet();
            return scans.computeIfAbsent(segment, ignored -> new CompletableFuture<>());
        })) {
            var later = preparation.prepare(5);
            scans.get(5L).complete(null);
            later.join();
            var missing = preparation.prepare(4);
            assertFalse(missing.isDone());
            scans.remove(4L).completeExceptionally(new IllegalStateException("结构模板拼装失败"));
            assertTrue(missing.isCompletedExceptionally());
            var retry = preparation.prepare(4);
            scans.get(4L).complete(null);
            retry.join();
            preparation.prepare(5).join();
            assertEquals(3, calls.get());
        }
    }

    @Test void closeSettlesStartupAndInFlightRequestsWithoutAcceptingLateResults() {
        var startup = new CompletableFuture<Void>();
        var scan = new CompletableFuture<Void>();
        var preparation = new RemoteStructurePreparation(1, startup, ignored -> scan);
        var original = preparation.prepare(0);
        var remote = preparation.prepare(1);
        startup.complete(null);
        original.join();
        preparation.close();
        assertTrue(remote.isCompletedExceptionally());
        scan.complete(null);
        assertTrue(preparation.prepare(1).isCompletedExceptionally());

        var waiting = new CompletableFuture<Void>();
        var notStarted = new RemoteStructurePreparation(1, waiting, ignored -> fail("关闭前不该实扫"));
        var request = notStarted.prepare(1);
        notStarted.close();
        assertTrue(request.isCompletedExceptionally());
    }

    @Test void evidenceIgnoresOrderingAndDuplicatesButIncludesOwnerAndAllBounds() {
        var first = new OwnedBox("minecraft:village", 7L, new BoundingBox(1, 60, 2, 3, 80, 4));
        var second = new OwnedBox("minecraft:temple", 8L, new BoundingBox(5, 61, 6, 7, 81, 8));
        assertEquals(RemoteStructurePreparation.evidence(List.of(first, second)),
                RemoteStructurePreparation.evidence(List.of(second, first, first)));
        for (var changed : List.of(
                new OwnedBox("minecraft:hut", 7L, first.box()),
                new OwnedBox(first.structureId(), 9L, first.box()),
                new OwnedBox(first.structureId(), 7L, new BoundingBox(1, 60, 2, 3, 81, 4)),
                new OwnedBox(first.structureId(), 7L, new BoundingBox(2, 60, 2, 3, 80, 4)))) {
            assertNotEquals(RemoteStructurePreparation.evidence(List.of(first, second)),
                    RemoteStructurePreparation.evidence(List.of(changed, second)));
        }
    }
}
