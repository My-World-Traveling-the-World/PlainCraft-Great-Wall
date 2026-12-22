package local.plaincraft.greatwall.generation;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import local.plaincraft.greatwall.diagnostics.StageTrace;
import local.plaincraft.greatwall.mixin.ChunkMapAccess;
import local.plaincraft.greatwall.mixin.TerrainChunkAccess;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/** 在原版区块事件循环中请求精确 FEATURES 结果，并保留对应世界票据。 */
public final class FeaturesLease implements AutoCloseable {
    private static final TicketType<String> TYPE = TicketType.create("greatwall_s0_features", Comparator.<String>naturalOrder());
    private final ServerLevel level;
    private final List<ChunkPos> positions;
    private final String id = UUID.randomUUID().toString();
    private final ConcurrentHashMap<String, Boolean> state = new ConcurrentHashMap<>();
    private final CompletableFuture<Map<ChunkPos, ChunkAccess>> ready = new CompletableFuture<>();
    private final CompletableFuture<Void> drained = new CompletableFuture<>();

    public FeaturesLease(ServerLevel level, List<ChunkPos> positions, StageTrace trace) {
        if (positions.isEmpty() || positions.size() > 81) throw new IllegalArgumentException("Unbounded FEATURES lease");
        this.level = level;
        this.positions = positions.stream().distinct().toList();
        trace.assertOutsideLock();
        // 统一投递服务器全局队列，保证开局 managedBlock 等待期间也能推进。
        level.getServer().execute(() -> {
            if (state.containsKey("closed")) { ready.cancel(false); drained.complete(null); return; }
            var chunks = (TerrainChunkAccess) level.getChunkSource();
            int ticketLevel = ChunkLevel.byStatus(ChunkStatus.FEATURES);
            try {
                for (ChunkPos pos : this.positions) chunks.greatwall$distanceManager().addTicket(TYPE, pos, ticketLevel, id);
                state.put("installed", true);
                var futures = this.positions.stream().map(pos -> {
                    trace.record("PREPARE_FEATURES", level.dimension().location().toString(), pos.x, pos.z,
                            "features", "none:ticket=" + ticketLevel);
                    return chunks.greatwall$request(pos.x, pos.z, ChunkStatus.FEATURES, true).thenApply(result ->
                            Map.entry(pos, result.orElseThrow(() -> new IllegalStateException("FEATURES unavailable: " + result.getError()))));
                }).toList();
                CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).whenComplete((ignored, error) -> {
                    // 加载中关闭后取消结果，避免继续收集区块引用，票据由 close() 释放。
                    if (state.containsKey("closed")) {
                        ready.cancel(false);
                        drained.complete(null);
                        return;
                    }
                    if (error != null) ready.completeExceptionally(error);
                    else {
                        var result = new java.util.HashMap<ChunkPos, ChunkAccess>();
                        for (var future : futures) {
                            var entry = future.resultNow();
                            result.put(entry.getKey(), entry.getValue());
                        }
                        ready.complete(Map.copyOf(result));
                    }
                });
            } catch (Throwable error) { ready.completeExceptionally(error); close(); }
        });
    }
    public CompletableFuture<Map<ChunkPos, ChunkAccess>> ready() { return ready.copy(); }
    /** 包括票据在内的资源全部释放后完成，供需要等待清理的调用方使用。 */
    public CompletableFuture<Void> drained() { return drained.copy(); }
    @Override public void close() {
        if (state.putIfAbsent("closed", true) != null) return;
        ready.cancel(false);
        level.getServer().execute(() -> {
            if (state.remove("installed") != null) {
                var chunks = (TerrainChunkAccess) level.getChunkSource();
                for (ChunkPos pos : positions) chunks.greatwall$distanceManager()
                        .removeTicket(TYPE, pos, ChunkLevel.byStatus(ChunkStatus.FEATURES), id);
            }
            drained.complete(null);
        });
    }
}
