package local.plaincraft.greatwall.terrain;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.Supplier;
import local.plaincraft.greatwall.diagnostics.StageTrace;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.FailureCode;

/** 单会话采样通道持有一个原生生产方，关闭时等待生产方实际退出。 */
public final class OracleLane implements AutoCloseable {
    private static final ThreadLocal<OracleLane> INITIALIZING = new ThreadLocal<>();
    /** 通道允许排队的批次数量上限，达到上限后提交方等待空位。 */
    private static final int MAX_QUEUED_BATCHES = 256;
    /** 提交方等待队列空位时的轮询间隔。 */
    private static final long LANE_QUEUE_POLL_MILLIS = 5L;
    private final UUID session;
    private final int index;
    private final String fingerprint;
    private final Supplier<NaturalTerrainOracle> factory;
    private final ExecutorService executor;
    private final StageTrace trace;
    private final ConcurrentHashMap<String, Long> state = new ConcurrentHashMap<>();
    private final CompletableFuture<Void> ready = new CompletableFuture<>();
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    // 准入锁只保护提交顺序，初始化和采样在专属执行器上执行。
    private final Object admission = new Object();
    private NaturalTerrainOracle oracle;
    private Throwable producerFailure;
    private volatile boolean working;

    /** 初始化和实际执行均算忙，排队或等待预算许可不算执行。 */
    public boolean working() { return working; }

    public OracleLane(UUID session, int index, String fingerprint, Supplier<NaturalTerrainOracle> factory) {
        this.session = Objects.requireNonNull(session);
        if (index < 0 || index >= LanePolicy.MAX_LANES) {
            throw new IllegalArgumentException("oracle lane index 0.." + (LanePolicy.MAX_LANES - 1));
        }
        this.index = index; this.fingerprint = Objects.requireNonNull(fingerprint);
        this.factory = Objects.requireNonNull(factory);
        trace = new StageTrace(session);
        executor = Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, "pgw-oracle-" + index + "-" + session);
            thread.setDaemon(true); return thread;
        });
    }

    /** 返回独立结果视图，取消该视图不取消通道唯一的初始化。 */
    public CompletableFuture<Void> start() {
        trace.assertOutsideLock();
        synchronized (admission) {
            if (state.containsKey("closed")) return CompletableFuture.failedFuture(closedFailure());
            if (state.putIfAbsent("initializing", 1L) == null) executor.execute(this::initialize);
        }
        return ready.copy();
    }

    /** 采样器和游标留在所属通道，任务在该通道中执行后返回结果。 */
    public <T> CompletableFuture<T> submit(Function<NaturalTerrainOracle, T> action) {
        Objects.requireNonNull(action);
        trace.assertOutsideLock();
        var result = new CompletableFuture<T>();
        // 队列满时有界等待空位，超时或被中断后返回明确失败。
        long waitMillis = Long.getLong("greatwall.oracleLaneWaitMillis", 30_000L);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(waitMillis);
        while (true) {
            synchronized (admission) {
                if (state.containsKey("closed")) return CompletableFuture.failedFuture(closedFailure());
                if (state.getOrDefault("queued", 0L) < MAX_QUEUED_BATCHES) {
                    start();
                    state.merge("queued", 1L, Long::sum);
                    executor.execute(() -> {
                        // 预热与精采共用 StageBudget 并发许可，执行后归还。
                        boolean slot = StageBudget.acquireSlot();
                        working = true;
                        try {
                            if (state.containsKey("closed")) throw closedFailure();
                            if (producerFailure != null) throw new WallFailure(FailureCode.UNSUPPORTED_ADAPTER,
                                    "oracle lane producer failed", producerFailure);
                            if (oracle == null) throw new IllegalStateException("initialization did not publish an owner-local oracle");
                            trace.assertOutsideLock();
                            result.complete(action.apply(oracle));
                        } catch (Throwable failure) {
                            // 动作失败可能留下未完成游标，记录生产方失败并阻止后续动作继续使用该采样器。
                            producerFailure = failure;
                            state.merge("action-failures", 1L, Long::sum);
                            result.completeExceptionally(failure);
                        } finally {
                            working = false;
                            if (slot) StageBudget.releaseSlot();
                            state.compute("queued", (key, count) -> count - 1);
                        }
                    });
                    return result;
                }
            }
            if (System.nanoTime() >= deadline) {
                return CompletableFuture.failedFuture(new WallFailure(FailureCode.CAPACITY,
                        "oracle lane queue capacity (waited " + waitMillis + " ms)"));
            }
            try {
                Thread.sleep(LANE_QUEUE_POLL_MILLIS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return CompletableFuture.failedFuture(new WallFailure(FailureCode.CAPACITY,
                        "interrupted while waiting for oracle lane capacity", interrupted));
            }
        }
    }

    public UUID session() { return session; }
    public int index() { return index; }
    public String fingerprint() { return fingerprint; }
    public Map<String, Long> diagnostics() {
        var result = new java.util.HashMap<>(state);
        trace.counts().forEach((key, value) -> result.put("sentinel-" + key, value));
        // 报告会话噪声单元缓存的实际命中与未命中计数。
        if (oracle instanceof CpuTerrainOracle cpu) {
            result.put("chunk-cache-hits", cpu.chunkCacheHits());
            result.put("chunk-cache-misses", cpu.chunkCacheMisses());
            // 合并当前采样耗时与保留的诊断键，供规划器按通道汇总。
            result.putAll(cpu.costModel());
        }
        return Map.copyOf(result);
    }
    public CompletableFuture<Void> drain() { return drained.copy(); }

    /** 原生构造必须在专属通道的初始化动作内执行，且位于区域锁外。 */
    public static void assertNativeInitialization() {
        var lane = INITIALIZING.get();
        if (lane == null) throw new IllegalStateException("native oracle initialization requires an explicit OracleLane future");
        lane.trace.assertOutsideLock();
        String thread = Thread.currentThread().getName();
        if (!thread.equals("pgw-oracle-" + lane.index + "-" + lane.session)) {
            lane.state.merge("forbidden-init-thread", 1L, Long::sum);
            throw new IllegalStateException("native initialization outside its dedicated lane");
        }
    }

    /** CPU 构造分配私有 RandomState 前消费一次性构造许可。 */
    public static void claimNativeInitialization() {
        assertNativeInitialization();
        var lane = INITIALIZING.get();
        if (lane.state.containsKey("closed") || lane.state.putIfAbsent("native-constructions", 1L) != null) {
            throw new IllegalStateException("native construction permit is closed or already consumed on this lane");
        }
    }

    private void initialize() {
        long started = System.nanoTime();
        working = true;
        Throwable failure = null;
        INITIALIZING.set(this);
        try {
            assertNativeInitialization();
            if (state.containsKey("closed")) throw closedFailure();
            state.merge("factory-calls", 1L, Long::sum);
            oracle = Objects.requireNonNull(factory.get(), "oracle factory returned null");
            if (!fingerprint.equals(oracle.fingerprint())) {
                throw new WallFailure(FailureCode.RECIPE_MISMATCH, "lane oracle fingerprint mismatch");
            }
            if (state.containsKey("closed")) throw closedFailure();
            state.put("ready", 1L);
        } catch (Throwable error) {
            failure = error;
            producerFailure = error;
            state.merge("initialization-failures", 1L, Long::sum);
        } finally {
            working = false;
            state.put("initialization-nanos", System.nanoTime() - started);
            INITIALIZING.remove();
        }
        // 完成异步结果可能内联执行外部回调，须先撤销当前线程的初始化上下文。
        if (failure == null) ready.complete(null); else ready.completeExceptionally(failure);
    }

    @Override public void close() {
        synchronized (admission) {
            if (state.putIfAbsent("closed", 1L) != null) return;
            ready.completeExceptionally(closedFailure());
            Runnable drain = () -> {
                try {
                    if (oracle != null) { oracle.close(); oracle = null; state.merge("oracle-closes", 1L, Long::sum); }
                    state.put("drained", 1L);
                    drained.complete(null);
                } catch (Throwable failure) { drained.completeExceptionally(failure); }
            };
            // 在已提交的构造和采样动作之后排队关闭；执行器拒绝时同步关闭并完成排空回执。
            try {
                executor.execute(drain);
            } catch (java.util.concurrent.RejectedExecutionException stopped) {
                state.merge("drain-rejected", 1L, Long::sum);
                drain.run();
            }
            executor.shutdown();
        }
    }

    private static WallFailure closedFailure() { return new WallFailure(FailureCode.CLOSED, "oracle lane session closed"); }
}
