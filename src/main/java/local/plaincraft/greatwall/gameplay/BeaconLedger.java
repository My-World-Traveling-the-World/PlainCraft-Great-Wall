package local.plaincraft.greatwall.gameplay;

import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import local.plaincraft.greatwall.model.WallTypes.BeaconId;
import local.plaincraft.greatwall.persistence.DurableLog;
import local.plaincraft.greatwall.persistence.HistoryTypes;

/**
 * Permanent beacon-credit ledger. A credit exists only after the durable
 * receipt returns; the in-memory state is an immutable published snapshot.
 * Membership is a hot exact map with an empty-means-unread contract.
 */
public final class BeaconLedger implements AutoCloseable {
    private static final int MAX_PENDING = 128;
    private static final int MAX_HOT_ENTRIES = 4096;

    private final UUID session;
    private final String wallId;
    private final DurableLog journal;
    private final Executor serverOwner;
    private final ConcurrentHashMap<BeaconId, CompletableFuture<GameplayTypes.CreditResult>> pending =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<BeaconId, Boolean> hotMembership = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<BeaconId, CompletableFuture<Boolean>> membershipReads = new ConcurrentHashMap<>();
    private final Map<BeaconId, GameplayTypes.VerifiedIgnition> retryable = new LinkedHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    private volatile GameplayTypes.BeaconProgress progress;
    private volatile String pendingError;

    public BeaconLedger(UUID session, String wallId, DurableLog journal, Executor serverOwner,
            GameplayTypes.BeaconProgress recovered) {
        this.session = Objects.requireNonNull(session, "session");
        this.wallId = Objects.requireNonNull(wallId, "wallId");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.serverOwner = Objects.requireNonNull(serverOwner, "serverOwner");
        this.progress = Objects.requireNonNull(recovered, "recovered");
    }

    public GameplayTypes.BeaconProgress progress() { return progress; }

    /** 读取一次已发布的计数快照，装配中或已关闭的会话不提供进度。 */
    public OptionalLong creditedCount() {
        var snapshot = progress;
        return snapshot.ready() && !closed.get() ? OptionalLong.of(snapshot.credited()) : OptionalLong.empty();
    }

    /** 冷读只排入历史查询，完成后由下一次轮询的当前团队消费。 */
    public Optional<Boolean> isCredited(long ordinal) {
        if (closed.get() || !progress.ready()) return Optional.empty();
        var id = new BeaconId(wallId, ordinal);
        var result = known(id);
        if (result.isEmpty()) requireCredited(id);
        return result;
    }

    public String pendingError() { return pendingError; }

    /** Empty means "not yet read", never "false". */
    public Optional<Boolean> known(BeaconId id) {
        Objects.requireNonNull(id, "id");
        return Optional.ofNullable(hotMembership.get(id));
    }

    public CompletionStage<Boolean> requireCredited(BeaconId id) {
        Objects.requireNonNull(id, "id");
        if (closed.get()) return CompletableFuture.failedFuture(new IllegalStateException("烽火台账已关闭"));
        if (!wallId.equals(id.wallId())) {
            return CompletableFuture.completedFuture(false);
        }
        Boolean hot = hotMembership.get(id);
        if (hot != null) return CompletableFuture.completedFuture(hot);
        var fresh = new CompletableFuture<Boolean>();
        var existing = membershipReads.putIfAbsent(id, fresh);
        if (existing != null) return existing.copy();
        if (closed.get()) {
            membershipReads.remove(id, fresh);
            fresh.completeExceptionally(new IllegalStateException("烽火台账已关闭"));
            return fresh.copy();
        }
        String eventKey = eventKey(id);
        try {
            journal.lookup(HistoryTypes.Kind.BEACON_CREDIT.name(), eventKey).thenApplyAsync(found -> {
                if (closed.get()) throw new IllegalStateException("烽火台账已关闭");
                boolean credited = found.isPresent();
                rememberMembership(id, credited);
                return credited;
            }, serverOwner).whenComplete((credited, failure) -> {
                membershipReads.remove(id, fresh);
                if (failure == null) fresh.complete(credited);
                else fresh.completeExceptionally(failure);
            });
        } catch (RuntimeException failure) {
            membershipReads.remove(id, fresh);
            fresh.completeExceptionally(failure);
        }
        // FTB 多名玩家可共享查询，取消单个视图不能终止其他团队的读取。
        return fresh.copy();
    }

    public CompletionStage<GameplayTypes.CreditResult> credit(GameplayTypes.VerifiedIgnition ignition) {
        Objects.requireNonNull(ignition, "ignition");
        if (closed.get()) {
            return CompletableFuture.completedFuture(new GameplayTypes.CreditResult(
                    GameplayTypes.CreditStatus.REFUSED_SESSION, progress.credited(), ignition.player(),
                    0L, true, "ledger is closed"));
        }
        if (!ignition.lit() || ignition.waterlogged() || !ignition.accepted()) {
            return CompletableFuture.completedFuture(new GameplayTypes.CreditResult(
                    GameplayTypes.CreditStatus.REFUSED_NOT_LIT, progress.credited(), ignition.player(),
                    0L, true, "ignition was not an accepted lit non-waterlogged pit"));
        }
        BeaconId id = ignition.id();
        if (!wallId.equals(id.wallId())) {
            return CompletableFuture.completedFuture(new GameplayTypes.CreditResult(
                    GameplayTypes.CreditStatus.REFUSED_SESSION, progress.credited(), ignition.player(),
                    0L, true, "beacon belongs to another wall"));
        }
        if (hotMembership.getOrDefault(id, false)) {
            forgetRetry(id);
            return CompletableFuture.completedFuture(new GameplayTypes.CreditResult(
                    GameplayTypes.CreditStatus.ALREADY_COMMITTED, progress.credited(), ignition.player(),
                    0L, true, "already credited"));
        }
        synchronized (retryable) {
            if (pending.size() + retryable.size() >= MAX_PENDING
                    && !pending.containsKey(id) && !retryable.containsKey(id)) {
                return CompletableFuture.completedFuture(new GameplayTypes.CreditResult(
                        GameplayTypes.CreditStatus.DEFERRED_IO, progress.credited(), ignition.player(),
                        0L, false, "pending set is full"));
            }
        }
        CompletableFuture<GameplayTypes.CreditResult> fresh = new CompletableFuture<>();
        CompletableFuture<GameplayTypes.CreditResult> existing = pending.putIfAbsent(id, fresh);
        if (existing != null) {
            return CompletableFuture.completedFuture(new GameplayTypes.CreditResult(
                    GameplayTypes.CreditStatus.ALREADY_PENDING, progress.credited(), ignition.player(),
                    0L, false, "a credit for this beacon is already in flight"));
        }
        if (closed.get()) {
            pending.remove(id, fresh);
            fresh.complete(new GameplayTypes.CreditResult(GameplayTypes.CreditStatus.REFUSED_SESSION,
                    progress.credited(), ignition.player(), 0L, false, "ledger closed"));
            return fresh;
        }
        // 同一台的重试沿用首次事件，写入已落盘但回执失败时也保持完全相同的载荷。
        GameplayTypes.VerifiedIgnition retained;
        synchronized (retryable) { retained = retryable.remove(id); }
        var accepted = retained == null ? ignition : retained;
        Boolean known = hotMembership.get(id);
        CompletionStage<Boolean> gate = known != null
                ? CompletableFuture.completedFuture(known)
                : requireCredited(id);
        gate.thenComposeAsync(credited -> {
            if (closed.get()) return CompletableFuture.<Void>completedFuture(null);
            if (credited) {
                forgetRetry(id);
                fresh.complete(new GameplayTypes.CreditResult(GameplayTypes.CreditStatus.ALREADY_COMMITTED,
                        progress.credited(), ignition.player(), 0L, true, "already credited on disk"));
                return CompletableFuture.<Void>completedFuture(null);
            }
            String eventKey = eventKey(id);
            Map<String, String> fields = new java.util.LinkedHashMap<>();
            fields.put("wallId", wallId);
            fields.put("ordinal", Long.toString(id.ordinal()));
            fields.put("player", accepted.player().toString());
            fields.put("tool", accepted.tool());
            fields.put("gameTime", Long.toString(accepted.gameTime()));
            fields.put("pitX", Integer.toString(accepted.pitFeet().x()));
            fields.put("pitY", Integer.toString(accepted.pitFeet().y()));
            fields.put("pitZ", Integer.toString(accepted.pitFeet().z()));
            DurableLog.Entry entry = new DurableLog.Entry(eventKey,
                    HistoryTypes.Kind.BEACON_CREDIT.name(), 1, fields);
            return journal.append(entry).thenAcceptAsync(receipt -> {
                if (closed.get()) return;
                // The durable receipt is the only thing that increments the count.
                long creditedCount = progress.credited() + 1L;
                rememberMembership(id, true);
                forgetRetry(id);
                progress = new GameplayTypes.BeaconProgress(creditedCount, progress.pendingUnknown(),
                        progress.targetCount(), progress.degraded(), progress.ready());
                fresh.complete(new GameplayTypes.CreditResult(GameplayTypes.CreditStatus.COMMITTED,
                        creditedCount, ignition.player(), receipt.sequence(), true, "committed"));
            }, serverOwner);
        }, serverOwner).exceptionally(failure -> {
            synchronized (retryable) {
                if (closed.get()) return null;
                retryable.putIfAbsent(id, accepted);
                pendingError = failure.getMessage();
            }
            fresh.complete(new GameplayTypes.CreditResult(GameplayTypes.CreditStatus.DEFERRED_IO,
                    progress.credited(), ignition.player(), 0L, false,
                    "durable append failed: " + failure.getMessage()));
            return null;
        }).whenComplete((ignored, failure) -> pending.remove(id, fresh));
        return fresh;
    }

    /** 每次最多重试一台；调用方按服务端刻节流，失败项回到队尾。 */
    public void retryPending() {
        GameplayTypes.VerifiedIgnition ignition;
        synchronized (retryable) {
            if (closed.get() || retryable.isEmpty()) return;
            var first = retryable.entrySet().iterator();
            ignition = first.next().getValue();
            first.remove();
            if (pending.containsKey(ignition.id())) {
                retryable.put(ignition.id(), ignition);
                return;
            }
        }
        credit(ignition);
    }

    private void forgetRetry(BeaconId id) {
        synchronized (retryable) {
            retryable.remove(id);
            if (retryable.isEmpty()) pendingError = null;
        }
    }

    private void rememberMembership(BeaconId id, boolean credited) {
        synchronized (hotMembership) {
            if (hotMembership.size() >= MAX_HOT_ENTRIES && !hotMembership.containsKey(id)) {
                // 在途和待补记的负缓存保留到回执结案，其余旧成员可从永久历史重读。
                for (var candidate : hotMembership.keySet()) {
                    synchronized (retryable) {
                        if (pending.containsKey(candidate) || retryable.containsKey(candidate)) continue;
                    }
                    hotMembership.remove(candidate);
                    break;
                }
            }
            hotMembership.put(id, credited);
        }
    }

    private String eventKey(BeaconId id) {
        return "beacon/" + id.wallId() + "/" + id.ordinal();
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        for (CompletableFuture<GameplayTypes.CreditResult> view : pending.values()) {
            view.complete(new GameplayTypes.CreditResult(GameplayTypes.CreditStatus.REFUSED_SESSION,
                    progress.credited(), session, 0L, false, "ledger closed"));
        }
        pending.clear();
        synchronized (retryable) { retryable.clear(); }
        membershipReads.values().forEach(read -> read.completeExceptionally(new IllegalStateException("烽火台账已关闭")));
        membershipReads.clear();
    }
}
