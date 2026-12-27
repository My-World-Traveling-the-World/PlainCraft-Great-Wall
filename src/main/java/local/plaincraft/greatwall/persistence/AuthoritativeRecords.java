package local.plaincraft.greatwall.persistence;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.HexFormat;
import java.util.Optional;
import java.util.zip.CRC32C;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import local.plaincraft.greatwall.diagnostics.CodecIO;
import local.plaincraft.greatwall.diagnostics.CodecMemory;

/** 完整权威负载的流式校验、压缩和原子替换；摘要始终针对未压缩的全部字段。 */
final class AuthoritativeRecords {
    private static final int HEADER_BYTES = 52;
    private static final Object[] LOCKS = new Object[64];
    static { java.util.Arrays.setAll(LOCKS, ignored -> new Object()); }

    private AuthoritativeRecords() {}

    /** 并行记录各自的流式编码和写盘成本；复用已有凭证不计为新写入。 */
    record WriteCost(long encodeNanos, long compressionNanos, long writeNanos, long forceNanos,
                     long moveNanos, long rawBytes, long storedBytes) {
        static final WriteCost REUSED = new WriteCost(0, 0, 0, 0, 0, 0, 0);
    }

    static WriteCost persist(Path path, int magic, int limit, boolean compressed, CodecIO.Writer writer,
            String expectedHash, String previousHash) throws IOException {
        return persist(path, magic, limit, compressed, writer, expectedHash, previousHash, null);
    }

    static WriteCost persistPrepared(Path path, int magic, int limit, PreparedPlan proof) throws IOException {
        return persist(path, magic, limit, true, null, proof.plan().hash(), null, proof);
    }

    private static WriteCost persist(Path path, int magic, int limit, boolean compressed, CodecIO.Writer writer,
            String expectedHash, String previousHash, PreparedPlan proof) throws IOException {
        synchronized (fileLock(path)) {
            try (var memory = CodecMemory.open()) {
                if (Files.exists(path)) {
                    var existing = inspect(path, magic, limit, compressed);
                    if (previousHash == null) {
                        requireSame(existing, proof == null ? CodecIO.summarize(limit, writer) : proof.compression().summary());
                        requireHash(existing, expectedHash);
                        return WriteCost.REUSED;
                    }
                    if (existing.sha256().equals(expectedHash)) return WriteCost.REUSED;
                    if (!existing.sha256().equals(previousHash))
                        throw new IOException("authoritative evidence revision changed");
                } else if (previousHash != null) {
                    throw new IOException("authoritative evidence revision missing");
                }
                return write(path, magic, limit, compressed, writer, expectedHash, proof);
            }
        }
    }

    record Compression(CodecIO.Summary summary, long encodeNanos, long compressionNanos) {}

    /** 流式落盘和并行预编码共用压缩参数，独立复算完整计划的长度、校验码和摘要。 */
    static Compression compress(OutputStream output, int limit, CodecIO.Writer writer, String expectedHash) throws IOException {
        var deflater = new Deflater(Deflater.BEST_SPEED);
        try {
            var stream = new DeflaterOutputStream(output, deflater, 8192);
            var zipped = new TimedOutput(stream);
            long started = System.nanoTime();
            var summary = CodecIO.writeAndSummarize(zipped, limit, writer);
            long encodeNanos = Math.max(0, System.nanoTime() - started - zipped.nanos);
            started = System.nanoTime();
            stream.finish();
            long compressionNanos = zipped.nanos + System.nanoTime() - started;
            requireHash(summary, expectedHash);
            return new Compression(summary, encodeNanos, compressionNanos);
        } finally { deflater.end(); }
    }

    private static WriteCost write(Path path, int magic, int limit, boolean compressed, CodecIO.Writer writer,
            String expectedHash, PreparedPlan proof) throws IOException {
        Files.createDirectories(path.getParent());
        Path temporary = Files.createTempFile(path.getParent(), "proof-", ".tmp");
        try (var scratch = CodecMemory.scratch(24576)) {
            long encodeNanos, compressionNanos = 0, writeNanos, forceNanos, storedBytes;
            CodecIO.Summary summary;
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.position(HEADER_BYTES);
                var payload = new TimedOutput(Channels.newOutputStream(channel));
                var output = new BufferedOutputStream(payload, 8192);
                if (compressed) {
                    var result = proof == null ? compress(output, limit, writer, expectedHash) : proof.compression();
                    summary = result.summary();
                    encodeNanos = result.encodeNanos();
                    compressionNanos = Math.max(0, result.compressionNanos() - payload.nanos);
                    if (proof != null) proof.writeTo(output);
                } else {
                    long started = System.nanoTime();
                    summary = CodecIO.writeAndSummarize(output, limit, writer);
                    encodeNanos = Math.max(0, System.nanoTime() - started - payload.nanos);
                }
                requireHash(summary, expectedHash);
                output.flush();
                var header = ByteBuffer.allocate(HEADER_BYTES);
                header.putInt(magic).putInt(compressed ? 2 : 1).putInt(summary.length()).putLong(summary.crc())
                        .put(HexFormat.of().parseHex(summary.sha256())).flip();
                channel.position(0);
                long started = System.nanoTime();
                while (header.hasRemaining()) channel.write(header);
                writeNanos = payload.nanos + System.nanoTime() - started;
                storedBytes = channel.size();
                started = System.nanoTime();
                channel.force(true);
                forceNanos = System.nanoTime() - started;
            }
            long started = System.nanoTime();
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return new WriteCost(encodeNanos, compressionNanos, writeNanos, forceNanos,
                    System.nanoTime() - started, summary.length(), storedBytes);
        } finally { Files.deleteIfExists(temporary); }
    }

    /** 计时只包住实际下游调用，压缩器与物理输出嵌套的部分在汇总时扣除。 */
    private static final class TimedOutput extends OutputStream {
        private final OutputStream delegate;
        private long nanos;
        private TimedOutput(OutputStream delegate) { this.delegate = delegate; }
        @Override public void write(int value) throws IOException {
            long started = System.nanoTime();
            try { delegate.write(value); }
            finally { nanos += System.nanoTime() - started; }
        }
        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            long started = System.nanoTime();
            try { delegate.write(bytes, offset, length); }
            finally { nanos += System.nanoTime() - started; }
        }
        @Override public void flush() throws IOException {
            long started = System.nanoTime();
            try { delegate.flush(); }
            finally { nanos += System.nanoTime() - started; }
        }
    }

    static Optional<byte[]> read(Path path, int magic, int limit, boolean compressed) throws IOException {
        // Windows 的打开句柄可能阻止原子替换，同一凭证的读取须与版本提交协调。
        synchronized (fileLock(path)) { return readLocked(path, magic, limit, compressed); }
    }

    private static Object fileLock(Path path) {
        return LOCKS[Math.floorMod(path.toAbsolutePath().normalize().hashCode(), LOCKS.length)];
    }

    private static Optional<byte[]> readLocked(Path path, int magic, int limit, boolean compressed) throws IOException {
        try (var memory = CodecMemory.open()) {
            if (!Files.exists(path)) return Optional.empty();
            try (var scratch = CodecMemory.scratch(16384); var payload = new Payload(path, magic, limit, compressed)) {
                int size = payload.summary.length();
                CodecMemory.charge(CodecMemory.arrayBytes(size));
                byte[] bytes = new byte[size];
                new DataInputStream(payload.data).readFully(bytes);
                var crc = new CRC32C();
                crc.update(bytes);
                payload.finish(new CodecIO.Summary(size, crc.getValue(), CodecIO.sha256(bytes)));
                CodecMemory.charge(64);
                return memory.keep(Optional.of(bytes), CodecMemory.arrayBytes(size) + 64);
            }
        }
    }

    static CodecIO.Summary inspect(Path path, int magic, int limit, boolean compressed) throws IOException {
        try (var memory = CodecMemory.open(); var scratch = CodecMemory.scratch(24576);
             var payload = new Payload(path, magic, limit, compressed)) {
            byte[] buffer = new byte[8192];
            int remaining = payload.summary.length();
            var digest = CodecIO.digest();
            var crc = new CRC32C();
            while (remaining > 0) {
                int count = payload.data.read(buffer, 0, Math.min(buffer.length, remaining));
                if (count < 0) throw new EOFException("authoritative evidence truncated");
                if (count == 0) continue;
                digest.update(buffer, 0, count);
                crc.update(buffer, 0, count);
                remaining -= count;
            }
            var actual = new CodecIO.Summary(payload.summary.length(), crc.getValue(),
                    HexFormat.of().formatHex(digest.digest()));
            payload.finish(actual);
            long retained = 128 + CodecMemory.stringBytes(64);
            CodecMemory.charge(retained);
            return memory.keep(actual, retained);
        }
    }

    private static void requireHash(CodecIO.Summary summary, String expected) throws IOException {
        if (expected != null && !summary.sha256().equals(expected))
            throw new IOException("authoritative evidence hash mismatch");
    }

    private static void requireSame(CodecIO.Summary existing, CodecIO.Summary expected) throws IOException {
        if (!existing.equals(expected)) throw new IOException("authoritative evidence overwrite refused");
    }

    private static final class Payload implements AutoCloseable {
        private final InputStream source;
        private final InputStream data;
        private final Inflater inflater;
        private final CodecIO.Summary summary;

        Payload(Path path, int magic, int limit, boolean compressed) throws IOException {
            long length = Files.size(path);
            if (length < HEADER_BYTES || length > 2L * limit + HEADER_BYTES)
                throw new IOException("authoritative evidence length");
            source = Files.newInputStream(path);
            Inflater created = null;
            try {
                var input = new DataInputStream(source);
                if (input.readInt() != magic) throw new IOException("authoritative evidence header");
                int version = input.readInt();
                if (version != 1 && !(version == 2 && compressed))
                    throw new IOException("authoritative evidence version");
                int size = input.readInt();
                long checksum = input.readLong();
                if (size < 0 || size > limit || version == 1 && length != (long) size + HEADER_BYTES)
                    throw new IOException("authoritative evidence length");
                byte[] hash = new byte[32];
                input.readFully(hash);
                summary = new CodecIO.Summary(size, checksum, HexFormat.of().formatHex(hash));
                if (version == 2) {
                    created = new Inflater();
                    data = new InflaterInputStream(source, created, 8192);
                } else data = source;
                inflater = created;
            } catch (IOException | RuntimeException failure) {
                if (created != null) created.end();
                source.close();
                throw failure;
            }
        }

        void finish(CodecIO.Summary actual) throws IOException {
            if (data.read() != -1 || inflater != null && (!inflater.finished() || inflater.getRemaining() != 0)
                    || source.read() != -1 || !summary.equals(actual))
                throw new IOException("authoritative evidence CRC/SHA/length mismatch");
        }

        @Override public void close() throws IOException {
            try { source.close(); }
            finally { if (inflater != null) inflater.end(); }
        }
    }
}
