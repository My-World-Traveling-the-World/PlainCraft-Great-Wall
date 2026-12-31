package local.plaincraft.greatwall.persistence;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Objects;
import local.plaincraft.greatwall.diagnostics.CodecMemory;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.model.WallTypes.ChunkWritePlan;

/** 编译线程随计划交付的只读压缩凭据。磁盘操作和同名校验仍由提交线程负责。 */
public final class PreparedPlan implements AutoCloseable {
    private final ChunkWritePlan plan;
    private final AuthoritativeRecords.Compression compression;
    private final Buffer buffer;
    private final Source source;

    private PreparedPlan(ChunkWritePlan plan, AuthoritativeRecords.Compression compression, Buffer buffer, Source source) {
        this.plan = Objects.requireNonNull(plan);
        this.compression = compression;
        this.buffer = buffer;
        this.source = source;
    }

    public static PreparedPlan streaming(ChunkWritePlan plan) {
        return new PreparedPlan(plan, null, null, null);
    }

    // 只能由校验过原始内容的读取器创建。发布前如文件被移走或替换，回到原有写入及冲突检查。
    record Source(Path path, BasicFileAttributes before) {
        boolean matches(Path destination) throws IOException {
            if (!path.equals(destination) || before.fileKey() == null || !before.isRegularFile()) return false;
            try {
                var now = Files.readAttributes(path, BasicFileAttributes.class);
                return before.fileKey().equals(now.fileKey()) && before.size() == now.size()
                        && before.lastModifiedTime().equals(now.lastModifiedTime());
            } catch (java.nio.file.NoSuchFileException missing) {
                return false;
            }
        }
    }

    static PreparedPlan restored(ChunkWritePlan plan, Source source) {
        return new PreparedPlan(plan, null, null, source);
    }

    Source source() { return source; }

    public ChunkWritePlan plan() { return plan; }
    public boolean buffered() { return buffer != null; }
    AuthoritativeRecords.Compression compression() { return compression; }

    void writeTo(OutputStream output) throws IOException {
        if (buffer.blocks.isEmpty()) throw new IOException("施工凭据已释放");
        for (var block : buffer.blocks) output.write(block);
    }

    @Override public void close() {
        if (buffer != null) buffer.release();
    }

    /** 整窗共用压缩结果预算。后项不能等前项归还字节，否则按序提交会发生互等。 */
    public static final class Batch implements AutoCloseable {
        private final long limit;
        private final HashSet<Buffer> pending = new HashSet<>();
        private long used, peak;
        private int encoded, streamed;

        public Batch(long limit) {
            if (limit < 0) throw new IllegalArgumentException("施工凭据缓冲预算不能为负");
            this.limit = limit;
        }

        public PreparedPlan prepare(ChunkWritePlan plan, Runnable active) throws IOException {
            active.run();
            var buffer = new Buffer(this, active);
            try (var memory = CodecMemory.open(); var scratch = CodecMemory.scratch(16384)) {
                CanonicalCodec.validateWritePlan(plan);
                var compressed = AuthoritativeRecords.compress(buffer, CanonicalCodec.WRITE_PLAN_LIMIT,
                        out -> CanonicalCodec.writePlanTo(out, plan), plan.hash());
                active.run();
                synchronized (this) { encoded++; }
                return new PreparedPlan(plan, compressed, buffer, null);
            } catch (Full exhausted) {
                buffer.release();
                synchronized (this) { streamed++; }
                return streaming(plan);
            } catch (Throwable failure) {
                buffer.release();
                throw failure;
            }
        }

        private synchronized void reserve(Buffer buffer, long bytes) throws Full {
            if (bytes > limit - used) throw new Full();
            pending.add(buffer);
            buffer.reserved += bytes;
            used += bytes;
            peak = Math.max(peak, used);
        }

        private synchronized void release(Buffer buffer) {
            if (pending.remove(buffer)) {
                buffer.blocks.clear();
                used -= buffer.reserved;
            }
        }

        public synchronized long usedBytes() { return used; }
        public synchronized long peakBytes() { return peak; }
        public synchronized int encoded() { return encoded; }
        public synchronized int streamed() { return streamed; }

        @Override public synchronized void close() {
            // 编译器先排空工作线程，再回收取消或发布中断时未交付的结果。
            for (var buffer : pending) buffer.blocks.clear();
            pending.clear();
            used = 0;
        }
    }

    private static final class Full extends IOException {}

    /** 压缩器分块写入，先占字节再分配，避免整份原文或扩容副本同时驻留。 */
    private static final class Buffer extends OutputStream {
        private final Batch batch;
        private final Runnable active;
        private final ArrayList<byte[]> blocks = new ArrayList<>();
        private long reserved;

        Buffer(Batch batch, Runnable active) { this.batch = batch; this.active = active; }

        @Override public void write(int value) throws IOException {
            write(new byte[]{(byte) value}, 0, 1);
        }

        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return;
            active.run();
            long weight = CodecMemory.arrayBytes(length) + 32;
            batch.reserve(this, weight);
            CodecMemory.charge(weight);
            blocks.add(Arrays.copyOfRange(bytes, offset, offset + length));
        }

        void release() { batch.release(this); }
    }
}
