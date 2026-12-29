package local.plaincraft.greatwall.gameplay;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.ObjLongConsumer;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.SiteId;
import local.plaincraft.greatwall.model.WallTypes.SpawnSlot;
import local.plaincraft.greatwall.persistence.DurableLog;
import local.plaincraft.greatwall.persistence.HistoryTypes;

/** 驻军只在服务端线程预约和落地。落地前失败归还预约，落地后失败只重试记账。 */
final class GarrisonLedger implements AutoCloseable {
    private static final String CONSUMED = HistoryTypes.Kind.SLOT_CONSUMED.name();

    /** 实体移动后仍按楼号和本地槽号认领，沿用原有台账键和确定性实体身份。 */
    record Slot(SiteId site, int index, String type, UUID entity, Point3i origin) {
        static Slot of(SpawnSlot slot) {
            return new Slot(slot.site(), slot.slot(), slot.entityType(),
                    DeterministicHash.entityUuid(slot.site(), slot.slot()), slot.feet());
        }

        private String siteKey() {
            return site.wallId() + "/" + site.kind().name() + "/" + site.ordinal();
        }

        String key() {
            return "slot/" + siteKey() + "/" + index + "/" + index;
        }

        DurableLog.Entry consumption() {
            return new DurableLog.Entry(key(), CONSUMED, 1, Map.of("site", siteKey(), "slot",
                    Integer.toString(index), "entity", entity.toString(), "type", type));
        }
    }

    private record Write(Slot slot, CompletableFuture<OptionalLong> result) {}

    private final DurableLog journal;
    private final Executor owner;
    private final ObjLongConsumer<Slot> confirmed;
    private final Map<UUID, CompletableFuture<OptionalLong>> reserved = new HashMap<>();
    private final Map<UUID, Write> writing = new HashMap<>();
    private final LinkedHashMap<UUID, Slot> retryable = new LinkedHashMap<>();
    private boolean closed;

    GarrisonLedger(DurableLog journal, Executor owner, ObjLongConsumer<Slot> confirmed) {
        this.journal = journal;
        this.owner = owner;
        this.confirmed = confirmed;
    }

    synchronized int reservations() { return reserved.size(); }

    /** 相同请求共享一次冷读和落地。调用方取消自己的等待不影响其他请求。 */
    synchronized CompletionStage<OptionalLong> reserve(Slot slot, BooleanSupplier spawn, Runnable alreadyConsumed) {
        var id = slot.entity();
        if (closed || writing.containsKey(id) || retryable.containsKey(id)) {
            return CompletableFuture.completedFuture(OptionalLong.empty());
        }
        var result = new CompletableFuture<OptionalLong>();
        var existing = reserved.putIfAbsent(id, result);
        if (existing != null) return existing.copy();
        try {
            journal.lookup(CONSUMED, slot.key()).thenAcceptAsync(found -> {
                // 关闭和查询失败可能来自日志线程，服务端拿到预约后才能继续。
                synchronized (this) {
                    if (reserved.get(id) != result) return;
                    // 实体加入监听器可以同步重入预约。落地结束前仍由原请求占有槽位。
                    boolean spawned = found.isEmpty() && spawn.getAsBoolean();
                    if (!reserved.remove(id, result)) return;
                    if (found.isPresent()) alreadyConsumed.run();
                    else if (spawned) {
                        commit(slot, result);
                        return;
                    }
                    result.complete(OptionalLong.empty());
                }
            }, owner).exceptionally(failure -> {
                release(id, result, failure);
                return null;
            });
        } catch (RuntimeException failure) {
            release(id, result, failure);
        }
        return result.copy();
    }

    private synchronized void release(UUID id, CompletableFuture<OptionalLong> result, Throwable failure) {
        reserved.remove(id, result);
        result.completeExceptionally(failure);
    }

    /** 实体或区块留下了成功落地凭据，即使驻军已经被击杀也只补账。 */
    synchronized void recover(Slot slot) {
        if (closed) return;
        var id = slot.entity();
        var pending = reserved.remove(id);
        var active = writing.get(id);
        // 实体可能先于原区块加载，后到的脚点用于在回执时清除区块凭据。
        if (active != null) {
            if (slot.origin() != null) writing.put(id, new Write(slot, active.result()));
        } else if (retryable.containsKey(id)) {
            if (slot.origin() != null) retryable.put(id, slot);
        } else {
            commit(slot, new CompletableFuture<>());
        }
        // 取消通知可以同步触发重试，须先由补账接管该槽位。
        if (pending != null) pending.complete(OptionalLong.empty());
    }

    private void commit(Slot slot, CompletableFuture<OptionalLong> result) {
        writing.put(slot.entity(), new Write(slot, result));
        CompletionStage<DurableLog.Receipt> append;
        try {
            append = journal.append(slot.consumption());
        } catch (RuntimeException failure) {
            append = CompletableFuture.failedFuture(failure);
        }
        append.whenCompleteAsync((receipt, failure) -> finish(slot.entity(), receipt, failure), owner);
    }

    private synchronized void finish(UUID id, DurableLog.Receipt receipt, Throwable failure) {
        var active = writing.remove(id);
        if (active == null) return;
        if (failure != null) {
            retryable.put(id, active.slot());
            active.result().complete(OptionalLong.empty());
            GreatWallMod.LOGGER.warn("[GreatWall:驻军] 已落地，等待补记 entity={} 原因={}", id, failure.toString());
            return;
        }
        try {
            confirmed.accept(active.slot(), receipt.sequence());
        } catch (RuntimeException updateFailure) {
            // 持久回执已生效，未清除的凭据会在下次加载时按原键核对。
            GreatWallMod.LOGGER.warn("[GreatWall:驻军] 消费已确认，凭据更新失败 entity={}", id, updateFailure);
        }
        active.result().complete(OptionalLong.of(receipt.sequence()));
    }

    /** 每轮最多补记一个，持续失败的槽位回到队尾。 */
    synchronized void retryPending() {
        var first = retryable.pollFirstEntry();
        if (first != null) commit(first.getValue(), new CompletableFuture<>());
    }

    @Override public synchronized void close() {
        closed = true;
        reserved.values().forEach(result -> result.complete(OptionalLong.empty()));
        writing.values().forEach(active -> active.result().complete(OptionalLong.empty()));
        reserved.clear();
        writing.clear();
        retryable.clear();
    }
}
