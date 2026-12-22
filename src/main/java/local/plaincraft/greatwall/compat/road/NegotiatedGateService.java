package local.plaincraft.greatwall.compat.road;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.geometry.Projection;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import local.plaincraft.greatwall.model.PlanLease;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes;
import local.plaincraft.greatwall.model.WallTypes.BreakInterval;
import local.plaincraft.greatwall.model.WallTypes.BreakScope;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.model.WallTypes.Frame;
import local.plaincraft.greatwall.model.WallTypes.GateId;
import local.plaincraft.greatwall.model.WallTypes.GeometryWindow;
import local.plaincraft.greatwall.model.WallTypes.PlanWindow;
import local.plaincraft.greatwall.model.WallTypes.Point2q;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.Priority;
import local.plaincraft.greatwall.model.WallTypes.RealizationCell;
import local.plaincraft.greatwall.model.WallTypes.SegmentGeometry;
import local.plaincraft.greatwall.model.WallTypes.SegmentPlan;
import local.plaincraft.greatwall.model.WallTypes.SiteKind;
import local.plaincraft.greatwall.model.WallTypes.SiteRecord;
import local.plaincraft.greatwall.model.WallTypes.WorldRecipe;
import local.plaincraft.greatwall.persistence.GateLedger;
import local.plaincraft.greatwall.planning.PlannerScheduler;

/**
 * 保留的门洞协商服务，生产道路当前在长城群系范围停铺，不主动调用此入口。
 * 显式请求会先在交墙点前后 192 格内复用合法门，再按固定候选顺序校验并冻结新门。
 * 服务关闭时释放规划租约和调用方异步结果，已冻结的永久门由台账保留。
 */
public final class NegotiatedGateService implements AutoCloseable {

    /** 一段墙的弧长（Q8）：2048 块 × 256。 */
    private static final long SEGMENT_LEN_Q8 = 2048L * 256L;
    /** 每个协商单元长 128 格，弧长使用 Q8 定点数。 */
    private static final long CELL_LEN_Q8 = 128L * 256L;
    /** 交点前后各 192 格的复用窗口，弧长使用 Q8 定点数。 */
    private static final long REUSE_WINDOW_S_Q8 = 192L * 256L;
    /** 有效门之间至少间隔 64 格，弧长使用 Q8 定点数。 */
    private static final long MIN_GATE_GAP_S_Q8 = 64L * 256L;
    /** 候选 SQ8 依序偏移：0, ±16, ±32, ±48 块。 */
    private static final long[] CANDIDATE_OFFSET_BLOCKS = {0L, -16L, 16L, -32L, 32L, -48L, 48L};
    /** 固定孔径：4 宽 × 5 高。 */
    private static final int APERTURE_WIDTH = 4;
    private static final int APERTURE_HEIGHT = 5;
    private static final Set<String> STATUSES =
            Set.of("REUSED", "FROZEN_PENDING", "READY", "PROTECTED_GAP", "CANCELLED");

    /** 协商请求，复制接驳点和完整批次道路标识，拒绝空会话、道路标识及端点。 */
    public record Request(UUID session, String roadId, long topologyRevision,
            Point3i from, Point3i to, List<RoadTypes.Approach> completeApproaches,
            List<String> completeBatchRoadIds) {
        public Request {
            Objects.requireNonNull(session, "session");
            Objects.requireNonNull(roadId, "roadId");
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(to, "to");
            completeApproaches = deepCopyApproaches(completeApproaches);
            completeBatchRoadIds =
                    List.copyOf(Objects.requireNonNull(completeBatchRoadIds, "completeBatchRoadIds"));
        }

        private static List<RoadTypes.Approach> deepCopyApproaches(List<RoadTypes.Approach> in) {
            Objects.requireNonNull(in, "completeApproaches");
            List<RoadTypes.Approach> copy = new ArrayList<>(in.size());
            for (RoadTypes.Approach a : in) {
                Objects.requireNonNull(a, "approach");
                copy.add(new RoadTypes.Approach(a.roadId(), List.copyOf(a.points())));
            }
            return List.copyOf(copy);
        }
    }

    /** 协商结果，状态仅允许 REUSED、FROZEN_PENDING、READY、PROTECTED_GAP、CANCELLED。 */
    public record Result(Optional<RoadTypes.GateRecord> gate, String status,
            List<String> rejectionReasons) {
        public Result {
            gate = gate == null ? Optional.empty()
                    : gate.map(RoadTypes.GateRecord::snapshot);
            status = Objects.requireNonNull(status, "status");
            if (!STATUSES.contains(status)) {
                throw new IllegalArgumentException("unknown status: " + status);
            }
            rejectionReasons =
                    List.copyOf(Objects.requireNonNull(rejectionReasons, "rejectionReasons"));
        }
    }

    private final WorldServices services;
    private final PlannerScheduler planner;
    private final GateLedger ledger;
    private final WallArchBackfill backfill;

    private final ConcurrentHashMap<UUID, PlanLease<?>> leases = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, CompletableFuture<Result>> callerFutures =
            new ConcurrentHashMap<>();
    /** 归属区块到已实现单元的待确认关联，准备阶段仅登记，实际写入后再确认。 */
    private final ConcurrentHashMap<ChunkKey, RealizationCell> pendingAssociations =
            new ConcurrentHashMap<>();
    private volatile boolean closed;

    public NegotiatedGateService(WorldServices services, PlannerScheduler planner,
            GateLedger ledger, WallArchBackfill backfill) {
        this.services = Objects.requireNonNull(services, "services");
        this.planner = Objects.requireNonNull(planner, "planner");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.backfill = Objects.requireNonNull(backfill, "backfill");
    }

    /**
     * 显式提交一次协商请求，并在世界生成锁外异步获取规划窗口。
     * 服务关闭时，尚未完成的调用以 CANCELLED 状态结束。
     */
    public CompletionStage<Result> request(Request request) {
        Objects.requireNonNull(request, "request");
        validateRequest(request);

        ChunkKey anchor = anchorChunk(request);
        PlanLease<PlanWindow> lease =
                planner.requireWindow(anchor, windowMargin(request), Priority.ROAD);
        UUID leaseId = lease.id();
        leases.put(leaseId, lease);

        CompletableFuture<Result> out = new CompletableFuture<>();
        UUID callId = UUID.randomUUID();
        callerFutures.put(callId, out);

        lease.future().thenCompose(window -> decide(request, window))
                .whenComplete((result, err) -> {
                    releaseLease(leaseId);
                    callerFutures.remove(callId);
                    if (err != null) {
                        out.completeExceptionally(err);
                    } else {
                        out.complete(result);
                    }
                });
        return out;
    }

    /**
     * 取交点所属的 128 格单元中心，再按 0、±16、±32、±48 格偏移枚举候选。
     * 结果只保留 [0, terminal) 内的 Q8 弧长，候选顺序与区块就绪顺序无关。
     */
    public List<Long> candidateSQ8(long crossingSQ8, PlanWindow plans) {
        Objects.requireNonNull(plans, "plans");
        long cell = Math.floorDiv(crossingSQ8, CELL_LEN_Q8);
        long center = (cell * 128L + 64L) * 256L;
        long terminal = terminalSQ8(plans);
        List<Long> out = new ArrayList<>(CANDIDATE_OFFSET_BLOCKS.length);
        for (long offsetBlocks : CANDIDATE_OFFSET_BLOCKS) {
            long s = Math.addExact(center, Math.multiplyExact(offsetBlocks, 256L));
            if (s < 0L || s >= terminal) {
                continue;
            }
            out.add(s);
        }
        return List.copyOf(out);
    }

    /**
     * 区块已有地形与实现证据后登记待确认关联。
     * 台账确认须等待归属区块实际写入成功并核对证明，准备阶段不作确认。
     */
    public CompletionStage<Void> onChunkPrepared(ChunkKey owner, RealizationCell realization) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(realization, "realization");
        if (closed) {
            return CompletableFuture.failedFuture(
                    new WallFailure(WallTypes.FailureCode.CLOSED, "NegotiatedGateService closed"));
        }
        pendingAssociations.put(owner, realization);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        // 释放本服务持有的规划租约，共享规划计算由调度器继续管理。
        for (PlanLease<?> lease : leases.values()) {
            lease.close();
        }
        leases.clear();
        // 结束调用方的异步结果，阻止未提交请求在关闭后继续发布。
        for (CompletableFuture<Result> future : callerFutures.values()) {
            future.complete(new Result(Optional.empty(), "CANCELLED",
                    List.of("NegotiatedGateService closed")));
        }
        callerFutures.clear();
        pendingAssociations.clear();
        // 永久门的台账和回填状态继续保留。
    }

    // ------------------------------------------------------------------
    // 私有实现
    // ------------------------------------------------------------------

    private void validateRequest(Request request) {
        if (closed) {
            throw new WallFailure(WallTypes.FailureCode.CLOSED, "NegotiatedGateService closed");
        }
        int dx = Math.abs(Math.subtractExact(request.from().x(), request.to().x()));
        int dz = Math.abs(Math.subtractExact(request.from().z(), request.to().z()));
        if (dx > 2048 || dz > 2048) {
            throw new IllegalArgumentException("request domain exceeds 2048x2048");
        }
    }

    private ChunkKey anchorChunk(Request request) {
        WorldRecipe recipe = services.recipe();
        int mx = (request.from().x() + request.to().x()) / 2;
        int mz = (request.from().z() + request.to().z()) / 2;
        return new ChunkKey(recipe.dimension(), FixedMath.chunk(mx), FixedMath.chunk(mz));
    }

    private int windowMargin(Request request) {
        int corridor = services.recipe().config().corridorHalfWidth();
        return Math.min(512, Math.max(0, corridor + 4));
    }

    private void releaseLease(UUID leaseId) {
        PlanLease<?> lease = leases.remove(leaseId);
        if (lease != null) {
            lease.close();
        }
    }

    private CompletionStage<Result> decide(Request request, PlanWindow window) {
        GeometryWindow geo = buildWindow(window);
        Optional<Long> crossing = firstCrossing(request, geo);
        if (crossing.isEmpty()) {
            return completed(new Result(Optional.empty(), "PROTECTED_GAP",
                    List.of("no wall crossing in projection window")));
        }
        long terminal = terminalSQ8(window);
        if (crossing.get() >= terminal) {
            return completed(new Result(Optional.empty(), "PROTECTED_GAP",
                    List.of("crossing S=" + crossing.get() + " at or beyond terminal S=" + terminal)));
        }
        Optional<RoadTypes.GateRecord> reusable = findReusable(crossing.get(), request);
        if (reusable.isPresent()) {
            return completed(new Result(reusable, "REUSED", List.of()));
        }
        List<Long> candidates = candidateSQ8(crossing.get(), window);
        List<String> reasons = new ArrayList<>();
        for (long candidateS : candidates) {
            List<String> rs = validateCandidate(candidateS, window, request);
            if (rs.isEmpty()) {
                return negotiate(candidateS, request);
            }
            for (String r : rs) {
                reasons.add("candidate S=" + candidateS + ": " + r);
            }
        }
        return completed(new Result(Optional.empty(), "PROTECTED_GAP", List.copyOf(reasons)));
    }

    private GeometryWindow buildWindow(PlanWindow window) {
        List<SegmentGeometry> segments = new ArrayList<>();
        List<WallTypes.PrefixSummary> prefixes = new ArrayList<>();
        for (SegmentPlan plan : window.plans()) {
            segments.add(plan.geometry());
            prefixes.add(plan.prefix());
        }
        return new GeometryWindow(List.copyOf(segments), List.copyOf(prefixes));
    }

    private Optional<Long> firstCrossing(Request request, GeometryWindow geo) {
        try {
            long a = Projection.nearest(request.from().x(), request.from().z(), geo).globalSQ8();
            long b = Projection.nearest(request.to().x(), request.to().z(), geo).globalSQ8();
            return Optional.of(Math.min(a, b));
        } catch (WallFailure e) {
            // 无投影边：道路未交墙，不凭两端横跨判穿墙。
            return Optional.empty();
        }
    }

    private long terminalSQ8(PlanWindow window) {
        long terminal = Long.MAX_VALUE;
        for (SegmentPlan plan : window.plans()) {
            Optional<WallTypes.Terminal> t = plan.prefix().terminal();
            if (t.isPresent()) {
                long s = Math.addExact(
                        Math.multiplyExact(t.get().segment(), SEGMENT_LEN_Q8), t.get().localSQ8());
                terminal = Math.min(terminal, s);
            }
        }
        return terminal;
    }

    private Optional<RoadTypes.GateRecord> findReusable(long crossingS, Request request) {
        List<RoadTypes.GateRecord> reusable = new ArrayList<>();
        for (RoadTypes.GateRecord record : ledger.activeSnapshot().values()) {
            if (!isCommitted(record.state())) {
                continue;
            }
            long delta = Math.abs(record.contract().globalSQ8() - crossingS);
            if (delta <= REUSE_WINDOW_S_Q8) {
                reusable.add(record);
            }
        }
        reusable.sort(Comparator
                .comparingLong((RoadTypes.GateRecord r) ->
                        Math.abs(r.contract().globalSQ8() - crossingS))
                .thenComparing(r -> r.contract().id().wallId())
                .thenComparing(r -> r.contract().id().namespace())
                .thenComparingLong(r -> r.contract().id().ordinal()));
        for (RoadTypes.GateRecord record : reusable) {
            if (envelopeFits(record, request)) {
                return Optional.of(record);
            }
        }
        return Optional.empty();
    }

    /** 核对约定孔径至少为 4×5，及道路较低端点地面与门地面的高度差。 */
    private boolean envelopeFits(RoadTypes.GateRecord record, Request request) {
        if (record.contract().apertureWidth() < APERTURE_WIDTH
                || record.contract().apertureHeight() < APERTURE_HEIGHT) {
            return false;
        }
        int roadGround = Math.min(request.from().y(), request.to().y());
        int halfHeight = record.contract().apertureHeight() / 2;
        return Math.abs(roadGround - record.contract().groundY()) <= halfHeight;
    }

    private List<String> validateCandidate(long candidateS, PlanWindow window, Request request) {
        List<String> reasons = new ArrayList<>();
        // 排除计划断口和实际断口。
        for (SegmentPlan plan : window.plans()) {
            for (BreakInterval breakInterval : plan.stations().breaks()) {
                if (breakInterval.range().fromQ8() <= candidateS
                        && candidateS < breakInterval.range().toQ8()
                        && (breakInterval.scope() == BreakScope.PLANNED
                                || breakInterval.scope() == BreakScope.REALIZED)) {
                    reasons.add("falls in " + breakInterval.scope() + " break "
                            + breakInterval.reason());
                }
            }
        }
        // 排除水门、关堡和敌楼的保护占地。
        for (SegmentPlan plan : window.plans()) {
            for (SiteRecord site : plan.sites()) {
                SiteKind kind = site.id().kind();
                if (local.plaincraft.greatwall.component.ImportedSiteGeometry.enabled(services.recipe())
                        && site.state()==local.plaincraft.greatwall.model.WallTypes.SiteState.PLANNED
                        && (kind==SiteKind.GATE||kind==SiteKind.FORT||kind==SiteKind.ENEMY_TOWER||kind==SiteKind.BEACON)) {
                    // 实物楼旁的墙线会正交接引，旧轴线上的道路门不能裁穿楼体或接引段。
                    if(Math.abs(site.globalSQ8()-candidateS)<=local.plaincraft.greatwall.component.ImportedSiteGeometry.reach(site.id())*256L)
                        reasons.add("within imported building approach "+site.id());
                    continue;
                }
                if (kind == SiteKind.WATER_GATE || kind == SiteKind.FORT
                        || kind == SiteKind.ENEMY_TOWER) {
                    long delta = Math.abs(site.globalSQ8() - candidateS);
                    if (delta < MIN_GATE_GAP_S_Q8) {
                        reasons.add("within protected footprint of " + kind + " " + site.id());
                    }
                }
            }
        }
        // 与其他有效门至少间隔 64 格。
        for (RoadTypes.GateRecord record : ledger.activeSnapshot().values()) {
            if (!isCommitted(record.state())) {
                continue;
            }
            long delta = Math.abs(record.contract().globalSQ8() - candidateS);
            if (delta < MIN_GATE_GAP_S_Q8) {
                reasons.add("within 64S of gate " + record.contract().id());
            }
        }
        // 固定孔径为 4×5，地面取道路端点的较低高度。
        // 占地由上方站点和已有门间距约束核验，此处不另行采样高度。
        return reasons;
    }

    private CompletionStage<Result> negotiate(long candidateS, Request request) {
        RoadTypes.GateContract contract = buildContract(candidateS, request);
        return ledger
                .propose(contract, request.completeApproaches(), request.completeBatchRoadIds(),
                        request.topologyRevision())
                // 冻结提议返回的版本，台账提交提议后版本已递增。
                // 并发提议若已更新该门，冻结操作按版本冲突拒绝。

                .thenCompose(proposed -> ledger.freeze(proposed.contract().id(),
                        proposed.revision()))
                .thenCompose(frozen -> {
                    if (!isCommitted(frozen.state())) {
                        return completed(new Result(Optional.of(frozen), "PROTECTED_GAP",
                                List.of("gate " + frozen.contract().id()
                                        + " could not freeze: " + frozen.state())));
                    }
                    return backfill.prepare(frozen).handle((v, err) -> {
                        if (err != null) {
                            // 回填预检失败时保留永久门，并返回待回填状态。
                            return new Result(Optional.of(frozen), "FROZEN_PENDING",
                                    List.of("backfill prepare failed: " + err.getMessage()));
                        }
                        boolean ready = allChunksMeasured(frozen);
                        return new Result(Optional.of(frozen),
                                ready ? "READY" : "FROZEN_PENDING", List.of());
                    });
                });
    }

    private RoadTypes.GateContract buildContract(long candidateS, Request request) {
        WorldRecipe recipe = services.recipe();
        long cell = Math.floorDiv(candidateS, CELL_LEN_Q8);
        GateId id = new GateId(recipe.wallId(), "negotiated", cell);
        Point2q center = centerAt(candidateS, recipe);
        int groundY = Math.min(request.from().y(), request.to().y());
        Frame frame = new Frame(center, recipe.axis().exQ30(), recipe.axis().ezQ30(), groundY, false);
        List<ChunkKey> affected = affectedChunks(center, recipe.dimension());
        String hash = DeterministicHash.sha256(canonicalContract(id, candidateS, frame, groundY));
        return new RoadTypes.GateContract(id, candidateS, frame, groundY, APERTURE_WIDTH,
                APERTURE_HEIGHT, affected, hash);
    }

    private Point2q centerAt(long s, WorldRecipe recipe) {
        WallTypes.Axis axis = recipe.axis();
        long ox = Math.multiplyExact(axis.origin().x(), 256L);
        long oz = Math.multiplyExact(axis.origin().z(), 256L);
        long dx = FixedMath.mulDiv(axis.exQ30(), s, 1L << 30);
        long dz = FixedMath.mulDiv(axis.ezQ30(), s, 1L << 30);
        return new Point2q(Math.addExact(ox, dx), Math.addExact(oz, dz));
    }

    private List<ChunkKey> affectedChunks(Point2q center, String dimension) {
        int cx = FixedMath.floorBlock(center.xQ8());
        int cz = FixedMath.floorBlock(center.zQ8());
        int x0 = FixedMath.chunk(cx - 2);
        int x1 = FixedMath.chunk(cx + 2);
        int z0 = FixedMath.chunk(cz - 2);
        int z1 = FixedMath.chunk(cz + 2);
        List<ChunkKey> out = new ArrayList<>();
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                out.add(new ChunkKey(dimension, x, z));
            }
        }
        return List.copyOf(out);
    }

    private byte[] canonicalContract(GateId id, long s, Frame frame, int groundY) {
        return Long.toString(DeterministicHash.fields(id.ordinal(), "negotiated-contract",
                s, frame.center().xQ8(), frame.center().zQ8(), frame.walkY(), groundY))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private boolean isCommitted(RoadTypes.GateState state) {
        return state == RoadTypes.GateState.FROZEN
                || state == RoadTypes.GateState.PENDING_CHUNKS
                || state == RoadTypes.GateState.APPLIED;
    }

    private boolean allChunksMeasured(RoadTypes.GateRecord frozen) {
        for (Map.Entry<ChunkKey, RoadTypes.ChunkProgress> e : frozen.progress().entrySet()) {
            if (e.getValue().state() != RoadTypes.ChunkGateState.ACKED) {
                return false;
            }
        }
        return true;
    }

    private static <T> CompletionStage<T> completed(T value) {
        return CompletableFuture.completedFuture(value);
    }
}
