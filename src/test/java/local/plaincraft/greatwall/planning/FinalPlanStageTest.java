package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.*;
import org.junit.jupiter.api.Test;

/** 手动确认每批磁盘结果，固定重叠、失败与关闭顺序。 */
class FinalPlanStageTest {
    @Test void overlappingBatchesPublishOnlyTheirOwnConfirmedVersions() {
        var run = new Run();
        var originalFirst = plan(0, 64);
        var originalSecond = plan(1, 64);
        var finalFirst = plan(0, 84);
        var finalSecond = plan(1, 94);
        var first = run.stage.freeze(List.of(finalFirst));
        var second = run.stage.freeze(List.of(finalSecond));
        assertSame(originalFirst, run.stage.published(originalFirst));
        assertSame(originalSecond, run.stage.published(originalSecond));
        assertSame(finalFirst, run.stage.forPersistence(originalFirst));
        assertSame(finalSecond, run.stage.forPersistence(originalSecond));
        run.writes.getFirst().complete(null);
        assertTrue(first.isDone());
        assertFalse(second.isDone());
        assertSame(finalFirst, run.stage.published(originalFirst));
        assertSame(originalSecond, run.stage.published(originalSecond));
        run.writes.getLast().complete(null);
        assertSame(finalFirst, run.stage.published(originalFirst));
        assertSame(finalSecond, run.stage.published(originalSecond));
        assertEquals(2L, run.state.get("final-plan-submitted"));
        assertEquals(2L, run.state.get("final-plan-completed"));
        assertEquals(0L, run.state.get("final-plan-pending"));
        assertTrue(run.state.get("final-plan-publish-nanos") >= run.state.get("final-plan-max-publish-nanos"));
        assertTrue(run.state.get("final-plan-max-publish-nanos") > 0);
    }

    @Test void earlierConfirmationKeepsTheLaterVersionPendingUntilItsOwnWriteFinishes() {
        var run = new Run();
        var original = plan(0, 64);
        var firstVersion = plan(0, 84);
        var laterVersion = plan(0, 94);
        var first = run.stage.freeze(List.of(firstVersion));
        var second = run.stage.freeze(List.of(laterVersion));
        run.writes.getFirst().complete(null);
        first.join();
        assertFalse(second.isDone());
        assertSame(firstVersion, run.stage.published(original));
        assertSame(laterVersion, run.stage.forPersistence(original), "前批确认不能撤销后批的迟写挡板");
        assertEquals(1L, run.state.get("final-plan-pending"));
        run.writes.getLast().complete(null);
        second.join();
        assertSame(laterVersion, run.stage.published(original));
        assertSame(laterVersion, run.stage.forPersistence(original));
        assertEquals(0L, run.state.get("final-plan-pending"));
    }

    @Test void failedLaterBatchRestoresTheEarlierPendingVersionForLateOriginalWrites() {
        var run = new Run();
        var original = plan(0, 64);
        var firstVersion = plan(0, 84);
        var laterVersion = plan(0, 94);
        var first = run.stage.freeze(List.of(firstVersion));
        var second = run.stage.freeze(List.of(laterVersion));
        assertSame(laterVersion, run.stage.forPersistence(original));
        var failure = new IllegalStateException("后批未能持久化");
        run.writes.getLast().completeExceptionally(failure);
        assertSame(failure, assertThrows(CompletionException.class, second::join).getCause());
        assertSame(firstVersion, run.stage.forPersistence(original));
        assertSame(original, run.stage.published(original));
        run.writes.getFirst().complete(null);
        first.join();
        assertSame(firstVersion, run.stage.published(original));
        assertSame(firstVersion, run.stage.forPersistence(original));
    }

    @Test void failedEarlierBatchCannotBePublishedByASuccessfulDifferentBatch() {
        var run = new Run();
        var original = plan(0, 64);
        var finalSecond = plan(1, 94);
        var first = run.stage.freeze(List.of(plan(0, 84)));
        var second = run.stage.freeze(List.of(finalSecond));
        run.writes.getFirst().completeExceptionally(new IllegalStateException("前批写入失败"));
        run.writes.getLast().complete(null);
        assertTrue(first.isCompletedExceptionally());
        second.join();
        assertSame(original, run.stage.published(original));
        assertSame(original, run.stage.forPersistence(original));
        assertSame(finalSecond, run.stage.published(plan(1, 64)));
        assertEquals(1L, run.state.get("final-plan-failures"));
        assertEquals(1L, run.state.get("final-plan-completed"));
    }

    @Test void closingEndsAllResultsAndRejectsLateDiskConfirmation() {
        var run = new Run();
        var original = plan(0, 64);
        var first = run.stage.freeze(List.of(plan(0, 84)));
        var second = run.stage.freeze(List.of(plan(1, 94)));
        run.closed.set(true);
        run.stage.close();
        assertTrue(first.isCompletedExceptionally());
        assertTrue(second.isCompletedExceptionally());
        run.writes.forEach(write -> write.complete(null));
        assertSame(original, run.stage.published(original));
        assertSame(original, run.stage.forPersistence(original));
        assertTrue(run.stage.freeze(List.of(plan(2, 84))).isCompletedExceptionally());
        assertEquals(0L, run.state.get("final-plan-pending"));
        assertEquals(0L, run.state.getOrDefault("final-plan-completed", 0L));
    }

    @Test void synchronousSubmissionFailureDoesNotLeaveAPendingFinalVersion() {
        var state = new ConcurrentHashMap<String, Long>();
        var failure = new IllegalStateException("持久化提交失败");
        var stage = new FinalPlanStage(Runnable::run, ignored -> { throw failure; }, () -> false,
                () -> new IllegalStateException("会话关闭"), state);
        var original = plan(0, 64);
        var result = stage.freeze(List.of(plan(0, 84)));
        assertSame(failure, assertThrows(CompletionException.class, result::join).getCause());
        assertSame(original, stage.forPersistence(original));
        assertSame(original, stage.published(original));
        assertEquals(0L, state.get("final-plan-pending"));
        assertEquals(1L, state.get("final-plan-failures"));
    }

    @Test void cancellingThePublicWaitStillAllowsTheRequiredWriteAndPublicationToFinish() {
        var run = new Run();
        var frozen = plan(0, 84);
        var result = run.stage.freeze(List.of(frozen));
        assertTrue(result.cancel(false));
        assertFalse(run.writes.getFirst().isCancelled());
        run.writes.getFirst().complete(null);
        assertTrue(result.isCancelled());
        assertSame(frozen, run.stage.published(plan(0, 64)));
        assertEquals(1L, run.state.get("final-plan-completed"));
    }

    private static SegmentPlan plan(long segment, int walkY) {
        var recipe = PlanningFixtures.recipe(0);
        var geometry = PlanningFixtures.geometry(recipe, segment, Optional.empty());
        var prefix = PrefixSummaryIndex.origin();
        for (long previous = 0; previous < segment; previous++) {
            prefix = PrefixSummaryIndex.reduce(prefix, PlanningFixtures.geometry(recipe, previous, Optional.empty()));
        }
        var stations = List.of(new Station(prefix.lengthBeforeQ8(), geometry.points().getFirst(), walkY, 0));
        var unhashed = new StationTable(stations, List.of(), "0".repeat(64));
        var table = new StationTable(stations, List.of(), DeterministicHash.sha256(CanonicalCodec.stations(unhashed)));
        var value = new SegmentPlan(geometry, prefix, table, List.of(), "0".repeat(64));
        return new SegmentPlan(geometry, prefix, table, List.of(), DeterministicHash.sha256(CanonicalCodec.plan(value)));
    }

    private static final class Run {
        final AtomicBoolean closed = new AtomicBoolean();
        final ConcurrentHashMap<String, Long> state = new ConcurrentHashMap<>();
        final List<CompletableFuture<Void>> writes = new ArrayList<>();
        final FinalPlanStage stage = new FinalPlanStage(Runnable::run, ignored -> {
            var write = new CompletableFuture<Void>();
            writes.add(write);
            return write;
        }, closed::get, () -> new IllegalStateException("会话关闭"), state);
    }
}
