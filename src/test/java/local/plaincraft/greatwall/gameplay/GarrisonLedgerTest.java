package local.plaincraft.greatwall.gameplay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.SiteId;
import local.plaincraft.greatwall.model.WallTypes.SiteKind;
import local.plaincraft.greatwall.model.WallTypes.SpawnSlot;
import local.plaincraft.greatwall.persistence.HistoryJournal;
import local.plaincraft.greatwall.persistence.HistoryTypes;
import local.plaincraft.greatwall.persistence.WorldManifest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 用真实异步日志和可逐步执行的服务端队列，区分预约、入世、落盘和冷重开。 */
class GarrisonLedgerTest {
    private static final String HASH = "a".repeat(64);
    private static final GarrisonLedger.Slot SLOT = GarrisonLedger.Slot.of(
            new SpawnSlot(new SiteId("fixture", SiteKind.ENEMY_TOWER, 1), 2,
                    new Point3i(-1, 72, 16), "minecraft:pillager"));

    @TempDir Path root;
    private final LinkedBlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
    private final List<Long> confirmed = new ArrayList<>();
    private final List<GarrisonLedger.Slot> confirmedSlots = new ArrayList<>();
    private ExecutorService io;
    private HistoryJournal journal;
    private GarrisonLedger ledger;
    private UUID world;

    @BeforeEach void create() throws Exception {
        world = new WorldManifest(root.resolve("manifest")).authorize(false, 17, HASH, HASH).instance();
        open();
    }

    private void open() throws Exception {
        io = Executors.newSingleThreadExecutor();
        journal = new HistoryJournal(root, world, io);
        await(journal.open());
        ledger = new GarrisonLedger(journal, callbacks::add, (slot, sequence) -> {
            confirmedSlots.add(slot);
            confirmed.add(sequence);
        });
    }

    @AfterEach void close() throws Exception {
        ledger.close();
        await(journal.closeAsync());
        assertTrue(io.awaitTermination(10, TimeUnit.SECONDS));
    }

    private static <T> T await(CompletionStage<T> future) throws Exception {
        return future.toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private void runCallback() throws Exception {
        var callback = callbacks.poll(10, TimeUnit.SECONDS);
        assertNotNull(callback, "等待服务端处理日志完成事件");
        callback.run();
    }

    @Test void refusedAdditionReleasesTheReservationAndCanRetry() throws Exception {
        var refused = ledger.reserve(SLOT, () -> false, () -> fail("首次没有消费记录"));
        assertEquals(1, ledger.reservations());
        runCallback();
        assertEquals(OptionalLong.empty(), await(refused));
        assertEquals(0, ledger.reservations());
        assertEquals(0, journal.sequence());
        var accepted = ledger.reserve(SLOT, () -> {
            assertEquals(0, journal.sequence(), "真正入世前不写永久记录");
            return true;
        }, () -> fail("上次拒绝不能消耗槽位"));
        runCallback();
        assertFalse(accepted.toCompletableFuture().isDone(), "落地后仍需等待持久回执");
        assertEquals(0, ledger.reservations(), "入世后只占用活体配额");
        runCallback();
        assertEquals(OptionalLong.of(1), await(accepted));
        assertEquals(List.of(1L), confirmed);
        assertEquals("slot/fixture/ENEMY_TOWER/1/2/2", SLOT.key());
        assertEquals(SLOT.consumption(), await(journal.lookup(HistoryTypes.Kind.SLOT_CONSUMED.name(),
                SLOT.key())).orElseThrow().entry());
    }

    @Test void exceptionBeforeBirthReleasesTheReservationWithoutRecordingConsumption() throws Exception {
        var failed = ledger.reserve(SLOT, () -> {
            throw new IllegalStateException("实体创建失败");
        }, () -> fail("首次没有消费记录"));
        runCallback();
        assertThrows(CompletionException.class, () -> failed.toCompletableFuture().join());
        assertEquals(0, ledger.reservations());
        assertEquals(0, journal.sequence());
        var retry = ledger.reserve(SLOT, () -> true, () -> fail("创建失败保留槽位"));
        runCallback();
        runCallback();
        assertEquals(OptionalLong.of(1), await(retry));
    }

    @Test void duplicateRequestsShareOneBirthAndKillingDoesNotRefundAfterReopen() throws Exception {
        var births = new AtomicInteger();
        var first = ledger.reserve(SLOT, () -> births.incrementAndGet() == 1, () -> fail("首次没有消费记录"));
        var second = ledger.reserve(SLOT, () -> fail("重复预约不得再次落地"), () -> fail("首次没有消费记录"));
        assertEquals(1, ledger.reservations());
        first.toCompletableFuture().cancel(false);
        runCallback();
        runCallback();
        assertEquals(OptionalLong.of(1), await(second));
        close();
        open();
        var consumed = new AtomicInteger();
        var afterKill = ledger.reserve(SLOT, () -> fail("冷重开时槽位已永久消费"), consumed::incrementAndGet);
        runCallback();
        assertTrue(await(afterKill).isEmpty());
        assertEquals(1, consumed.get());
        assertEquals(1, births.get());
        assertEquals(1, journal.sequence());
    }

    @Test void synchronousJoinListenerSharesTheBirthInProgress() throws Exception {
        var births = new AtomicInteger();
        var nested = new AtomicReference<CompletionStage<OptionalLong>>();
        var first = ledger.reserve(SLOT, () -> {
            births.incrementAndGet();
            nested.set(ledger.reserve(SLOT, () -> {
                births.incrementAndGet();
                return true;
            }, () -> fail("回调仍在首次入世过程中")));
            return true;
        }, () -> fail("首次没有消费记录"));
        runCallback();
        runCallback();
        assertEquals(1, births.get(), "同步加载回调不得再触发一次入世");
        assertEquals(OptionalLong.of(1), await(first));
        assertEquals(await(first), await(nested.get()));
        assertEquals(List.of(1L), confirmed);
    }

    @Test void recoveryBlocksImmediateRetryFromTheCanceledLookup() throws Exception {
        var pending = ledger.reserve(SLOT, () -> fail("落地凭据已接管"), () -> fail("首次没有消费记录"));
        var retry = pending.thenCompose(ignored -> ledger.reserve(SLOT,
                () -> fail("补账期间不得重生"), () -> fail("补账期间无需查账")));
        await(journal.flush());
        ledger.recover(SLOT);
        assertEquals(0, ledger.reservations(), "通知预约取消时补账必须已接管该槽位");
        assertTrue(await(retry).isEmpty());
        runCallback();
        runCallback();
        assertEquals(List.of(1L), confirmed);
    }

    @Test void landedEvidenceOverridesAnOlderEmptyLookupAndReplaysIdempotently() throws Exception {
        var canceled = ledger.reserve(SLOT, () -> fail("已有实体不能再生成"), () -> fail("历史应为空"));
        await(journal.flush());
        ledger.recover(SLOT);
        ledger.recover(SLOT);
        assertTrue(await(canceled).isEmpty());
        runCallback();
        runCallback();
        assertEquals(List.of(1L), confirmed);
        close();
        open();
        ledger.recover(SLOT);
        runCallback();
        assertEquals(List.of(1L, 1L), confirmed);
        assertEquals(1, journal.sequence(), "实体和原区块的凭据按同一永久键补记");
    }

    @Test void entityAndChunkEvidenceShareOneReceiptEvenIfEntityLoadsFirst() throws Exception {
        var moved = new GarrisonLedger.Slot(SLOT.site(), SLOT.index(), SLOT.type(), SLOT.entity(), null);
        ledger.recover(moved);
        ledger.recover(SLOT);
        ledger.recover(moved);
        runCallback();
        assertEquals(List.of(SLOT), confirmedSlots, "回执使用后到的原区块脚点清理落地凭据");
        assertEquals(List.of(1L), confirmed);
        assertEquals(1, journal.sequence());
    }

    @Test void fullJournalAfterBirthRetriesOnlyTheWriteEvenIfTheMobIsGone() throws Exception {
        var births = new AtomicInteger();
        var result = ledger.reserve(SLOT, () -> births.incrementAndGet() == 1, () -> fail("首次没有消费记录"));
        await(journal.flush());
        var release = new CountDownLatch(1);
        io.execute(() -> {
            try { release.await(); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        var queue = new ArrayList<CompletionStage<?>>();
        try {
            for (int i = 0; i < 128; i++) queue.add(journal.flush());
            runCallback();
            runCallback();
            assertTrue(await(result).isEmpty());
            assertEquals(0, ledger.reservations());
            var duplicate = ledger.reserve(SLOT, () -> fail("仅可补记"), () -> fail("日志仍在排队"));
            assertTrue(await(duplicate).isEmpty());
        } finally {
            release.countDown();
        }
        for (var operation : queue) await(operation);
        assertEquals(0, journal.sequence());
        ledger.retryPending();
        ledger.retryPending();
        runCallback();
        assertEquals(1, births.get());
        assertEquals(List.of(1L), confirmed);
        assertEquals(1, journal.sequence());
    }

    @Test void staleCallbacksCannotSpawnOrAmendTheNewSession() throws Exception {
        var canceled = ledger.reserve(SLOT, () -> fail("关闭后的查询不得触发实体加入"), () -> fail("历史应为空"));
        close();
        open();
        runCallback();
        assertTrue(await(canceled).isEmpty());
        assertEquals(0, journal.sequence());
        var landed = ledger.reserve(SLOT, () -> true, () -> fail("历史应为空"));
        runCallback();
        close();
        open();
        runCallback();
        assertTrue(await(landed).isEmpty());
        assertTrue(confirmed.isEmpty(), "关闭后的回执不能改动新会话");
        assertEquals(1, journal.sequence(), "关档前已入队的消费记录重开时可见");
    }
}
