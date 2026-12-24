package local.plaincraft.greatwall.persistence;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.diagnostics.CodecIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 验证成本采集没有引入第二遍编码，压缩与非压缩凭证均能完整重读。 */
class AuthoritativeRecordTimingTest {
    @Test void newRecordIsEncodedOnceAndIdempotentReuseDoesNotWriteAgain(@TempDir Path directory)
            throws Exception {
        byte[] bytes = new byte[262144];
        new java.util.Random(42).nextBytes(bytes);
        String hash = CodecIO.hash(bytes.length, output -> output.write(bytes));
        for (boolean compressed : new boolean[]{false, true}) {
            Path file = directory.resolve(compressed ? "compressed.bin" : "plain.bin");
            var calls = new AtomicInteger();
            CodecIO.Writer writer = output -> {
                calls.incrementAndGet();
                output.write(bytes);
            };
            long started = System.nanoTime();
            var cost = AuthoritativeRecords.persist(file, 1234, bytes.length, compressed, writer, hash, null);
            long elapsed = System.nanoTime() - started;
            assertEquals(1, calls.get(), "新凭证输出必须保持一遍编码");
            assertEquals(bytes.length, cost.rawBytes());
            assertEquals(Files.size(file), cost.storedBytes());
            assertTrue(cost.encodeNanos() >= 0 && cost.compressionNanos() >= 0 && cost.writeNanos() >= 0);
            assertTrue(cost.forceNanos() >= 0 && cost.moveNanos() >= 0);
            assertTrue(cost.encodeNanos() + cost.compressionNanos() + cost.writeNanos()
                    + cost.forceNanos() + cost.moveNanos() <= elapsed, "嵌套写流不能重复计时");
            assertArrayEquals(bytes, AuthoritativeRecords.read(file, 1234, bytes.length, compressed).orElseThrow());
            var stamp = Files.getLastModifiedTime(file);
            assertSame(AuthoritativeRecords.WriteCost.REUSED,
                    AuthoritativeRecords.persist(file, 1234, bytes.length, compressed, writer, hash, null));
            assertEquals(stamp, Files.getLastModifiedTime(file));
        }
        try (var files = Files.list(directory)) {
            assertEquals(2, files.count(), "不得遗留临时凭证");
        }
    }
}
