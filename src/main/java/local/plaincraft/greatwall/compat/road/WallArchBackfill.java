package local.plaincraft.greatwall.compat.road;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import local.plaincraft.greatwall.generation.OwnershipGuard;
import local.plaincraft.greatwall.generation.WholeStructureRemoval;
import local.plaincraft.greatwall.model.WallTypes.BlockProof;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.model.WallTypes.ChunkWritePlan;
import local.plaincraft.greatwall.model.WallTypes.GateId;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.SiteId;
import local.plaincraft.greatwall.model.WallTypes.SiteKind;
import local.plaincraft.greatwall.model.WallTypes.VoxelIntent;
import local.plaincraft.greatwall.model.WallTypes.WriteMetadata;
import local.plaincraft.greatwall.model.WallTypes.WriteMode;
import local.plaincraft.greatwall.persistence.GateLedger;
import net.minecraft.server.level.ServerLevel;

/** 用已持久化的长城施工凭证补建门洞。只有已加载、归属和现状均相符的区块才能确认。 */
public final class WallArchBackfill implements AutoCloseable {
    /** 每次补建最多写入的方块数。 */
    public static final int MAX_BLOCKS_PER_CALL = 512;

    /** 只读已持久化的计划。后台读取时严禁访问世界。 */
    @FunctionalInterface
    public interface DurablePlans {
        Optional<ChunkWritePlan> read(ChunkKey owner) throws Exception;
    }

    private final ServerLevel level;
    private final GateLedger gates;
    private final Executor io;
    private final DurablePlans durable;
    private final ConcurrentHashMap<GateId, List<ChunkWritePlan>> prepared = new ConcurrentHashMap<>();
    /** 缺少门洞凭据或尚未加载的区块，等待下轮复核。 */
    private final ConcurrentHashMap<GateId, List<ChunkKey>> pending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<GateId, Integer> cursors = new ConcurrentHashMap<>();
    private record Receipt(GateId gate, ChunkKey owner) {}
    private final java.util.Set<Receipt> writing = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    public WallArchBackfill(ServerLevel level, GateLedger gates) {
        this(level, gates, Runnable::run, owner -> Optional.empty());
    }

    public WallArchBackfill(ServerLevel level, GateLedger gates, Executor io, DurablePlans durable) {
        this.level = Objects.requireNonNull(level, "level");
        this.gates = Objects.requireNonNull(gates, "gates");
        this.io = Objects.requireNonNull(io, "io");
        this.durable = Objects.requireNonNull(durable, "durable");
    }

    /** 先读各区块的施工证据，再由服务端线程核验。任一列发生冲突时整门中止。 */
    public CompletionStage<Void> prepare(RoadTypes.GateRecord frozen) {
        Objects.requireNonNull(frozen, "frozen");
        if (closed) return CompletableFuture.failedFuture(new IllegalStateException("backfill is closed"));
        if (frozen.state() != RoadTypes.GateState.FROZEN && frozen.state() != RoadTypes.GateState.PENDING_CHUNKS) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "only a frozen gate can be prepared, found " + frozen.state()));
        }
        var contract = frozen.contract();
        var affected = sortedAffected(contract.affected());
        return CompletableFuture.supplyAsync(() -> {
            var plans = new LinkedHashMap<ChunkKey, ChunkWritePlan>();
            for (ChunkKey owner : affected) {
                try {
                    durable.read(owner).ifPresent(plan -> plans.put(owner, plan));
                } catch (Exception failure) {
                    throw new java.util.concurrent.CompletionException(failure);
                }
            }
            return plans;
        }, io).thenComposeAsync(read -> {
            // 只有服务端线程能核验方块与方块实体，执行器拒绝请求时把失败交回调用方。
            var result = new CompletableFuture<Void>();
            var server = level.getServer();
            Runnable verifyOnOwner = () -> {
                try {
                    if (closed) throw new IllegalStateException("backfill is closed");
                    buildPlans(frozen, affected, read);
                    result.complete(null);
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                }
            };
            try {
                if (server.isSameThread()) verifyOnOwner.run();
                else server.execute(verifyOnOwner);
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
            return result;
        }, io);
    }

    private void buildPlans(RoadTypes.GateRecord frozen, List<ChunkKey> affected,
                            Map<ChunkKey, ChunkWritePlan> read) {
        var id = frozen.contract().id();
        var siteId = gateSite(id);
        var sanctuaries = WholeStructureRemoval.sanctuaries(level);
        List<ChunkWritePlan> plans = new ArrayList<>();
        List<ChunkKey> stillPending = new ArrayList<>();
        for (ChunkKey owner : affected) {
            var durablePlan = read.get(owner);
            if (durablePlan == null) {
                stillPending.add(owner);
                continue;
            }
            var arch = extractArch(durablePlan, siteId, frozen.contract().hash(), frozen.revision());
            if (arch == null) {
                // 没有属于本门的写入证据，保留待确认状态。
                stillPending.add(owner);
                continue;
            }
            for (var voxel : arch.voxels()) {
                if (sanctuaries.contains(voxel.pos().x(), voxel.pos().z())) {
                    throw new IllegalStateException("门洞补建与巨构保护范围相交 " + voxel.pos());
                }
            }
            var chunk = level.getChunkSource().getChunkNow(owner.x(), owner.z());
            if (chunk == null) {
                stillPending.add(owner);
                continue;
            }
            var context = new OwnershipGuard.Context(
                    new local.plaincraft.greatwall.model.WallTypes.DimensionBounds(
                            level.getMinBuildHeight(), level.getMaxBuildHeight(), 29_999_000),
                    true, true, true, true);
            for (BlockProof proof : arch.proofs()) {
                var blockPos = new net.minecraft.core.BlockPos(proof.pos().x(), proof.pos().y(), proof.pos().z());
                var state = chunk.getBlockState(blockPos);
                String current = local.plaincraft.greatwall.terrain.BlockCatalog.token(
                        state, chunk.getBlockEntity(blockPos) != null);
                var decision = OwnershipGuard.decide(WriteMode.GATE_BACKFILL, owner, proof.pos(),
                        current, chunk.getBlockEntity(blockPos) != null, proof, false, context);
                if (decision != local.plaincraft.greatwall.model.WallTypes.WriteDecision.WRITE
                        && decision != local.plaincraft.greatwall.model.WallTypes.WriteDecision.ALREADY_TARGET) {
                    throw new IllegalStateException("gate " + id.ordinal()
                            + " conflicts on " + proof.pos() + " before any write: " + decision);
                }
            }
            plans.add(arch);
        }
        if (plans.isEmpty() && stillPending.isEmpty()) {
            prepared.remove(id);
            pending.remove(id);
            return;
        }
        if (plans.isEmpty()) {
            prepared.remove(id);
            pending.put(id, List.copyOf(stillPending));
            return;
        }
        prepared.put(id, List.copyOf(plans));
        pending.put(id, List.copyOf(stillPending));
        cursors.putIfAbsent(id, 0);
    }

    /** 按门洞构件标识提取原计划，缺少本门证据时返回空值。 */
    private ChunkWritePlan extractArch(ChunkWritePlan durable, SiteId gate, String coverageHash, long revision) {
        List<VoxelIntent> voxels = new ArrayList<>();
        for (VoxelIntent voxel : durable.voxels()) {
            if (voxel.component().equals(gate)) voxels.add(voxel);
        }
        if (voxels.isEmpty()) return null;
        var wanted = new java.util.HashSet<Point3i>();
        for (VoxelIntent voxel : voxels) wanted.add(voxel.pos());
        List<BlockProof> proofs = new ArrayList<>();
        Map<Point3i, BlockProof> byPos = new HashMap<>();
        for (BlockProof proof : durable.proofs()) byPos.put(proof.pos(), proof);
        for (Point3i pos : wanted) {
            BlockProof proof = byPos.get(pos);
            if (proof == null) {
                throw new IllegalStateException("durable proof is missing a gate voxel at " + pos);
            }
            proofs.add(proof);
        }
        proofs.sort(Comparator.comparingInt((BlockProof p) -> p.pos().y())
                .thenComparingInt(p -> p.pos().z()).thenComparingInt(p -> p.pos().x()));
        voxels.sort(Comparator.comparingInt((VoxelIntent v) -> v.pos().y())
                .thenComparingInt(v -> v.pos().z()).thenComparingInt(v -> v.pos().x()));
        var metadata = new WriteMetadata(coverageHash, revision, List.of(), Map.of());
        var plan = new ChunkWritePlan(durable.owner(), durable.recipeHash(), durable.inputHash(),
                voxels, proofs, List.of(), List.of(), List.of(), List.of(), metadata, "0".repeat(64));
        // 沿用存储端的规范摘要。
        String hash = local.plaincraft.greatwall.geometry.CanonicalCodec.writePlanHash(plan);
        return new ChunkWritePlan(plan.owner(), plan.recipeHash(), plan.inputHash(), plan.voxels(),
                plan.proofs(), plan.blockEntities(), plan.postprocess(), plan.fluidTicks(),
                plan.walkwayFeet(), plan.metadata(), hash);
    }

    /** 计划中每个目标均已落地才登记。异步写盘失败时下轮重新核对并补交。 */
    private boolean confirmApplied(GateId id, ChunkWritePlan plan) {
        var receipt = new Receipt(id, plan.owner());
        if (!writing.add(receipt)) return false;
        var saved = gates.confirmApplied(id, plan.owner(), plan.metadata().coverageHash(), plan.voxels().size())
                .toCompletableFuture();
        saved.whenComplete((record, error) -> {
            writing.remove(receipt);
            if (error != null) local.plaincraft.greatwall.GreatWallMod.LOGGER.warn(
                    "门洞 {} 区块 {} 完工回执写入失败，等待重试", id, plan.owner(), error);
        });
        return saved.isDone() && !saved.isCompletedExceptionally();
    }

    private static SiteId gateSite(GateId id) {
        return new SiteId(id.wallId(), SiteKind.GATE, id.ordinal());
    }

    private static List<ChunkKey> sortedAffected(List<ChunkKey> affected) {
        var sorted = new ArrayList<>(affected);
        sorted.sort(Comparator.comparingInt(ChunkKey::x).thenComparingInt(ChunkKey::z));
        return sorted;
    }

    /** 在已加载区块内按方块预算补建。 */
    public RoadTypes.BackfillResult applyLoaded(GateId id, int blockBudget) {
        Objects.requireNonNull(id, "id");
        if (closed) return new RoadTypes.BackfillResult(id, 0, 0, List.of(), false);
        if (blockBudget < 1 || blockBudget > MAX_BLOCKS_PER_CALL) {
            throw new IllegalArgumentException("blockBudget 1.." + MAX_BLOCKS_PER_CALL + " required");
        }
        if (!level.getServer().isSameThread()) {
            throw new IllegalStateException("applyLoaded requires the server owner");
        }
        List<ChunkWritePlan> plans = prepared.get(id);
        if (plans == null) {
            int waiting = pending.getOrDefault(id, List.of()).size();
            return new RoadTypes.BackfillResult(id, 0, waiting, List.of(), false);
        }
        int cursor = cursors.getOrDefault(id, 0);
        int written = 0;
        int pendingChunks = 0;
        List<Point3i> conflicts = new ArrayList<>();
        // 预算用完后换一个区块起步，避免队首独占施工时段。
        for (int step = 0; step < plans.size(); step++) {
            ChunkWritePlan plan = plans.get((cursor + step) % plans.size());
            var record = gates.find(id).orElse(null);
            if (record == null) {
                pendingChunks++;
                continue;
            }
            var progress = record.progress().get(plan.owner());
            if (progress != null && progress.state() == RoadTypes.ChunkGateState.ACKED
                    && progress.inputHash().equals(plan.metadata().coverageHash())) continue;
            if (!record.contract().hash().equals(plan.metadata().coverageHash())
                    || !record.contract().affected().contains(plan.owner())
                    || (record.state() != RoadTypes.GateState.FROZEN && record.state() != RoadTypes.GateState.PENDING_CHUNKS)) {
                pendingChunks++;
                continue;
            }
            var chunk = level.getChunkSource().getChunkNow(plan.owner().x(), plan.owner().z());
            if (chunk == null) {
                pendingChunks++;
                continue;
            }
            // 已加载区块直接更新。预核后现场仍可能变化，写前再次确认方块归属。
            var proofsByPos = new HashMap<Point3i, BlockProof>();
            for (BlockProof proof : plan.proofs()) proofsByPos.put(proof.pos(), proof);
            var context = new OwnershipGuard.Context(
                    new local.plaincraft.greatwall.model.WallTypes.DimensionBounds(
                            level.getMinBuildHeight(), level.getMaxBuildHeight(), 29_999_000),
                    true, true, true, true);
            int priorConflicts = conflicts.size();
            for (VoxelIntent voxel : plan.voxels()) {
                if (voxel.kind() == local.plaincraft.greatwall.model.WallTypes.IntentKind.KEEP) continue;
                Point3i p = voxel.pos();
                if (Math.floorDiv(p.x(), 16) != plan.owner().x() || Math.floorDiv(p.z(), 16) != plan.owner().z()) {
                    conflicts.add(p);
                    continue;
                }
                var pos = new net.minecraft.core.BlockPos(p.x(), p.y(), p.z());
                try {
                    var target = local.plaincraft.greatwall.terrain.BlockCatalog.resolveState(voxel.state());
                    var current = chunk.getBlockState(pos);
                    if (current == target) continue;
                    // 余下方块可能早已就位。只有碰到实际待写的方块才延期，避免把半座门洞报成完工。
                    if (written >= blockBudget) {
                        cursors.put(id, (cursor + step + 1) % plans.size());
                        pendingChunks += plans.size() - step;
                        pendingChunks += pending.getOrDefault(id, List.of()).size();
                        return new RoadTypes.BackfillResult(id, written, pendingChunks, conflicts, false);
                    }
                    BlockProof proof = proofsByPos.get(p);
                    if (proof == null) { conflicts.add(p); continue; }
                    var decision = OwnershipGuard.decide(WriteMode.GATE_BACKFILL, plan.owner(), p,
                            local.plaincraft.greatwall.terrain.BlockCatalog.token(
                                    current, chunk.getBlockEntity(pos) != null),
                            chunk.getBlockEntity(pos) != null, proof, false, context);
                    if (decision != local.plaincraft.greatwall.model.WallTypes.WriteDecision.WRITE
                            && decision != local.plaincraft.greatwall.model.WallTypes.WriteDecision.ALREADY_TARGET) {
                        conflicts.add(p);
                        continue;
                    }
                    // 同步客户端，避免整座门洞连锁触发邻居更新。
                    if (!level.setBlock(pos, target, 2) && chunk.getBlockState(pos) != target) {
                        conflicts.add(p);
                        continue;
                    }
                    WallRoadGuard.markColumn(pos.getX(), pos.getY(), pos.getZ());
                    written++;
                } catch (RuntimeException unresolvable) {
                    // 调色板无法解析时记为冲突。
                    conflicts.add(p);
                }
            }
            if (conflicts.size() == priorConflicts && !confirmApplied(id, plan)) pendingChunks++;
        }
        pendingChunks += pending.getOrDefault(id, List.of()).size();
        boolean complete = pendingChunks == 0 && conflicts.isEmpty()
                && gates.find(id).orElseThrow().state() == RoadTypes.GateState.APPLIED;
        return new RoadTypes.BackfillResult(id, written, pendingChunks, conflicts, complete);
    }

    public void onChunkLoaded(ChunkKey chunk) {
        Objects.requireNonNull(chunk, "chunk");
        if (closed) return;
        // 只为涉及该区块的门洞初始化游标。
        for (Map.Entry<GateId, List<ChunkKey>> entry : pending.entrySet()) {
            if (entry.getValue().contains(chunk)) {
                cursors.putIfAbsent(entry.getKey(), 0);
            }
        }
        for (Map.Entry<GateId, List<ChunkWritePlan>> entry : prepared.entrySet()) {
            for (ChunkWritePlan plan : entry.getValue()) {
                if (plan.owner().equals(chunk)) {
                    cursors.putIfAbsent(entry.getKey(), 0);
                    break;
                }
            }
        }
    }

    @Override public void close() {
        closed = true;
        prepared.clear();
        pending.clear();
        cursors.clear();
        writing.clear();
    }
}
