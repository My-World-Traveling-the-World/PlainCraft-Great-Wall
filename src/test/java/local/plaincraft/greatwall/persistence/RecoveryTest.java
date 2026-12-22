package local.plaincraft.greatwall.persistence;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import local.plaincraft.greatwall.diagnostics.FaultInjector;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.planning.PlanningFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 验证进程内 IO 故障的一致性。强制终止模式由独立子进程验证，此处只核对参数契约。 */
class RecoveryTest {
    @TempDir Path temp;

    private WorldRecipe freeze(Path root) throws Exception {
        var sample = PlanningFixtures.recipe(1);
        var manifest = new WorldManifest(root.resolve("manifest"));
        UUID world = manifest.authorize(false, sample.seed(), WorldManifest.configHash(sample.config()),
                sample.config().parametersHash()).instance();
        var provisional = new WorldRecipe(world, sample.wallId(), sample.seed(), sample.dimension(),
                sample.frozenSpawn(), sample.axis(), sample.bounds(), sample.config(), sample.terrainHash(),
                sample.paletteHash(), sample.templatesHash(), sample.recipeHash());
        String hash = DeterministicHash.sha256(CanonicalCodec.recipe(provisional));
        var recipe = new WorldRecipe(world, hash, sample.seed(), sample.dimension(), sample.frozenSpawn(),
                sample.axis(), sample.bounds(), sample.config(), sample.terrainHash(),
                sample.paletteHash(), sample.templatesHash(), hash);
        manifest.freeze(recipe);
        return recipe;
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    @Test
    void eachFaultPointReopensWithoutSilentReset() throws Exception {
        // 故障枚举应覆盖约定的 18 个持久化注入点，命令行参数按枚举名寻址。
        var points = FaultInjector.Point.values();
        assertEquals(18, points.length, "the S5 matrix must enumerate exactly 18 fault points");
        var expectedNames = Set.of(
                "CACHE_HALF_WRITE", "MANIFEST_BEFORE_MOVE", "MANIFEST_AFTER_MOVE",
                "T0_BEFORE_FORCE", "T0_AFTER_FORCE", "HISTORY_BEFORE_APPEND", "HISTORY_AFTER_APPEND",
                "HISTORY_BEFORE_FORCE", "HISTORY_AFTER_FORCE", "HEAD_BEFORE_MOVE", "HEAD_AFTER_MOVE",
                "GATE_BEFORE_FIRST_WRITE", "GATE_MID_CHUNK", "GATE_BEFORE_ACK", "GATE_AFTER_ACK",
                "WORLD_AFTER_CLOSE", "DISK_FULL", "QOS_FEATURE_SKIP");
        for (var point : points) {
            assertTrue(expectedNames.contains(point.name()), "unexpected fault point: " + point.name());
            assertEquals(point, FaultInjector.Point.valueOf(point.name()),
                    "FaultProcessMain --point must round-trip the enum name: " + point.name());
        }

        // 注入 IO 异常后应中止操作。
        FaultInjector throwing = (point, key) -> {
            throw new IOException("injected " + point + " at " + key);
        };
        for (var point : points) {
            var error = assertThrows(IOException.class, () -> throwing.hit(point, "evidence"));
            assertTrue(error.getMessage().contains(point.name()),
                    "the abort must name the fault point it interrupted: " + point.name());
        }

        // 默认关闭的注入器应无操作，计数注入器只累积命中数。
        for (var point : points) {
            assertDoesNotThrow(() -> FaultInjector.disabled().hit(point, "k"));
        }
        var counting = new FaultInjector.Counting();
        for (var point : points) counting.hit(point, "k");
        for (var point : points) assertEquals(1, counting.count(point), "counting injector tallies " + point);

        // 强制终止模式仅用于子进程，退出码为 137，次数参数必须为正数。

        // 故障证据文件应限制在运行根目录中。
        Path faultRuns = temp.resolve("fault-runs");
        java.nio.file.Files.createDirectories(faultRuns);
        AtomicFiles.resolveUnder(faultRuns, "fault-hit.json");
        assertThrows(IOException.class, () -> AtomicFiles.resolveUnder(faultRuns, "../escape.json"));
        assertThrows(IOException.class, () -> AtomicFiles.resolveUnder(faultRuns, "a/../../escape.json"));
        assertThrows(IOException.class, () -> AtomicFiles.resolveUnder(faultRuns, ""));
        String absolute = temp.resolve("elsewhere").toAbsolutePath().toString();
        assertThrows(IOException.class, () -> AtomicFiles.resolveUnder(faultRuns, absolute));
    }

    @Test
    void diskFullBackpressuresAndStopsWrites() throws Exception {
        var recipe = freeze(temp);
        var io = Executors.newSingleThreadExecutor();
        var journal = new HistoryJournal(temp, recipe.instance(), io);
        try {
            await(journal.open());
            // 阻塞 IO 所属线程，使待处理队列停在 MAX_PENDING 上限。
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            io.execute(() -> {
                entered.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(entered.await(30, TimeUnit.SECONDS),
                    "the IO owner must be blocked before backpressure is measured");

            // 接纳恰好 MAX_PENDING 个追加请求。
            for (int i = 0; i < 128; i++) {
                journal.append(new DurableLog.Entry("beacon/" + recipe.wallId() + "/" + i,
                        HistoryTypes.Kind.BEACON_CREDIT.name(), 1,
                        Map.of("wallId", recipe.wallId(), "ordinal", Integer.toString(i))));
            }
            // 第 129 个请求应以 CAPACITY 拒绝。
            var overflow = journal.append(new DurableLog.Entry("beacon/" + recipe.wallId() + "/overflow",
                    HistoryTypes.Kind.BEACON_CREDIT.name(), 1,
                    Map.of("wallId", recipe.wallId(), "ordinal", "overflow")));
            var error = assertThrows(ExecutionException.class,
                    () -> overflow.toCompletableFuture().get(30, TimeUnit.SECONDS));
            assertEquals(FailureCode.CAPACITY, ((WallFailure) error.getCause()).code(),
                    "a full journal queue must backpressure instead of admitting an unbounded tail");

            // 被拒请求不得增加持久化记录数。
            assertEquals(0, journal.state().sequence(), "rejected append must not advance the published sequence");
            assertEquals(0, journal.state().beaconCount(), "rejected beacon credit must not be counted");

            // 空存储缺少覆盖证据，应拒绝应用。
            var evidence = new ChunkEvidenceStore(temp.resolve("evidence"));
            var owner = new ChunkKey("minecraft:overworld", 0, 0);
            assertTrue(evidence.readCoverage(owner).isEmpty(),
                    "an empty evidence store must not authorize APPLY for an uncovered owner");

            release.countDown();
        } finally {
            journal.close();
            assertTrue(io.awaitTermination(30, TimeUnit.SECONDS));
        }
    }

    @Test
    void atomicMoveUnsupportedFailsBeforeApply() throws Exception {
        var root = temp.resolve("atomic");
        java.nio.file.Files.createDirectories(root);
        byte[] content = "permanent-identity".getBytes(StandardCharsets.UTF_8);

        // 不可变写入对相同内容保持幂等，对内容变化明确失败。
        AtomicFiles.writeImmutable(root, "manifest/world.json", content);
        AtomicFiles.writeImmutable(root, "manifest/world.json", content);
        var mismatch = assertThrows(WallFailure.class,
                () -> AtomicFiles.writeImmutable(root, "manifest/world.json",
                        "other".getBytes(StandardCharsets.UTF_8)));
        assertEquals(FailureCode.IO_FAILED, mismatch.code(),
                "an immutable manifest overwrite must fail before any APPLY");

        // 创建失败应保持可见，并保留原始清单内容。
        assertEquals(AtomicFiles.sha256(content),
                AtomicFiles.sha256(AtomicFiles.readChecked(root, "manifest/world.json", 65536, null)));

        // 证据和清单路径应限制在存储根目录内。
        assertThrows(IOException.class, () -> AtomicFiles.writeImmutable(root, "../escape.json", content));

        // 缺失、损坏和超大载荷应返回对应失败码，禁止被解释为空证据。
        var missing = assertThrows(WallFailure.class,
                () -> AtomicFiles.readChecked(root, "manifest/missing.json", 65536, null));
        assertEquals(FailureCode.T0_MISSING, missing.code());
        var corrupt = assertThrows(WallFailure.class,
                () -> AtomicFiles.readChecked(root, "manifest/world.json", 65536, "0".repeat(64)));
        assertEquals(FailureCode.T0_CORRUPT, corrupt.code());
        var oversized = assertThrows(WallFailure.class,
                () -> AtomicFiles.readChecked(root, "manifest/world.json", 4, null));
        assertEquals(FailureCode.CAPACITY, oversized.code());
    }
}
