package local.plaincraft.greatwall.diagnostics;

import java.io.IOException;

/**
 * 崩溃一致性测试的故障注入端口。
 * 命中点抛出异常后须中止当前操作，恢复流程再处理未完成记录。
 */
public interface FaultInjector {
    /** 持久化操作中可独立中断的步骤。 */
    enum Point {
        CACHE_HALF_WRITE,
        MANIFEST_BEFORE_MOVE,
        MANIFEST_AFTER_MOVE,
        T0_BEFORE_FORCE,
        T0_AFTER_FORCE,
        HISTORY_BEFORE_APPEND,
        HISTORY_AFTER_APPEND,
        HISTORY_BEFORE_FORCE,
        HISTORY_AFTER_FORCE,
        HEAD_BEFORE_MOVE,
        HEAD_AFTER_MOVE,
        GATE_BEFORE_FIRST_WRITE,
        GATE_MID_CHUNK,
        GATE_BEFORE_ACK,
        GATE_AFTER_ACK,
        WORLD_AFTER_CLOSE,
        DISK_FULL,
        QOS_FEATURE_SKIP
    }

    /**
     * 到达指定步骤时调用，正常返回表示继续，抛出异常表示中止并等待恢复。
     *
     * @param point 当前注入点
     * @param key 持久化条目的稳定标识
     */
    void hit(Point point, String key) throws IOException;

    /** 无状态的禁用实现。 */
    static FaultInjector disabled() {
        return (point, key) -> { };
    }

    /** 仅统计命中次数，供测试和诊断使用。 */
    final class Counting implements FaultInjector {
        private final java.util.concurrent.ConcurrentHashMap<Point, java.util.concurrent.atomic.AtomicLong> counts =
                new java.util.concurrent.ConcurrentHashMap<>();

        @Override public void hit(Point point, String key) {
            counts.computeIfAbsent(point, ignored -> new java.util.concurrent.atomic.AtomicLong())
                    .incrementAndGet();
        }

        public long count(Point point) {
            var value = counts.get(point);
            return value == null ? 0L : value.get();
        }

        public java.util.Map<Point, Long> snapshot() {
            java.util.Map<Point, Long> result = new java.util.EnumMap<>(Point.class);
            counts.forEach((point, value) -> result.put(point, value.get()));
            return java.util.Map.copyOf(result);
        }
    }
}
