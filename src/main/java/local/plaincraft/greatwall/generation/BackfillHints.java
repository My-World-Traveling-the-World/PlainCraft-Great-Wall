package local.plaincraft.greatwall.generation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.persistence.AtomicFiles;

/** 主世界补建提示只决定重开时先检查哪些区块，完工仍须核对区块内的计划章。 */
final class BackfillHints {
    private static final String FILE = "backfilled.txt";
    private static final int BATCH_SIZE = 64;
    private final Set<String> recorded = new HashSet<>();
    private final Set<String> pending = new LinkedHashSet<>();
    private Path root;
    private boolean rewrite;
    private boolean readFailed;
    private int writeFailures;

    synchronized void open(Path worldRoot) {
        close();
        root = worldRoot;
        Path file = root.resolve(FILE);
        if (Files.notExists(file)) return;
        try (var lines = Files.lines(file)) {
            lines.map(String::trim).filter(line -> !line.isEmpty()).forEach(recorded::add);
            GreatWallMod.LOGGER.info("[GreatWall:S1C] WALL_BACKFILL_DONE_LOADED chunks={}", recorded.size());
        } catch (IOException | RuntimeException failure) {
            recorded.clear();
            readFailed = true;
            GreatWallMod.LOGGER.warn("[GreatWall:S1C] WALL_BACKFILL_DONE_LOAD_FAILED reason={}", failure.toString());
        }
    }

    synchronized boolean readFailed() {
        return readFailed;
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
        String token = token(key);
        if (!recorded.add(token) || root == null || readFailed) return;
        pending.add(token);
        if (pending.size() % BATCH_SIZE == 0) flush();
    }

    /** 撤销待写提示只改内存。已落盘的提示才需要重写，成功后同批其余提示也已写入。 */
    synchronized void forget(Collection<ChunkKey> keys) {
        for (var key : keys) {
            String token = token(key);
            if (recorded.remove(token) && !pending.remove(token)) rewrite = true;
        }
        if (rewrite) flush();
    }

    synchronized void close() {
        flush();
        root = null;
        recorded.clear();
        pending.clear();
        rewrite = false;
        readFailed = false;
        writeFailures = 0;
    }

    private void flush() {
        // 读取失败时没有完整基线，保留原文件供下次开档复核。
        if (root == null || readFailed || (!rewrite && pending.isEmpty())) return;
        try {
            if (rewrite) {
                String text = recorded.isEmpty() ? "" : String.join("\n", recorded) + "\n";
                AtomicFiles.replacePointer(root, FILE, text.getBytes(StandardCharsets.UTF_8));
            } else {
                Files.write(root.resolve(FILE), pending, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
            pending.clear();
            rewrite = false;
        } catch (IOException | RuntimeException failure) {
            // 追加失败可能已经写入部分行。下次按本存档的完整集合重试，避免重复追加。
            rewrite = true;
            if (writeFailures++ % 64 == 0) {
                GreatWallMod.LOGGER.warn("[GreatWall:S1C] WALL_BACKFILL_DONE_WRITE_FAILED root={} batch={} reason={}",
                        root, pending.size(), failure.toString());
            }
        }
    }

    private static String token(ChunkKey key) {
        return key.x() + "_" + key.z();
    }
}
