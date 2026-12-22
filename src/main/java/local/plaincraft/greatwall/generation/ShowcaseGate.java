package local.plaincraft.greatwall.generation;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.compat.road.WallRoadGuard;

/** 按展台构件登记与完成计数控制道路前置等待，未完成构件最多等待五分钟。 */
public final class ShowcaseGate {
    private static final long DEADLINE_MILLIS = 300_000L;

    private static final AtomicInteger PENDING = new AtomicInteger();
    private static final Map<String, Integer> PENDING_BY_NAME = new ConcurrentHashMap<>();
    private static volatile boolean active;
    private static volatile boolean completed;
    private static volatile long armedAt;

    private ShowcaseGate() {
    }

    /** 登记一个道路启动前需完成的构件。 */
    public static void expect() {
        expect(null);
    }

    /** 登记具名构件，名称用于超时诊断。 */
    public static void expect(String name) {
        active = true;
        if (armedAt == 0L) armedAt = System.currentTimeMillis();
        PENDING.incrementAndGet();
        if (name != null && !name.isBlank()) {
            PENDING_BY_NAME.merge(name, 1, Integer::sum);
        }
    }

    /** 记录一个构件完成。 */
    public static void done() {
        finishOne(null);
    }

    public static void done(String name) {
        finishOne(name);
    }

    private static void finishOne(String name) {
        if (name != null && !name.isBlank()) {
            Integer count = PENDING_BY_NAME.get(name);
            if (count == null || count <= 0) {
                GreatWallMod.LOGGER.warn(
                        "[GreatWall:road] SHOWCASE_GATE_DONE_UNEXPECTED name={} (no matching expect; ignored)", name);
                return;
            }
            if (count == 1) PENDING_BY_NAME.remove(name);
            else PENDING_BY_NAME.put(name, count - 1);
        }
        int left = PENDING.decrementAndGet();
        if (left < 0) {
            PENDING.set(0);
            GreatWallMod.LOGGER.warn("[GreatWall:road] SHOWCASE_GATE_DONE_UNEXPECTED (no matching expect(); counter clamped to 0)");
            return;
        }
        if (left == 0) {
            completed = true;
            GreatWallMod.LOGGER.info("[GreatWall:road] SHOWCASE_GATE_OPEN after {}ms (all pieces stamped)",
                    System.currentTimeMillis() - armedAt);
        }
    }

    /** 重画前清空计数、启动时间和活动标记，供新一轮登记使用。 */
    public static void reset() {
        int before = PENDING.getAndSet(0);
        PENDING_BY_NAME.clear();
        armedAt = 0L;
        active = false;
        completed = false;
        GreatWallMod.LOGGER.info("[GreatWall:road] SHOWCASE_GATE_RESET pendingWas={}", before);
    }

    /** 道路仍需等待时返回真，超时后停止等待。 */
    public static boolean pending() {
        if (!active) return false;
        int left = PENDING.get();
        if (left <= 0) return false;
        long elapsed = System.currentTimeMillis() - armedAt;
        if (elapsed > DEADLINE_MILLIS) {
            PENDING.set(0);
            GreatWallMod.LOGGER.warn("[GreatWall:road] SHOWCASE_GATE_OPEN forced after {}ms ({} pieces never finished, pending={})",
                    elapsed, left, PENDING_BY_NAME.keySet());
            PENDING_BY_NAME.clear();
            return false;
        }
        return true;
    }

    /** 全部已登记构件正常调用 {@link #done()} 后返回真。 */
    public static boolean completed() {
        return completed;
    }

    /** 返回尚未完成的构件数量，供诊断使用。 */
    public static int remaining() {
        return PENDING.get();
    }
}
