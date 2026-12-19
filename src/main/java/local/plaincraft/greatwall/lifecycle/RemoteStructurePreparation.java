package local.plaincraft.greatwall.lifecycle;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongFunction;
import local.plaincraft.greatwall.generation.CorridorStructureScan.OwnedBox;
import local.plaincraft.greatwall.geometry.DeterministicHash;

/** 远段及邻段共用实扫任务，失败允许重试；连续完成的段只保留一个水位。 */
final class RemoteStructurePreparation implements AutoCloseable {
    private final CompletableFuture<Void> startup;
    private final LongFunction<CompletableFuture<Void>> scan;
    private final Map<Long, CompletableFuture<Void>> pending = new HashMap<>();
    private final TreeSet<Long> complete = new TreeSet<>();
    private long readyThrough;
    private boolean closed;

    RemoteStructurePreparation(long startupSegments, CompletableFuture<Void> startup,
            LongFunction<CompletableFuture<Void>> scan) {
        readyThrough = startupSegments - 1;
        this.startup = startup;
        this.scan = scan;
    }

    CompletableFuture<Void> prepare(long segment) {
        return startup.thenCompose(ignored -> prepareRemote(segment));
    }

    private CompletableFuture<Void> prepareRemote(long segment) {
        CompletableFuture<Void> result;
        synchronized (this) {
            if (closed) return CompletableFuture.failedFuture(closedFailure());
            if (segment <= readyThrough || complete.contains(segment)) return CompletableFuture.completedFuture(null);
            var existing = pending.get(segment);
            if (existing != null) return existing;
            result = new CompletableFuture<>();
            pending.put(segment, result);
        }
        try { scan.apply(segment).whenComplete((ignored, error) -> finish(segment, result, error)); }
        catch (Throwable failure) { finish(segment, result, failure); }
        return result;
    }

    private void finish(long segment, CompletableFuture<Void> result, Throwable error) {
        synchronized (this) {
            pending.remove(segment, result);
            if (closed) error = closedFailure();
            if (error == null) {
                complete.add(segment);
                while (complete.remove(readyThrough + 1)) readyThrough++;
            }
        }
        if (error == null) result.complete(null);
        else result.completeExceptionally(error);
    }

    /** 顺序与重叠扫描产生的重复盒不影响身份，结构拥有者及六个边界共同参与缓存核对。 */
    static String evidence(List<OwnedBox> boxes) {
        String text = "remote-structures-v1\n" + boxes.stream()
                .map(RemoteStructurePreparation::boxKey).distinct().sorted()
                .collect(java.util.stream.Collectors.joining("\n"));
        return DeterministicHash.sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    static String boxKey(OwnedBox owned) {
        var box = owned.box();
        return owned.structureId() + ":" + owned.startChunkKey() + ":" + box.minX() + ":" + box.minY()
                + ":" + box.minZ() + ":" + box.maxX() + ":" + box.maxY() + ":" + box.maxZ();
    }

    @Override public void close() {
        List<CompletableFuture<Void>> abandoned;
        synchronized (this) {
            closed = true;
            abandoned = List.copyOf(pending.values());
            pending.clear();
            complete.clear();
        }
        startup.completeExceptionally(closedFailure());
        abandoned.forEach(future -> future.completeExceptionally(closedFailure()));
    }

    private static IllegalStateException closedFailure() {
        return new IllegalStateException("长城会话关闭，结构证据准备已取消");
    }
}
