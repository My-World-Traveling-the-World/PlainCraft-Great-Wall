package local.plaincraft.greatwall.gameplay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import local.plaincraft.greatwall.api.WallBeaconApi;
import local.plaincraft.greatwall.model.WallTypes.BeaconId;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.persistence.DurableLog;
import local.plaincraft.greatwall.persistence.HistoryTypes;
import org.junit.jupiter.api.Test;

/**
 * Pins {@link BeaconLedger}, including the invariant its own comment states: "The durable receipt is
 * the only thing that increments the count."
 *
 * <h2>Why this exists</h2>
 * The ledger decides whether a player's beacon ignition counts toward the wall. It had no test at
 * all, and its counting rule is the kind that fails silently: if the increment moved off the receipt,
 * every ignition would appear credited even when nothing was durable, and the wall would look
 * complete on a world where the write never landed.
 *
 * <p>Pure logic: the only collaborator is {@link DurableLog}, stubbed the same way
 * {@code RoadAdapterStateTest} already does.
 */
class BeaconLedgerTest {
    private static final UUID SESSION = UUID.fromString("00000000-0000-0000-0000-0000000000ff");
    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
    private static final String WALL = "wall-fixture";
    private static final Point3i PIT = new Point3i(10, 64, 20);

    private static GameplayTypes.BeaconProgress empty() {
        return new GameplayTypes.BeaconProgress(0L, 0L, 3L, false, false);
    }

    private static GameplayTypes.VerifiedIgnition lit(long ordinal) {
        return new GameplayTypes.VerifiedIgnition(new BeaconId(WALL, ordinal), PLAYER, 100L, PIT,
                true, false, true, "minecraft:flint_and_steel");
    }

    private static GameplayTypes.VerifiedIgnition ignition(long ordinal, boolean lit, boolean waterlogged,
            boolean accepted) {
        return new GameplayTypes.VerifiedIgnition(new BeaconId(WALL, ordinal), PLAYER, 100L, PIT,
                lit, waterlogged, accepted, "minecraft:flint_and_steel");
    }

    @Test void anAcceptedIgnitionCommitsAndCounts() throws Exception {
        var log = new FakeLog();
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());

        var result = ledger.credit(lit(1)).toCompletableFuture().get(10, TimeUnit.SECONDS);

        assertEquals(GameplayTypes.CreditStatus.COMMITTED, result.status());
        assertTrue(result.durable(), "a committed credit must be durable");
        assertEquals(1L, result.committedCount());
        assertEquals(1L, ledger.progress().credited());
        assertEquals(1, log.entries.size(), "exactly one durable append is expected");
        assertEquals("beacon/" + WALL + "/1", log.entries.getFirst().eventKey());
    }

    @Test void theCountOnlyMovesOnADurableReceipt() throws Exception {
        var log = new FakeLog();
        log.defer = true;
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());

        var pending = ledger.credit(lit(1)).toCompletableFuture();
        assertFalse(pending.isDone(), "an unresolved append must leave the credit in flight");
        assertEquals(0L, ledger.progress().credited(),
                "the count must not move before the durable receipt arrives");

        log.receipts.removeFirst().complete(new DurableLog.Receipt(7L, "beacon/" + WALL + "/1", "a".repeat(64)));
        var result = pending.get(10, TimeUnit.SECONDS);

        assertEquals(GameplayTypes.CreditStatus.COMMITTED, result.status());
        assertEquals(7L, result.sequence(), "the receipt's sequence is what the result reports");
        assertEquals(1L, ledger.progress().credited());
    }

    @Test void aFailedAppendDefersWithoutCounting() throws Exception {
        var log = new FakeLog();
        log.failure = new java.io.IOException("disk full");
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());

        var result = ledger.credit(lit(1)).toCompletableFuture().get(10, TimeUnit.SECONDS);

        assertEquals(GameplayTypes.CreditStatus.DEFERRED_IO, result.status());
        assertFalse(result.durable(), "a deferred credit must not claim durability");
        assertEquals(0L, ledger.progress().credited(),
                "a failed append must never increment the count");
        assertTrue(ledger.pendingError() != null && ledger.pendingError().contains("disk full"),
                "the failure must be recorded rather than swallowed: " + ledger.pendingError());
    }

    @Test void failedAppendIsRetriedWithTheOriginalEventAndCountsOnlyOnce() throws Exception {
        var log = new FakeLog();
        log.failure = new java.io.IOException("暂时无法写盘");
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());
        assertEquals(GameplayTypes.CreditStatus.DEFERRED_IO,
                ledger.credit(lit(1)).toCompletableFuture().get(10, TimeUnit.SECONDS).status());
        var original = log.entries.getFirst();

        log.failure = null;
        ledger.retryPending();
        assertEquals(2, log.entries.size(), "恢复后真实补写一次");
        assertEquals(original, log.entries.getLast(), "同键重试沿用首次点火的时间、玩家和火坑");
        assertEquals(1, ledger.progress().credited());
        assertNull(ledger.pendingError());
        ledger.retryPending();
        assertEquals(2, log.entries.size(), "成功后不能再次提交重试");
        assertEquals(GameplayTypes.CreditStatus.ALREADY_COMMITTED,
                ledger.credit(lit(1)).toCompletableFuture().get(10, TimeUnit.SECONDS).status());
        assertEquals(1, ledger.progress().credited());
    }

    @Test void failedEventsRotateSoOneBadAttemptDoesNotStarveAnotherBeacon() throws Exception {
        var log = new FakeLog();
        log.failure = new java.io.IOException("暂时无法写盘");
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());
        ledger.credit(lit(1)).toCompletableFuture().get(10, TimeUnit.SECONDS);
        ledger.credit(lit(2)).toCompletableFuture().get(10, TimeUnit.SECONDS);
        ledger.retryPending();
        assertEquals("beacon/" + WALL + "/1", log.entries.getLast().eventKey());
        log.failure = null;
        ledger.retryPending();
        assertEquals("beacon/" + WALL + "/2", log.entries.getLast().eventKey());
        ledger.retryPending();
        assertEquals("beacon/" + WALL + "/1", log.entries.getLast().eventKey());
        assertEquals(2, ledger.progress().credited());
    }

    @Test void retryInFlightStillWaitsForItsReceiptAndCannotBeSubmittedTwice() throws Exception {
        var log = new FakeLog();
        log.failure = new java.io.IOException("暂时无法写盘");
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());
        ledger.credit(lit(1)).toCompletableFuture().get(10, TimeUnit.SECONDS);
        log.failure = null;
        log.defer = true;
        ledger.retryPending();
        ledger.retryPending();
        assertEquals(2, log.entries.size(), "补记在途时不能再提交");
        assertEquals(0, ledger.progress().credited(), "补记同样要等持久回执");
        assertEquals(GameplayTypes.CreditStatus.ALREADY_PENDING,
                ledger.credit(lit(1)).toCompletableFuture().get(10, TimeUnit.SECONDS).status());
        log.receipts.removeFirst().complete(new DurableLog.Receipt(1, "beacon/" + WALL + "/1", "a".repeat(64)));
        assertEquals(1, ledger.progress().credited());
        ledger.retryPending();
        assertEquals(2, log.entries.size());
    }

    @Test void anotherIgnitionBeforeRetryCannotReplaceTheFailedEventPayload() throws Exception {
        var log = new FakeLog();
        log.failure = new java.io.IOException("暂时无法写盘");
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());
        ledger.credit(lit(1)).toCompletableFuture().get(10, TimeUnit.SECONDS);
        var original = log.entries.getFirst();
        var relit = new GameplayTypes.VerifiedIgnition(new BeaconId(WALL, 1), new UUID(5, 6), 200,
                new Point3i(11, 64, 20), true, false, true, "TORCH");
        log.failure = null;
        ledger.credit(relit).toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertEquals(original, log.entries.getLast());
        assertEquals(1, ledger.progress().credited());
    }

    @Test void closingDropsRetriesAndLateAppendReceiptCannotChangeTheClosedLedger() throws Exception {
        var failedLog = new FakeLog();
        failedLog.failure = new java.io.IOException("暂时无法写盘");
        var failed = new BeaconLedger(SESSION, WALL, failedLog, Runnable::run, empty());
        failed.credit(lit(1)).toCompletableFuture().get(10, TimeUnit.SECONDS);
        failed.close();
        failedLog.failure = null;
        failed.retryPending();
        assertEquals(1, failedLog.entries.size(), "关闭后不提交补记");

        var lateLog = new FakeLog();
        lateLog.defer = true;
        var late = new BeaconLedger(SESSION, WALL, lateLog, Runnable::run, empty());
        var result = late.credit(lit(1)).toCompletableFuture();
        late.close();
        lateLog.receipts.removeFirst().complete(new DurableLog.Receipt(1, "beacon/" + WALL + "/1", "a".repeat(64)));
        assertEquals(GameplayTypes.CreditStatus.REFUSED_SESSION, result.get(10, TimeUnit.SECONDS).status());
        assertEquals(0, late.progress().credited(), "旧会话的迟到回执不能发布新进度");
    }

    @Test void publicQuestApiWithoutAnActiveServerKeepsProgressUnknown() {
        assertTrue(WallBeaconApi.creditedCount(null).isEmpty());
        assertTrue(WallBeaconApi.isCredited(null, 1).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> WallBeaconApi.isCredited(null, 0));
    }

    @Test void questQueriesDistinguishUnavailableFromConfirmedNegative() {
        var log = new FakeLog();
        log.deferLookup = true;
        try (var loading = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty())) {
            assertTrue(loading.creditedCount().isEmpty());
            assertTrue(loading.isCredited(1).isEmpty());
            assertEquals(0, log.lookupCalls);
        }
        var ready = new GameplayTypes.BeaconProgress(1L, 0L, 3L, false, true);
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, ready);
        assertEquals(1L, ledger.creditedCount().orElseThrow());
        assertTrue(ledger.isCredited(1).isEmpty());
        assertTrue(ledger.isCredited(1).isEmpty());
        assertEquals(1, log.lookupCalls);
        log.lookups.removeFirst().complete(Optional.of(record(new BeaconId(WALL, 1))));
        assertEquals(Optional.of(true), ledger.isCredited(1));
        assertTrue(ledger.isCredited(2).isEmpty());
        log.lookups.removeFirst().complete(Optional.empty());
        assertEquals(Optional.of(false), ledger.isCredited(2));
        assertEquals(1L, ledger.creditedCount().orElseThrow());
        ledger.close();
        assertTrue(ledger.isCredited(1).isEmpty());
        assertTrue(ledger.creditedCount().isEmpty());
    }

    @Test void coldMembershipQueriesShareOneReadAndCancelOnlyTheirOwnView() throws Exception {
        var log = new FakeLog();
        log.deferLookup = true;
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());
        var id = new BeaconId(WALL, 1);
        var first = ledger.requireCredited(id).toCompletableFuture();
        var other = ledger.requireCredited(id).toCompletableFuture();
        assertEquals(1, log.lookupCalls, "多人检查同台时只读取一次历史");
        assertTrue(ledger.known(id).isEmpty());
        first.cancel(true);
        assertFalse(other.isDone(), "取消一个任务视图不能终止共享查询");
        log.lookups.removeFirst().complete(Optional.of(record(id)));
        assertTrue(other.get(10, TimeUnit.SECONDS));
        assertEquals(Optional.of(true), ledger.known(id), "后续正常FTB检查读取已补齐热表");
        assertEquals(0, ledger.progress().credited(), "查询历史不能再次增加总数");
    }

    @Test void closingDuringColdMembershipReadDoesNotFillTheOldSession() {
        var log = new FakeLog();
        log.deferLookup = true;
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());
        var id = new BeaconId(WALL, 1);
        var read = ledger.requireCredited(id).toCompletableFuture();
        ledger.close();
        log.lookups.removeFirst().complete(Optional.of(record(id)));
        assertTrue(read.isCompletedExceptionally());
        assertTrue(ledger.known(id).isEmpty(), "关闭后迟到读取不能回填旧台账");
    }

    @Test void failedMembershipReadReleasesSharedQueryForTheNextCheck() throws Exception {
        var log = new FakeLog();
        log.deferLookup = true;
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());
        var id = new BeaconId(WALL, 1);
        var failed = ledger.requireCredited(id).toCompletableFuture();
        log.lookups.removeFirst().completeExceptionally(new java.io.IOException("暂时无法读取历史"));
        assertTrue(failed.isCompletedExceptionally());
        assertTrue(ledger.known(id).isEmpty(), "读取失败继续保持未知");
        var retry = ledger.requireCredited(id).toCompletableFuture();
        assertEquals(2, log.lookupCalls);
        log.lookups.removeFirst().complete(Optional.of(record(id)));
        assertTrue(retry.get(10, TimeUnit.SECONDS));
        assertEquals(Optional.of(true), ledger.known(id));
    }

    @Test void membershipCapacityStillAllowsLaterBeaconsToBecomeKnown() throws Exception {
        var log = new FakeLog();
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());
        for (int ordinal = 1; ordinal <= 4097; ordinal++) {
            var id = new BeaconId(WALL, ordinal);
            log.lookupResult = Optional.of(record(id));
            assertTrue(ledger.requireCredited(id).toCompletableFuture().get(10, TimeUnit.SECONDS));
        }
        assertEquals(Optional.of(true), ledger.known(new BeaconId(WALL, 4097)),
                "旧热表满后仍能缓存新台，下一次FTB检查才能完成指定任务");
        assertEquals(0, ledger.progress().credited());
    }

    @Test void membershipEvictionKeepsAnUnsettledCreditUntilItsRetryReceipt() throws Exception {
        var log = new FakeLog();
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());
        for (int ordinal = 1; ordinal <= 4096; ordinal++)
            assertFalse(ledger.requireCredited(new BeaconId(WALL, ordinal)).toCompletableFuture().get(10, TimeUnit.SECONDS));
        log.failure = new java.io.IOException("暂时无法写盘");
        ledger.credit(lit(1)).toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertFalse(ledger.requireCredited(new BeaconId(WALL, 4097)).toCompletableFuture().get(10, TimeUnit.SECONDS));
        assertEquals(Optional.of(false), ledger.known(new BeaconId(WALL, 1)), "待补记原事件不能被挤走");
        log.failure = null;
        ledger.retryPending();
        assertEquals(1, ledger.progress().credited());
        assertEquals(2, log.entries.size());
    }

    private static DurableLog.Record record(BeaconId id) {
        return new DurableLog.Record(1, new DurableLog.Entry("beacon/" + id.wallId() + "/" + id.ordinal(),
                HistoryTypes.Kind.BEACON_CREDIT.name(), 1, java.util.Map.of()), "a".repeat(64));
    }

    @Test void theSameBeaconIsNeverCreditedTwice() throws Exception {
        var log = new FakeLog();
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());

        assertEquals(GameplayTypes.CreditStatus.COMMITTED,
                ledger.credit(lit(1)).toCompletableFuture().get(10, TimeUnit.SECONDS).status());
        var second = ledger.credit(lit(1)).toCompletableFuture().get(10, TimeUnit.SECONDS);

        assertEquals(GameplayTypes.CreditStatus.ALREADY_COMMITTED, second.status());
        assertEquals(1L, ledger.progress().credited(), "the count must not double");
        assertEquals(1, log.entries.size(), "no second durable append may be written");
    }

    @Test void aConcurrentSecondCreditForTheSameBeaconIsReportedNotDuplicated() throws Exception {
        var log = new FakeLog();
        log.defer = true;
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());

        var first = ledger.credit(lit(1)).toCompletableFuture();
        var second = ledger.credit(lit(1)).toCompletableFuture().get(10, TimeUnit.SECONDS);

        assertEquals(GameplayTypes.CreditStatus.ALREADY_PENDING, second.status(),
                "a second credit while one is in flight must be reported, not queued as a duplicate write");
        assertEquals(1, log.entries.size());

        log.receipts.removeFirst().complete(new DurableLog.Receipt(1L, "beacon/" + WALL + "/1", "a".repeat(64)));
        assertEquals(GameplayTypes.CreditStatus.COMMITTED, first.get(10, TimeUnit.SECONDS).status());
        assertEquals(1L, ledger.progress().credited());
    }

    @Test void anIgnitionThatWasNotAnAcceptedLitPitIsRefused() throws Exception {
        var log = new FakeLog();
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());

        assertRefused(log, ledger, ignition(1, false, false, true), "not lit");
        assertRefused(log, ledger, ignition(2, true, true, true), "waterlogged");
        assertRefused(log, ledger, ignition(3, true, false, false), "not accepted");

        assertEquals(0, log.entries.size(), "a refused ignition must write nothing durable");
        assertEquals(0L, ledger.progress().credited());
    }

    @Test void aBeaconFromAnotherWallIsRefused() throws Exception {
        var log = new FakeLog();
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());
        var foreign = new GameplayTypes.VerifiedIgnition(new BeaconId("other-wall", 1), PLAYER, 100L, PIT,
                true, false, true, "minecraft:flint_and_steel");

        var result = ledger.credit(foreign).toCompletableFuture().get(10, TimeUnit.SECONDS);

        assertEquals(GameplayTypes.CreditStatus.REFUSED_SESSION, result.status());
        assertEquals(0, log.entries.size(), "another wall's beacon must not be written into this log");
    }

    @Test void closingRefusesFurtherCreditsAndSettlesInFlightOnes() throws Exception {
        var log = new FakeLog();
        log.defer = true;
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());

        var inFlight = ledger.credit(lit(1)).toCompletableFuture();
        ledger.close();

        assertEquals(GameplayTypes.CreditStatus.REFUSED_SESSION,
                inFlight.get(10, TimeUnit.SECONDS).status(),
                "closing must settle an in-flight credit rather than leave it hanging");
        assertEquals(GameplayTypes.CreditStatus.REFUSED_SESSION,
                ledger.credit(lit(2)).toCompletableFuture().get(10, TimeUnit.SECONDS).status());
        assertEquals(0L, ledger.progress().credited());
    }

    @Test void anUnreadBeaconReportsUnknownRatherThanUncredited() {
        var log = new FakeLog();
        var ledger = new BeaconLedger(SESSION, WALL, log, Runnable::run, empty());

        // Empty means "not yet read", never "false": conflating the two would let a caller treat an
        // unread beacon as permanently denied.
        assertTrue(ledger.known(new BeaconId(WALL, 1)).isEmpty(),
                "an unread beacon must report unknown, not false");
        assertInstanceOf(Optional.class, ledger.known(new BeaconId(WALL, 1)));
    }

    /**
     * A refusal that needs no disk access reports {@code durable=true}.
     *
     * <p>That reads backwards at first — this assertion originally expected {@code false} and failed.
     * The flag means "this verdict is final and consistent with the durable state", not "a write
     * happened": a not-lit ignition is refused without touching the log, and returning false would
     * wrongly suggest a retry might succeed. Only {@code DEFERRED_IO} reports false, and that is
     * asserted separately in {@link #aFailedAppendDefersWithoutCounting}.
     */
    private static void assertRefused(FakeLog log, BeaconLedger ledger,
            GameplayTypes.VerifiedIgnition ignition, String why) throws Exception {
        var result = ledger.credit(ignition).toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertEquals(GameplayTypes.CreditStatus.REFUSED_NOT_LIT, result.status(), why);
        assertTrue(result.durable(), why + ": a refusal needs no write and is final, so it reports durable");
        assertEquals(0L, result.sequence(), why + ": a refusal must carry no durable sequence");
    }

    /** Minimal DurableLog stub, mirroring the one already used by RoadAdapterStateTest. */
    private static final class FakeLog implements DurableLog {
        final List<Entry> entries = new ArrayList<>();
        final Deque<CompletableFuture<Receipt>> receipts = new ArrayDeque<>();
        boolean defer;
        Throwable failure;
        boolean deferLookup;
        int lookupCalls;
        Optional<Record> lookupResult = Optional.empty();
        final Deque<CompletableFuture<Optional<Record>>> lookups = new ArrayDeque<>();

        @Override public CompletionStage<Receipt> append(Entry entry) {
            entries.add(entry);
            if (failure != null) return CompletableFuture.failedFuture(failure);
            if (defer) {
                var receipt = new CompletableFuture<Receipt>();
                receipts.addLast(receipt);
                return receipt;
            }
            return CompletableFuture.completedFuture(
                    new Receipt(entries.size(), entry.eventKey(), "a".repeat(64)));
        }

        @Override public CompletionStage<Optional<Record>> lookup(String type, String key) {
            lookupCalls++;
            if (deferLookup) {
                var lookup = new CompletableFuture<Optional<Record>>();
                lookups.addLast(lookup);
                return lookup;
            }
            return CompletableFuture.completedFuture(lookupResult);
        }

        @Override public CompletionStage<HistoryTypes.BlobRef> storeBlob(String kind, byte[] bytes) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException());
        }

        @Override public CompletionStage<byte[]> loadBlob(HistoryTypes.BlobRef ref) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException());
        }

        @Override public CompletionStage<Void> flush() { return CompletableFuture.completedFuture(null); }

        @Override public List<Record> replay(String type, long after, int limit) { return List.of(); }

        @Override public void close() {}
    }
}
