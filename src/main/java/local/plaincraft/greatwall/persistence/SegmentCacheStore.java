package local.plaincraft.greatwall.persistence;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32C;
import java.util.zip.CheckedOutputStream;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.planning.PrefixSummaryIndex;

/** 可重建的规划缓存，文件操作由调用方的磁盘执行器串行处理。 */
public final class SegmentCacheStore {
    private static final int MIB = 1024 * 1024;
    private final Path root;
    private final WorldRecipe recipe;
    private final Path dimensionRoot;
    private final ConcurrentHashMap<String, Long> diagnostics = new ConcurrentHashMap<>();

    public SegmentCacheStore(Path root, WorldRecipe recipe) {
        this.root = root.toAbsolutePath().normalize();
        this.recipe = java.util.Objects.requireNonNull(recipe);
        this.dimensionRoot = this.root.resolve(recipe.recipeHash()).resolve(
                DeterministicHash.sha256(recipe.dimension().getBytes(StandardCharsets.UTF_8)));
    }

    public Optional<SegmentGeometry> readGeometry(SegmentKey key) throws IOException {
        checkKey(key);
        return readSlot(slot(key.index(), "geometry"), key.index(), 2 * MIB, (bytes, hash) -> {
            var value = CanonicalCodec.readGeometry(bytes);
            checkHash(value.hash(), hash);
            if (!value.key().equals(key)) throw new IOException("geometry key mismatch");
            return value;
        });
    }

    public Optional<SegmentPlan> readPlan(SegmentKey key) throws IOException {
        checkKey(key);
        return readSlot(slot(key.index(), "plan"), key.index(), 4 * MIB, (bytes, hash) -> {
            var value = CanonicalCodec.readPlan(bytes);
            checkHash(value.hash(), hash);
            if (!value.geometry().key().equals(key)) throw new IOException("plan key mismatch");
            return value;
        });
    }

    public void writeGeometry(SegmentGeometry value) throws IOException {
        checkKey(value.key());
        long index = value.key().index();
        writeSlot(slot(index, "geometry"), index, CanonicalCodec.geometry(value), value.hash());
    }

    public void writePlan(SegmentPlan value) throws IOException {
        checkKey(value.geometry().key());
        long index = value.geometry().key().index();
        writeSlot(slot(index, "plan"), index, CanonicalCodec.plan(value), value.hash());
    }

    public Optional<PrefixSummary> readPrefix(long index, String recipeHash) throws IOException {
        checkRecipe(recipeHash);
        if (index < 0 || index % 256 != 0) throw new IllegalArgumentException("prefix checkpoint must be 256-aligned");
        if (index == 0) return Optional.of(PrefixSummaryIndex.origin());
        var target = readPrefixPayload(index);
        if (target.isEmpty()) return Optional.empty();
        // 磁盘队列串行读写，从相邻检查点回放一个完整区间，最后对照已读出的目标摘要。
        long from = index - 256L;
        var start = from == 0 ? Optional.of(PrefixSummaryIndex.origin()) : readPrefixPayload(from);
        if (start.isEmpty()) return Optional.empty();
        var prefix = start.get();
        for (long segment = from; segment < index; segment++) {
            if (prefix.terminal().isPresent()) return Optional.empty();
            var geometry = readGeometry(new SegmentKey(recipeHash, recipe.dimension(), segment));
            if (geometry.isEmpty()) return Optional.empty();
            try { prefix = PrefixSummaryIndex.reduce(prefix, geometry.get()); }
            catch (ArithmeticException overflow) { corrupt(); return Optional.empty(); }
        }
        if (!target.get().equals(prefix)) { corrupt(); return Optional.empty(); }
        return target;
    }

    public void writePrefix(PrefixSummary value, String recipeHash) throws IOException {
        checkRecipe(recipeHash);
        if (value.beforeSegment() % 256 != 0) throw new IllegalArgumentException("checkpoint must be 256-aligned");
        writeSlot(prefixSlot(value.beforeSegment()), value.beforeSegment(), CanonicalCodec.prefix(value), null);
    }

    /** 先撤销未按当前结构避让的草稿，再记录本次实扫身份；中断后重试仍会重新核对。 */
    public void verifyStructureEvidence(long segment, String hash) throws IOException {
        if (segment < 0 || !hash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("结构证据需要有效段号与 SHA-256");
        }
        Path marker = checked(slot(segment, "structures"));
        try {
            if (Files.size(marker) == 64) {
                try (var input = Files.newInputStream(marker)) {
                    if (java.util.Arrays.equals(input.readNBytes(65), hash.getBytes(StandardCharsets.US_ASCII))) return;
                }
            }
        } catch (NoSuchFileException missing) { /* 首次扫描，旧草稿没有结构证据。 */ }
        invalidate(segment, Math.addExact(segment, 1L), recipe.recipeHash());
        atomicWrite(marker, hash.getBytes(StandardCharsets.US_ASCII));
    }

    public void invalidate(long fromInclusive, long toExclusive, String recipeHash) throws IOException {
        checkRecipe(recipeHash);
        if (fromInclusive < 0 || toExclusive < fromInclusive || toExclusive - fromInclusive > 4096) {
            throw new IllegalArgumentException("cache invalidation range exceeds 4096");
        }
        for (long i = fromInclusive; i < toExclusive; i++) {
            for (String kind : new String[] {"geometry", "plan"}) Files.deleteIfExists(checked(slot(i, kind)));
            Path volume = volume(i);
            if (!Files.exists(volume)) continue;
            try (var files = Files.newDirectoryStream(checked(volume), "segment_" + i + "_*.bin")) {
                for (Path path : files) Files.deleteIfExists(checked(path));
            }
        }
        Path prefixes = root.resolve(recipeHash).resolve("prefix");
        if (!Files.exists(prefixes)) return;
        try (var files = Files.newDirectoryStream(checked(prefixes))) {
            for (Path p : files) {
                String name = p.getFileName().toString();
                if (!name.startsWith("checkpoint_")) continue;
                String number = name.substring(11).split("[_.]", 2)[0];
                try {
                    if (Long.parseLong(number) > fromInclusive) Files.deleteIfExists(checked(p));
                } catch (NumberFormatException ignored) { /* 忽略该协议不拥有的缓存文件名。 */ }
            }
        }
    }

    public long corruptCount() { return diagnostics.getOrDefault("corrupt", 0L); }
    public String recipeHash() { return recipe.recipeHash(); }

    /** 只保存成功发布过的启动窗摘要；施工数据仍以各区块的正式凭证为准。 */
    byte[] readStartupIndex() throws IOException {
        var path = checked(dimensionRoot.resolve("startup-proofs.bin"));
        if (Files.notExists(path)) return new byte[0];
        try (var in = Files.newInputStream(path)) {
            byte[] bytes = in.readNBytes(8 * MIB + 1);
            return bytes.length > 8 * MIB ? new byte[0] : bytes;
        }
    }

    void writeStartupIndex(byte[] bytes) throws IOException {
        if (bytes.length <= 8 * MIB) atomicWrite(dimensionRoot.resolve("startup-proofs.bin"), bytes);
    }

    private Optional<PrefixSummary> readPrefixPayload(long index) throws IOException {
        return readSlot(prefixSlot(index), index, 4096, (bytes, hash) -> {
            // 前缀的 proofHash 对应累计链，不能代替本槽原文的摘要。
            checkHash(DeterministicHash.sha256(bytes), hash);
            var value = CanonicalCodec.readPrefix(bytes);
            if (value.beforeSegment() != index) throw new IOException("checkpoint index mismatch");
            return value;
        });
    }

    /** 几何和计划解码时已计算原文摘要，直接与指针及包头核对。 */
    @FunctionalInterface private interface SlotDecoder<T> {
        T decode(byte[] bytes, String hash) throws IOException;
    }

    private <T> Optional<T> readSlot(Path slot, long index, int limit, SlotDecoder<T> decoder) throws IOException {
        byte[] pointer;
        try {
            if (Files.size(checked(slot)) != 64) { corrupt(); return Optional.empty(); }
            try (var input = Files.newInputStream(slot)) { pointer = input.readNBytes(65); }
        } catch (NoSuchFileException missing) { return Optional.empty(); }
        String hash = new String(pointer, StandardCharsets.US_ASCII);
        if (!hash.matches("[0-9a-f]{64}")) { corrupt(); return Optional.empty(); }
        Path file = blob(slot, index, hash);
        byte[] envelope;
        try {
            long size = Files.size(checked(file));
            if (size > limit + 65536L || size < 100) { corrupt(); return Optional.empty(); }
            try (var input = Files.newInputStream(file)) { envelope = input.readNBytes(limit + 65537); }
            if (envelope.length > limit + 65536) { corrupt(); return Optional.empty(); }
        } catch (NoSuchFileException missing) { return Optional.empty(); }
        try (var in = new DataInputStream(new ByteArrayInputStream(envelope))) {
            if (in.readInt() != 0x50475731 || in.readInt() != 1 || in.readInt() != recipe.config().algorithmVersion()
                    || in.readLong() != recipe.seed()) throw new IOException("cache header mismatch");
            int dimensionSize = in.readInt();
            byte[] dimension = recipe.dimension().getBytes(StandardCharsets.UTF_8);
            if (dimensionSize != dimension.length || !java.util.Arrays.equals(in.readNBytes(dimensionSize), dimension)
                    || !HexFormat.of().formatHex(in.readNBytes(32)).equals(recipe.recipeHash()) || in.readLong() != index) {
                throw new IOException("cache identity mismatch");
            }
            int rawLength = in.readInt(), compressedLength = in.readInt();
            long crc = in.readLong();
            String payloadHash = HexFormat.of().formatHex(in.readNBytes(32));
            if (rawLength < 0 || rawLength > limit || compressedLength < 0 || compressedLength > limit + 1024
                    || compressedLength != in.available() || !hash.equals(payloadHash)) throw new IOException("cache length/hash mismatch");
            int offset = envelope.length - compressedLength;
            var crc32 = new CRC32C(); crc32.update(envelope, offset, compressedLength);
            if (crc32.getValue() != crc) throw new IOException("cache CRC32C mismatch");
            byte[] raw;
            try (var inflater = new InflaterInputStream(new ByteArrayInputStream(envelope, offset, compressedLength))) {
                raw = inflater.readNBytes(rawLength + 1);
            }
            if (raw.length != rawLength) throw new IOException("cache payload length mismatch");
            return Optional.of(decoder.decode(raw, payloadHash));
        } catch (IOException | IllegalArgumentException malformed) { corrupt(); return Optional.empty(); }
    }

    private void writeSlot(Path slot, long index, byte[] raw, String expectedHash) throws IOException {
        String hash = DeterministicHash.sha256(raw);
        if (expectedHash != null) checkHash(hash, expectedHash);
        var crc = new CRC32C();
        var compressedBuffer = new ByteArrayOutputStream();
        try (var deflate = new DeflaterOutputStream(new CheckedOutputStream(compressedBuffer, crc))) {
            deflate.write(raw);
        }
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeInt(0x50475731); out.writeInt(1); out.writeInt(recipe.config().algorithmVersion()); out.writeLong(recipe.seed());
            byte[] dim = recipe.dimension().getBytes(StandardCharsets.UTF_8);
            out.writeInt(dim.length); out.write(dim); out.write(HexFormat.of().parseHex(recipe.recipeHash())); out.writeLong(index);
            out.writeInt(raw.length); out.writeInt(compressedBuffer.size()); out.writeLong(crc.getValue());
            out.write(HexFormat.of().parseHex(hash)); compressedBuffer.writeTo(out);
        }
        atomicWrite(blob(slot, index, hash), buffer.toByteArray());
        atomicWrite(slot, hash.getBytes(StandardCharsets.US_ASCII));
    }

    private void atomicWrite(Path destination, byte[] bytes) throws IOException {
        checked(destination);
        Files.createDirectories(destination.getParent());
        checked(destination);
        Path temp = checked(destination.resolveSibling(destination.getFileName() + "." + UUID.randomUUID() + ".tmp"));
        try {
            try (var channel = FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(temp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }

    private Path checked(Path path) throws IOException {
        Path normalized = path.toAbsolutePath().normalize();
        if (!normalized.startsWith(root)) throw new IOException("cache path escapes cache root");
        for (Path current = normalized; current != null; current = current.getParent()) {
            if (Files.isSymbolicLink(current)) throw new IOException("cache path contains a symbolic link");
        }
        if (Files.exists(root) && Files.exists(normalized)
                && !normalized.toRealPath().startsWith(root.toRealPath())) throw new IOException("cache path escapes real root");
        return normalized;
    }

    private Path volume(long index) { return dimensionRoot.resolve("volume_" + index / 256); }
    private Path slot(long index, String kind) { return volume(index).resolve("segment_" + index + "." + kind); }
    private Path prefixSlot(long index) { return root.resolve(recipe.recipeHash()).resolve("prefix").resolve("checkpoint_" + index + ".pointer"); }
    private static Path blob(Path slot, long index, String hash) {
        return slot.resolveSibling((slot.getFileName().toString().startsWith("checkpoint_") ? "checkpoint_" : "segment_") + index + "_" + hash + ".bin");
    }
    private void checkRecipe(String hash) { if (!recipe.recipeHash().equals(hash)) throw new IllegalArgumentException("cache recipe mismatch"); }
    private void checkKey(SegmentKey key) {
        checkRecipe(key.recipeHash());
        if (!recipe.dimension().equals(key.dimension())) throw new IllegalArgumentException("cache dimension mismatch");
    }
    private static void checkHash(String actual, String expected) {
        if (!actual.equals(expected)) throw new IllegalArgumentException("unverified canonical hash");
    }
    private void corrupt() { diagnostics.merge("corrupt", 1L, Math::addExact); }
}
