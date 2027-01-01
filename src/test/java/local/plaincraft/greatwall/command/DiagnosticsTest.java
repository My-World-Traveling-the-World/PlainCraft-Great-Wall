package local.plaincraft.greatwall.command;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import io.netty.buffer.Unpooled;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import local.plaincraft.greatwall.diagnostics.DebugPayload;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.AtomicFiles;
import local.plaincraft.greatwall.persistence.HistoryJournal;
import local.plaincraft.greatwall.persistence.HistoryTypes;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.persistence.WorldManifest;
import local.plaincraft.greatwall.planning.PlannerScheduler;
import local.plaincraft.greatwall.planning.PlanningFixtures;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 验证诊断导出的路径约束、持久化回放边界与调试负载编解码。 */
class DiagnosticsTest {
    private static final UUID SESSION = new UUID(Long.MIN_VALUE, Long.MAX_VALUE);
    private static final Point3i POINT = new Point3i(-1_000_000, 5999, 1_000_000);

    @TempDir Path temp;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static RegistryFriendlyByteBuf buffer() {
        return new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
    }

    @Test
    void rangeCrossingTheWallEndReturnsAlreadyAcquiredLeases() throws Exception {
        var recipe = PlanningFixtures.recipe(0, 1 << 30, 0, 7000);
        try (var planner = new PlannerScheduler(recipe, () -> AnalyticTerrainOracle.ridge(true),
                new SegmentCacheStore(temp.resolve("range-cache"), recipe), Runnable::run)) {
            // 只有前两段落在冻结边界内，暂缓实际规划以隔离命令持有的租约。
            planner.prepareStructuresWith(segment -> new java.util.concurrent.CompletableFuture<>());
            for (var priority : List.of(Priority.PLAYER, Priority.BACKGROUND)) {
                assertThrows(CommandSyntaxException.class, () -> GreatWallCommands.acquirePlans(planner, 0, 3, priority));
                assertEquals(0L, planner.diagnostics().get("leases"));
            }
        }
    }

    @Test
    void rangeAndPathTraversalAreRejected() throws Exception {
        Path exportsRoot = temp.resolve("greatwall-exports");
        Path other = temp.resolve("elsewhere");
        java.nio.file.Files.createDirectories(exportsRoot);

        // 导出文件以任务 UUID 命名，越过导出根目录的相对路径应被拒绝。
        assertThrows(IOException.class, () -> AtomicFiles.resolveUnder(exportsRoot, "../escape.json"),
                "a path escaping the export root must be rejected");
        assertThrows(IOException.class, () -> AtomicFiles.resolveUnder(exportsRoot, "a/../../escape.json"),
                "a normalized path escaping the export root must be rejected");
        assertThrows(IOException.class, () -> AtomicFiles.resolveUnder(exportsRoot, "..\\escape.json"),
                "a backslash path escaping the export root must be rejected");
        assertThrows(IOException.class, () -> AtomicFiles.resolveUnder(exportsRoot, ""),
                "a blank relative path must be rejected");
        assertThrows(IOException.class, () -> AtomicFiles.resolveUnder(exportsRoot, null),
                "a null relative path must be rejected");
        assertThrows(IOException.class,
                () -> AtomicFiles.resolveUnder(exportsRoot, other.toAbsolutePath().toString()),
                "an absolute injected path must be rejected");

        // 路径注入不能在导出根目录外创建文件。
        try {
            AtomicFiles.writeImmutable(exportsRoot, "../escaped.json",
                    "x".getBytes(StandardCharsets.UTF_8));
            fail("writeImmutable must reject an escaping relative path before any APPLY");
        } catch (IOException expected) {
            // 核对越界写入未发生。
        }
        assertFalse(other.resolve("escaped.json").toFile().exists(),
                "no file may be written outside the confined export root");

        // 在持久化日志的所属 IO 线程上验证负索引回放边界。
        var recipe = freeze(temp.resolve("world"));
        var io = Executors.newSingleThreadExecutor();
        var journal = new HistoryJournal(temp.resolve("world"), recipe.instance(), io);
        try {
            await(journal.open());
            var negative = assertThrows(ExecutionException.class,
                    () -> io.submit(() -> journal.replay(HistoryTypes.Kind.BEACON_CREDIT.name(), -1, 1))
                            .get(30, TimeUnit.SECONDS),
                    "a negative replay index must be rejected on the IO owner");
            assertEquals(IllegalArgumentException.class, negative.getCause().getClass());
            var zero = assertThrows(ExecutionException.class,
                    () -> io.submit(() -> journal.replay(HistoryTypes.Kind.BEACON_CREDIT.name(), 0, 0))
                            .get(30, TimeUnit.SECONDS),
                    "a non-positive replay limit must be rejected on the IO owner");
            assertEquals(IllegalArgumentException.class, zero.getCause().getClass());
        } finally {
            journal.close();
            assertTrue(io.awaitTermination(30, TimeUnit.SECONDS));
        }
    }

    @Test
    void payloadUsesThreeIntsAndBounds() {
        var value = new DebugPayload(SESSION, 123L, 0, 1,
                List.of(new DebugPayload.Line(POINT, new Point3i(Integer.MAX_VALUE, 6000, Integer.MIN_VALUE),
                        0xff00ff00)),
                List.of(new DebugPayload.Box(new Bounds(-16, 5999, -16, 16, 6001, 16), 0x8000ffff)),
                List.of(new DebugPayload.Label(POINT, "edge")));
        var buffer = buffer();
        try {
            DebugPayload.CODEC.encode(buffer, value);
            // Y=5999 以独立整数坐标编码，往返后保持原值。
            assertEquals(5999, buffer.getInt(40));
            assertEquals(POINT.y(), buffer.getInt(40));
            assertEquals(value, DebugPayload.CODEC.decode(buffer));
            assertEquals(0, buffer.readableBytes());
        } finally {
            buffer.release();
        }

        // 在分配大数组前检查声明的数量上限。
        assertThrows(IllegalArgumentException.class,
                () -> new DebugPayload(SESSION, 0, 0, 1,
                        java.util.Collections.nCopies(257, new DebugPayload.Line(POINT, POINT, 0)),
                        List.of(), List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new DebugPayload(SESSION, 0, 0, 1,
                        java.util.Collections.nCopies(Integer.MAX_VALUE, new DebugPayload.Line(POINT, POINT, 0)),
                        List.of(), List.of()));

        // 最大合法页面由 256 行、64 个框和 32 个标签组成，每段文本最多 128 个 UTF-8 字节。
        // 编码结果为 13612 字节，低于 32 KiB 传输上限。
        var maxLabel = new DebugPayload.Label(POINT, "x".repeat(128));
        var maxPage = new DebugPayload(SESSION, 0, 0, 1,
                java.util.Collections.nCopies(256, new DebugPayload.Line(POINT, POINT, 0)),
                java.util.Collections.nCopies(64, new DebugPayload.Box(new Bounds(0, 0, 0, 1, 1, 1), 0)),
                java.util.Collections.nCopies(32, maxLabel));
        var maxBuffer = buffer();
        try {
            DebugPayload.CODEC.encode(maxBuffer, maxPage);
            assertEquals(13_612, maxBuffer.writerIndex());
            assertTrue(maxBuffer.writerIndex() <= 32_768,
                    "the bounded count limits must keep the wire page under 32 KiB");
        } finally {
            maxBuffer.release();
        }

        // 解码在分配列表前拒绝越界的声明数量。
        for (int count : new int[] {-1, 257, Integer.MAX_VALUE}) {
            var wire = buffer();
            try {
                wire.writeLong(SESSION.getMostSignificantBits());
                wire.writeLong(SESSION.getLeastSignificantBits());
                wire.writeLong(123L);
                wire.writeInt(0);
                wire.writeInt(1);
                wire.writeInt(count);
                assertThrows(IllegalArgumentException.class, () -> DebugPayload.CODEC.decode(wire),
                        "a declared line count of " + count + " must be rejected before allocation");
            } finally {
                wire.release();
            }
        }
    }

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
}
