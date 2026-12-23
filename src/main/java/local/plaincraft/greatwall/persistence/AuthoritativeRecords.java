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

    static void persist(Path path, int magic, int limit, boolean compressed, CodecIO.Writer writer,
            String expectedHash, String previousHash) throws IOException {
        synchronized (fileLock(path)) {
            try (var memory = CodecMemory.open()) {
                if (Files.exists(path)) {
                    var existing = inspect(path, magic, limit, compressed);
                    if (previousHash == null) {
                        requireSame(existing, CodecIO.summarize(limit, writer));
                        requireHash(existing, expectedHash);
                        return;
                    }
                    if (existing.sha256().equals(expectedHash)) return;
                    if (!existing.sha256().equals(previousHash))
                        throw new IOException("authoritative evidence revision changed");
                } else if (previousHash != null) {
                    throw new IOException("authoritative evidence revision missing");
                }
                write(path, magic, limit, compressed, writer, expectedHash);
            }
        }
    }

    private static void write(Path path, int magic, int limit, boolean compressed, CodecIO.Writer writer,
            String expectedHash) throws IOException {
        Files.createDirectories(path.getParent());
        Path temporary = Files.createTempFile(path.getParent(), "proof-", ".tmp");
        try (var scratch = CodecMemory.scratch(24576)) {
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.position(HEADER_BYTES);
                var output = new BufferedOutputStream(Channels.newOutputStream(channel), 8192);
                CodecIO.Summary summary;
                if (compressed) {
                    var deflater = new Deflater(Deflater.BEST_SPEED);
                    try {
                        var zipped = new DeflaterOutputStream(output, deflater, 8192);
                        summary = CodecIO.writeAndSummarize(zipped, limit, writer);
                        zipped.finish();
                    } finally { deflater.end(); }
                } else {
                    summary = CodecIO.writeAndSummarize(output, limit, writer);
                }
                requireHash(summary, expectedHash);
                output.flush();
                var header = ByteBuffer.allocate(HEADER_BYTES);
                header.putInt(magic).putInt(compressed ? 2 : 1).putInt(summary.length()).putLong(summary.crc())
                        .put(HexFormat.of().parseHex(summary.sha256())).flip();
                channel.position(0);
                while (header.hasRemaining()) channel.write(header);
                channel.force(true);
            }
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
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
