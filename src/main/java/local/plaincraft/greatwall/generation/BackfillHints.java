package local.plaincraft.greatwall.generation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.persistence.AtomicFiles;

/** 主世界补建提示只决定重开时先检查哪些区块，完工仍须核对区块内的计划章。 */
final class BackfillHints {
    private static final String FILE = "backfilled.txt";
    private static final int BATCH_SIZE = 64;
    private static final boolean TIMINGS = "on".equalsIgnoreCase(
            System.getProperty("greatwall.backfillTimings", "off"));
    private final Executor io;
    private final Object lifecycleLock = new Object();
    private final Set<String> recorded = new HashSet<>();
    private final Set<String> pending = new LinkedHashSet<>();
    private Path root;
    private boolean rewrite;
    private boolean readFailed;
    private boolean workerScheduled;
    private boolean closing;
    private long scheduledAt;
    private int writeFailures;

    BackfillHints() {
        this(Runnable::run);
    }

    BackfillHints(Executor io) {
        this.io = java.util.Objects.requireNonNull(io, "后台写入执行器不能为空");
    }

    void open(Path worldRoot) {
        synchronized (lifecycleLock) {
            close();
            Set<String> loaded = new HashSet<>();
            boolean failed = false;
            Path file = worldRoot.resolve(FILE);
            if (Files.exists(file)) {
                try (var lines = Files.lines(file)) {
                    lines.map(String::trim).filter(line -> !line.isEmpty()).forEach(loaded::add);
                } catch (IOException | RuntimeException failure) {
                    loaded.clear();
                    failed = true;
                    GreatWallMod.LOGGER.warn("[GreatWall:S1C] WALL_BACKFILL_DONE_LOAD_FAILED reason={}",
                            failure.toString());
                }
            }

            synchronized (this) {
                root = worldRoot;
                recorded.addAll(loaded);
                readFailed = failed;
            }
            if (!failed && !loaded.isEmpty()) {
                GreatWallMod.LOGGER.info("[GreatWall:S1C] WALL_BACKFILL_DONE_LOADED chunks={}", loaded.size());
            }
        }
    }

    synchronized boolean readFailed() {
        return readFailed;
    }

    /** 权威计划清单已经完整盘点后，坏提示留证归档，所有计划重新核对实际完成章。 */
    boolean rebuildAfterInventory(Collection<ChunkKey> owners) {
        synchronized (lifecycleLock) {
            synchronized (this) {
                if (!readFailed) return true;
                if (root == null || closing || owners.isEmpty()) return false;
                Path file = root.resolve(FILE);
                try {
                    if (Files.exists(file)) {
                        Path evidence = root.resolve("backfilled-corrupt-" + java.util.UUID.randomUUID() + ".txt");
                        Files.move(file, evidence, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                        GreatWallMod.LOGGER.warn("[GreatWall:施工] 已保留损坏提示 evidence={} authoritativeOwners={}",
                                evidence, owners.size());
                    }
                    // 清单只能证明计划存在，不能把任何区块直接标成完工。
                    AtomicFiles.replacePointer(root, FILE, new byte[0]);
                    recorded.clear();
                    pending.clear();
                    rewrite = false;
                    readFailed = false;
                    return true;
                } catch (IOException | RuntimeException failure) {
                    GreatWallMod.LOGGER.warn("[GreatWall:施工] 完工提示重建失败 root={} reason={}", root, failure.toString());
                    return false;
                }
            }
        }
    }

    synchronized void seed(String dimension, Set<ChunkKey> destination) {
        for (String token : recorded) {
            int split = token.indexOf('_');
            if (split <= 0) continue;
            try {
                destination.add(new ChunkKey(dimension, Integer.parseInt(token.substring(0, split)),
                        Integer.parseInt(token.substring(split + 1))));
            } catch (NumberFormatException ignored) {
                // 非法坐标不能拿来跳过待建区块。
            }
        }
    }

    synchronized boolean contains(ChunkKey key) {
        return recorded.contains(token(key));
    }

    synchronized void record(ChunkKey key) {
        if (root == null || closing || readFailed) return;
        String token = token(key);
        if (recorded.add(token)) pending.add(token);
        if (pending.size() >= BATCH_SIZE) scheduleLocked();
    }

    /** 已落盘提示的撤销需要完整重写，待写提示只从当前批次移除。 */
    synchronized void forget(Collection<ChunkKey> keys) {
        if (root == null || closing || readFailed) return;
        for (var key : keys) {
            String token = token(key);
            if (recorded.remove(token) && !pending.remove(token)) rewrite = true;
        }
        if (rewrite) scheduleLocked();
    }

    void close() {
        synchronized (lifecycleLock) {
            closeSession();
        }
    }

    private void closeSession() {
        Path saveRoot;
        byte[] finalSnapshot = null;
        boolean interrupted = false;
        synchronized (this) {
            if (root == null) return;
            closing = true;
            if (!readFailed && (rewrite || !pending.isEmpty())) {
                rewrite = true;
                scheduleLocked();
            }
            while (workerScheduled) {
                try {
                    wait();
                } catch (InterruptedException failure) {
                    interrupted = true;
                }
            }

            saveRoot = root;
            if (!readFailed && (rewrite || !pending.isEmpty())) {
                finalSnapshot = snapshotBytes(recorded);
            }
            root = null;
            recorded.clear();
            pending.clear();
            rewrite = false;
            readFailed = false;
            closing = false;
            writeFailures = 0;
        }
        if (finalSnapshot != null) {
            try {
                AtomicFiles.replacePointer(saveRoot, FILE, finalSnapshot);
            } catch (IOException | RuntimeException failure) {
                GreatWallMod.LOGGER.warn("[GreatWall:S1C] WALL_BACKFILL_DONE_WRITE_FAILED root={} reason={}",
                        saveRoot, failure.toString());
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void scheduleLocked() {
        if (root == null || readFailed || closing || workerScheduled
                || (!rewrite && pending.size() < BATCH_SIZE)) return;
        workerScheduled = true;
        scheduledAt = System.nanoTime();
        try {
            io.execute(this::drain);
        } catch (RuntimeException failure) {
            workerScheduled = false;
            scheduledAt = 0L;
            notifyAll();
            if (writeFailures++ % 64 == 0) {
                GreatWallMod.LOGGER.warn("[GreatWall:S1C] WALL_BACKFILL_DONE_QUEUE_FAILED root={} reason={}",
                        root, failure.toString());
            }
        }
    }

    private void drain() {
        boolean firstBatch = true;
        while (true) {
            WriteBatch batch;
            synchronized (this) {
                if (root == null || readFailed || (!rewrite && pending.size() < BATCH_SIZE)) {
                    workerScheduled = false;
                    scheduledAt = 0L;
                    notifyAll();
                    return;
                }
                long queuedNanos = firstBatch ? System.nanoTime() - scheduledAt : 0L;
                firstBatch = false;
                if (rewrite) {
                    byte[] snapshot = snapshotBytes(recorded);
                    batch = new WriteBatch(root, List.of(), snapshot, true, recorded.size(),
                            snapshot.length, queuedNanos);
                    rewrite = false;
                    pending.clear();
                } else {
                    List<String> append = new ArrayList<>(pending);
                    batch = new WriteBatch(root, append, null, false, append.size(),
                            encodedLength(append), queuedNanos);
                    pending.clear();
                }
            }

            long startedAt = System.nanoTime();
            try {
                if (batch.rewrite()) {
                    AtomicFiles.replacePointer(batch.root(), FILE, batch.snapshot());
                } else {
                    Files.write(batch.root().resolve(FILE), batch.append(), StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                }
                if (TIMINGS) {
                    GreatWallMod.LOGGER.info("[GreatWall:S1C] WALL_BACKFILL_HINTS_IO operation={} entries={} bytes={} queue_us={} write_us={}",
                            batch.rewrite() ? "rewrite" : "append", batch.entries(), batch.bytes(),
                            batch.queuedNanos() / 1_000L, (System.nanoTime() - startedAt) / 1_000L);
                }
            } catch (IOException | RuntimeException | Error failure) {
                synchronized (this) {
                    if (root != null && root.equals(batch.root())) {
                        rewrite = true;
                        if (writeFailures++ % 64 == 0) {
                            GreatWallMod.LOGGER.warn(
                                    "[GreatWall:S1C] WALL_BACKFILL_DONE_WRITE_FAILED root={} batch={} reason={}",
                                    root, batch.entries(),
                                    failure.toString());
                        }
                    }
                    workerScheduled = false;
                    scheduledAt = 0L;
                    notifyAll();
                }
                if (failure instanceof Error fatal) throw fatal;
                return;
            }
        }
    }

    private static byte[] snapshotBytes(Collection<String> entries) {
        if (entries.isEmpty()) return new byte[0];
        return (String.join("\n", entries) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private static int encodedLength(Collection<String> entries) {
        int lineBreak = System.lineSeparator().getBytes(StandardCharsets.UTF_8).length;
        int bytes = 0;
        for (String entry : entries) bytes += entry.length() + lineBreak;
        return bytes;
    }

    private static String token(ChunkKey key) {
        return key.x() + "_" + key.z();
    }

    private record WriteBatch(
            Path root, List<String> append, byte[] snapshot, boolean rewrite, int entries, int bytes, long queuedNanos) {}
}
