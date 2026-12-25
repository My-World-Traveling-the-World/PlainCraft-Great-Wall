package local.plaincraft.greatwall.planning;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.FailureCode;
import local.plaincraft.greatwall.model.WallTypes.SegmentKey;
import local.plaincraft.greatwall.model.WallTypes.SegmentPlan;
import local.plaincraft.greatwall.model.WallTypes.Station;
import local.plaincraft.greatwall.model.WallTypes.StationTable;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class PlannerCacheIoTest {
    @TempDir java.nio.file.Path directory;

    @Test void optionalWritesCannotUseTheAdmissionReservedForFinalPlansAndStructureEvidence() throws Exception {
        var pump = new ManualExecutor();
        var disk = new ManualExecutor();
        var state = new ConcurrentHashMap<String, Long>();
        var recipe = PlanningFixtures.recipe(19);
        var store = new SegmentCacheStore(directory, recipe);
        var failures = new ArrayList<WallFailure>();
        var io = new PlannerCacheIo(pump, disk, store, state, failures::add);
        for (int i = 0; i < 128; i++) {
            io.persist(PlanningFixtures.geometry(recipe, i, java.util.Optional.empty()));
        }
        io.persist(PlanningFixtures.geometry(recipe, 128, java.util.Optional.empty()));
        assertEquals(128L, state.get("io-pending"), "可选缓存仍须有界");
        var finalPlans = io.persistFinalPlans(List.of());
        var structures = io.verifyStructureEvidence(0, PlanningFixtures.HASH);
        assertFalse(finalPlans.isDone(), "可选缓存满额时最终计划必须仍可排队");
        assertFalse(structures.isDone(), "结构证据不能被可选缓存占满额度");
        assertEquals(130L, state.get("io-pending"));
        assertEquals(1L, state.get("cache-backpressure"));

        while (!finalPlans.isDone() || !structures.isDone()) {
            pump.runAll();
            disk.runAll();
        }
        pump.runAll();
        finalPlans.join();
        structures.join();
        assertTrue(failures.isEmpty());
        assertTrue(store.readGeometry(new SegmentKey(recipe.recipeHash(), recipe.dimension(), 0)).isEmpty(),
                "结构证据撤销须排在原始几何写入之后，保持磁盘 FIFO");
        assertTrue(store.readGeometry(new SegmentKey(recipe.recipeHash(), recipe.dimension(), 127)).isPresent());
        assertEquals(0L, state.get("io-pending"));
    }

    @Test void requiredAdmissionExhaustionHasTheSameFailureContractAsDiskRejection() {
        var pump = new ManualExecutor();
        var state = new ConcurrentHashMap<String, Long>();
        var failures = new ArrayList<WallFailure>();
        var io = new PlannerCacheIo(pump, task -> fail("推进前不能派发"), null, state, failures::add);
        var admitted = new ArrayList<java.util.concurrent.CompletableFuture<Void>>();
        for (int i = 0; i < 128; i++) admitted.add(io.persistFinalPlans(List.of()));
        var refused = io.persistFinalPlans(List.of());
        var error = assertThrows(java.util.concurrent.CompletionException.class, refused::join);
        var failure = assertInstanceOf(WallFailure.class, error.getCause());
        assertEquals(FailureCode.IO_FAILED, failure.code());
        assertInstanceOf(RejectedExecutionException.class, failure.getCause());
        assertEquals(List.of(failure), failures, "必需写入拒收必须进入统一失败通道");
        assertTrue(admitted.stream().allMatch(java.util.concurrent.CompletableFuture::isCompletedExceptionally));
        state.put("closed", 1L);
        pump.runAll();
        io.discardQueued();
        assertTrue(io.drain().isDone());
        assertEquals(0L, state.get("io-pending"));
    }

    @Test void requiredPumpRejectionPreservesItsCauseAndEndsTheRequest() {
        var state = new ConcurrentHashMap<String, Long>();
        var failures = new ArrayList<WallFailure>();
        var rejection = new RejectedExecutionException("推进执行器已停止");
        var io = new PlannerCacheIo(task -> { throw rejection; }, Runnable::run, null, state, failures::add);
        var required = io.persistFinalPlans(List.of());
        var error = assertThrows(java.util.concurrent.CompletionException.class, required::join);
        var failure = assertInstanceOf(WallFailure.class, error.getCause());
        assertEquals(FailureCode.IO_FAILED, failure.code());
        assertSame(rejection, failure.getCause());
        assertEquals(List.of(failure), failures);
        assertEquals(0L, state.get("io-pending"));
    }

    @Test void optionalReadRejectionSettlesAsAMissAndLaterReadsCanStillUseTheDisk() {
        var pump = new ManualExecutor();
        var disk = new ManualExecutor();
        var attempts = new AtomicInteger();
        var state = new ConcurrentHashMap<String, Long>();
        var failures = new ArrayList<WallFailure>();
        var recipe = PlanningFixtures.recipe(17);
        var key = new SegmentKey(recipe.recipeHash(), recipe.dimension(), 0);
        var store = new SegmentCacheStore(directory, recipe);
        var io = new PlannerCacheIo(pump, task -> {
            if (attempts.getAndIncrement() == 0) throw new RejectedExecutionException("首次磁盘排队已满");
            disk.execute(task);
        }, store, state, failures::add);

        var refused = io.readPlan(key);
        pump.runAll();
        assertTrue(refused.isDone(), "可重建缓存读被拒后必须结案，不能永久等待");
        assertTrue(refused.join().isEmpty());
        assertTrue(failures.isEmpty(), "单次缓存读取拒绝不能终止整个规划器");
        assertFalse(state.containsKey("cache-disabled"), "瞬时排队拒绝后仍允许下一次命中");
        var next = io.readGeometry(key);
        pump.runAll();
        disk.runAll();
        pump.runAll();
        assertTrue(next.isDone());
        assertTrue(next.join().isEmpty());
        assertEquals(2, attempts.get());
        assertEquals(0L, state.get("io-pending"));
    }

    @Test void closeSettlesReadsWaitingBehindAnInFlightWrite() {
        var pump = new ManualExecutor();
        var disk = new ManualExecutor();
        var state = new ConcurrentHashMap<String, Long>();
        var io = new PlannerCacheIo(pump, disk, null, state, unexpected -> fail(unexpected));
        io.execute(() -> {});
        var key = new SegmentKey(PlanningFixtures.HASH, "minecraft:overworld", 0);
        var pending = io.readPlan(key);
        pump.runAll();
        assertFalse(pending.isDone());
        state.put("closed", 1L);
        io.discardQueued();
        assertTrue(pending.isDone(), "关闭时必须结束尚未送往磁盘的可选读");
        assertTrue(pending.join().isEmpty());
        disk.runAll();
        pump.runAll();
        assertTrue(io.drain().isDone());
        assertEquals(0L, state.get("io-pending"));
    }

    @Test void optionalReadRejectionDoesNotHideTheRequiredWriteQueuedBehindIt() {
        var pump = new ManualExecutor();
        var state = new ConcurrentHashMap<String, Long>();
        var failures = new ArrayList<WallFailure>();
        var io = new PlannerCacheIo(pump, task -> {
            throw new RejectedExecutionException("磁盘队列拒绝");
        }, null, state, failures::add);
        var optional = io.readPlan(new SegmentKey(PlanningFixtures.HASH, "minecraft:overworld", 0));
        var required = io.persistFinalPlans(List.of());
        pump.runAll();
        assertTrue(optional.isDone());
        assertTrue(optional.join().isEmpty());
        assertTrue(required.isCompletedExceptionally(), "最终计划落盘失败仍须阻止发布");
        assertEquals(1, failures.size());
        assertEquals(FailureCode.IO_FAILED, failures.getFirst().code());
        assertEquals(0L, state.get("io-pending"));
    }

    @Test void closeBeforePumpAdmissionSettlesTheReadAndReturnsItsCapacity() {
        var pump = new ManualExecutor();
        var state = new ConcurrentHashMap<String, Long>();
        var io = new PlannerCacheIo(pump, task -> fail("关闭后不能提交磁盘任务"),
                null, state, unexpected -> fail(unexpected));
        var optional = io.readGeometry(new SegmentKey(PlanningFixtures.HASH, "minecraft:overworld", 0));
        state.put("closed", 1L);
        pump.runAll();
        assertTrue(optional.isDone());
        assertTrue(optional.join().isEmpty());
        assertTrue(io.drain().isDone());
        assertEquals(0L, state.get("io-pending"));
    }

    @Test void closingReturnsQueuedAndInFlightCapacityExactlyOnce() {
        var pump = new ManualExecutor();
        var disk = new ManualExecutor();
        var state = new ConcurrentHashMap<String, Long>();
        var writes = new ArrayList<Integer>();
        var io = new PlannerCacheIo(pump, disk, null, state, unexpected -> fail(unexpected));
        for (int i = 0; i < 128; i++) {
            int value = i;
            io.execute(() -> writes.add(value));
        }
        assertThrows(RejectedExecutionException.class, () -> io.execute(() -> fail("超出额度")));
        pump.runAll();
        assertEquals(1, disk.tasks.size(), "磁盘执行器只接收一个操作");
        disk.tasks.removeFirst().run();
        pump.runAll();
        assertEquals(1, disk.tasks.size());
        assertEquals(127L, state.get("io-pending"));

        // 关闭时同时有尚未入队、已入队、已送磁盘三种请求，只有第三种可以执行。
        io.execute(() -> fail("关闭后不能入队"));
        state.put("closed", 1L);
        pump.execute(io::discardQueued);
        pump.runAll();
        assertEquals(1L, state.get("io-pending"));
        disk.runAll();
        pump.runAll();
        assertEquals(0L, state.get("io-pending"));
        assertEquals(List.of(0, 1), writes, "关闭前派发的请求按 FIFO 写入");
        assertThrows(RejectedExecutionException.class, () -> io.execute(() -> fail("已关闭")));
    }

    @Test void diskRejectionReturnsCapacityAndPreservesCause() {
        var pump = new ManualExecutor();
        var state = new ConcurrentHashMap<String, Long>();
        var rejected = new RejectedExecutionException("磁盘已停止");
        var failures = new ArrayList<WallFailure>();
        var io = new PlannerCacheIo(pump, task -> { throw rejected; }, null, state, failures::add);
        // 用确定性的磁盘拒绝验证致命结案，而不是等超时判断队列是否泄漏。
        io.execute(() -> fail("被拒任务不能执行"));
        pump.runAll();
        assertEquals(0L, state.get("io-pending"));
        assertEquals(1L, state.get("cache-disabled"));
        assertEquals(FailureCode.IO_FAILED, failures.getFirst().code());
        assertSame(rejected, failures.getFirst().getCause());
    }

    @Test void closingSettlesFinalWritesThatWereWaitingBehindAnotherDiskOperation() {
        var pump = new ManualExecutor();
        var disk = new ManualExecutor();
        var state = new ConcurrentHashMap<String, Long>();
        var io = new PlannerCacheIo(pump, disk, null, state, unexpected -> fail(unexpected));
        io.execute(() -> {});
        var finalWrite = io.persistFinalPlans(List.of());
        pump.runAll();
        assertFalse(finalWrite.isDone());
        state.put("closed", 1L);
        io.discardQueued();
        assertTrue(finalWrite.isDone(), "关闭必须立即结案仍在排队的最终计划");
        var failure = assertThrows(java.util.concurrent.CompletionException.class, finalWrite::join);
        assertEquals(FailureCode.CLOSED, ((WallFailure) failure.getCause()).code());
        disk.runAll();
        pump.runAll();
        assertEquals(0L, state.get("io-pending"));
    }

    @Test void drainWaitsForTheInFlightDiskTaskAfterClose() {
        var pump = new ManualExecutor();
        var disk = new ManualExecutor();
        var state = new ConcurrentHashMap<String, Long>();
        var io = new PlannerCacheIo(pump, disk, null, state, unexpected -> fail(unexpected));
        io.execute(() -> { });
        pump.runAll();
        state.put("closed", 1L);
        io.discardQueued();
        assertFalse(io.drain().isDone(), "已送入磁盘线程的任务未完成前不能报告排空");
        disk.runAll();
        pump.runAll();
        assertTrue(io.drain().isDone());
    }

    @Test void aRequiredWriteReportsDiskRejectionWithoutWaitingForTheFatalHandlerToClose() {
        var pump = new ManualExecutor();
        var state = new ConcurrentHashMap<String, Long>();
        var rejection = new RejectedExecutionException("磁盘执行器拒绝");
        var failures = new ArrayList<WallFailure>();
        var io = new PlannerCacheIo(pump, task -> { throw rejection; }, null, state, failures::add);
        var finalWrite = io.persistFinalPlans(List.of());
        pump.runAll();
        assertTrue(finalWrite.isDone(), "磁盘拒绝必须立即结案最终计划");
        var failure = assertThrows(java.util.concurrent.CompletionException.class, finalWrite::join);
        assertEquals(FailureCode.IO_FAILED, ((WallFailure) failure.getCause()).code());
        assertSame(rejection, failure.getCause().getCause());
        assertEquals(1, failures.size());
        assertEquals(0L, state.get("io-pending"));
    }

    @Test void aRequiredAtomicWriteFailureSettlesAndCanBeRetriedAfterTheTargetIsReleased() throws Exception {
        var pump = new ManualExecutor();
        var disk = new ManualExecutor();
        var state = new ConcurrentHashMap<String, Long>();
        var failures = new ArrayList<WallFailure>();
        var recipe = PlanningFixtures.recipe(27);
        var store = new SegmentCacheStore(directory, recipe);
        store.writeGeometry(PlanningFixtures.geometry(recipe, 0, java.util.Optional.empty()));
        java.nio.file.Path marker;
        try (var files = java.nio.file.Files.walk(directory)) {
            marker = files.filter(path -> path.getFileName().toString().equals("segment_0.geometry"))
                    .findFirst().orElseThrow().resolveSibling("segment_0.structures");
        }
        java.nio.file.Files.createDirectory(marker);
        var occupant = marker.resolve("occupied");
        java.nio.file.Files.writeString(occupant, "暂时占用");
        var io = new PlannerCacheIo(pump, disk, store, state, failures::add);
        var refused = io.verifyStructureEvidence(0, PlanningFixtures.HASH);
        pump.runAll();
        disk.runAll();
        pump.runAll();
        var error = assertThrows(java.util.concurrent.CompletionException.class, refused::join);
        assertInstanceOf(java.io.IOException.class, error.getCause());
        assertTrue(failures.isEmpty(), "实际写入失败由请求拥有者结案，不能当作执行器已关闭");
        assertEquals(0L, state.get("io-pending"));
        java.nio.file.Files.delete(occupant);
        java.nio.file.Files.delete(marker);

        var retried = io.verifyStructureEvidence(0, PlanningFixtures.HASH);
        pump.runAll();
        disk.runAll();
        pump.runAll();
        retried.join();
        assertEquals(PlanningFixtures.HASH, java.nio.file.Files.readString(marker));
        assertEquals(0L, state.get("io-pending"));
        state.put("closed", 1L);
        io.discardQueued();
        assertTrue(io.drain().isDone());
    }

    @Test void optionalAtomicFailureDoesNotSkipFinalPlanFailureOrItsExplicitRetry() throws Exception {
        var pump = new ManualExecutor();
        var disk = new ManualExecutor();
        var state = new ConcurrentHashMap<String, Long>();
        var failures = new ArrayList<WallFailure>();
        var recipe = PlanningFixtures.recipe(28);
        var store = new SegmentCacheStore(directory, recipe);
        var geometry = PlanningFixtures.geometry(recipe, 0, java.util.Optional.empty());
        store.writeGeometry(geometry);
        java.nio.file.Path geometryPointer;
        try (var files = java.nio.file.Files.walk(directory)) {
            geometryPointer = files.filter(path -> path.getFileName().toString().equals("segment_0.geometry"))
                    .findFirst().orElseThrow();
        }
        java.nio.file.Files.delete(geometryPointer);
        java.nio.file.Files.createDirectory(geometryPointer);
        java.nio.file.Files.writeString(geometryPointer.resolve("occupied"), "keep optional target");
        var planPointer = geometryPointer.resolveSibling("segment_0.plan");
        java.nio.file.Files.createDirectory(planPointer);
        var occupant = planPointer.resolve("occupied");
        java.nio.file.Files.writeString(occupant, "keep final target");
        var io = new PlannerCacheIo(pump, disk, store, state, failures::add);
        io.persist(geometry);
        pump.runAll();
        disk.runAll();
        pump.runAll();
        assertEquals(1L, state.get("cache-disabled"));
        assertTrue(failures.isEmpty(), "可重建写入失败不能终止已有完整结果");

        var prefix = PrefixSummaryIndex.origin();
        var stations = new StationTable(List.of(
                new Station(0, geometry.points().getFirst(), geometry.start().walkY(), 0),
                new Station(geometry.localSQ8().getLast(), geometry.points().getLast(), geometry.end().walkY(), 0)),
                List.of(), PlanningFixtures.HASH);
        stations = new StationTable(stations.stations(), stations.breaks(), CanonicalCodec.hashStations(stations));
        var draft = new SegmentPlan(geometry, prefix, stations, List.of(), PlanningFixtures.HASH);
        var plan = new SegmentPlan(geometry, prefix, stations, List.of(),
                DeterministicHash.sha256(CanonicalCodec.plan(draft)));
        var refused = io.persistFinalPlans(List.of(plan));
        pump.runAll();
        disk.runAll();
        pump.runAll();
        var error = assertThrows(java.util.concurrent.CompletionException.class, refused::join);
        assertInstanceOf(java.io.IOException.class, error.getCause(), "必需计划失败不能被缓存禁用状态掩盖");
        assertEquals("keep final target", java.nio.file.Files.readString(occupant));
        assertEquals(0L, state.get("io-pending"));
        try (var files = java.nio.file.Files.walk(directory)) {
            assertFalse(files.anyMatch(path -> path.toString().endsWith(".tmp")));
        }

        java.nio.file.Files.delete(occupant);
        java.nio.file.Files.delete(planPointer);
        var retry = io.persistFinalPlans(List.of(plan));
        pump.runAll();
        disk.runAll();
        pump.runAll();
        retry.join();
        assertEquals(plan, new SegmentCacheStore(directory, recipe).readPlan(geometry.key()).orElseThrow());
        assertEquals("keep optional target", java.nio.file.Files.readString(geometryPointer.resolve("occupied")));
        assertEquals(0L, state.get("io-pending"));
        assertTrue(failures.isEmpty());
    }

    private static final class ManualExecutor implements Executor {
        final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        @Override public void execute(Runnable task) { tasks.addLast(task); }
        void runAll() { while (!tasks.isEmpty()) tasks.removeFirst().run(); }
    }
}
