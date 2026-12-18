package local.plaincraft.greatwall.terrain;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** 限制共用 {@link OracleLane} 的采样批次。结构扫描和区块编译各自管理并行度。 */
public final class StageBudget {
    /** 按可用处理器和采样并发上界取许可数，最少四个。 */
    private static final int PERMITS = Math.max(4, Math.min(LanePolicy.MAX_LANES,
            Math.max(Runtime.getRuntime().availableProcessors() - 2, LanePolicy.laneCeiling())));
    private static final long WAIT_MILLIS = Long.getLong("greatwall.stageBudgetWaitMillis", 2_000L);
    private static final Semaphore SLOTS = new Semaphore(PERMITS, true);
    private static final AtomicLong OVERFLOWS = new AtomicLong();
    private static final AtomicLong ACQUIRED = new AtomicLong();

    private StageBudget() {}

    /** 同时持有许可的批次上限。 */
    public static int permits() { return PERMITS; }

    /** 累计成功获取许可的批次数。 */
    public static long acquired() { return ACQUIRED.get(); }

    /** 累计等候超时而继续执行的批次数，中断单独处理。 */
    public static long overflows() { return OVERFLOWS.get(); }

    /** 等待超时或中断时返回 false。调用方仅在取得许可时释放。 */
    public static boolean acquireSlot() {
        try {
            if (SLOTS.tryAcquire(WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
                ACQUIRED.incrementAndGet();
                return true;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        OVERFLOWS.incrementAndGet();
        return false;
    }

    /** 归还已取得的采样许可。 */
    public static void releaseSlot() { SLOTS.release(); }
}
