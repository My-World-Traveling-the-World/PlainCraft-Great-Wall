package local.plaincraft.greatwall.generation;

import java.util.LinkedHashSet;
import java.util.Set;
import local.plaincraft.greatwall.GreatWallMod;

/** 超平坦的每座正式楼台各登记一次，马道随烽火台一起完成。 */
public final class ShowcaseGate {
    private static final long DEADLINE_MILLIS = 300_000L;
    private static final Set<String> PENDING = new LinkedHashSet<>();
    private static long armedAt;

    private ShowcaseGate() {}

    public static synchronized void expect(String name) {
        if (PENDING.isEmpty()) armedAt = System.currentTimeMillis();
        PENDING.add(name);
    }

    public static synchronized void done(String name) {
        if (PENDING.remove(name) && PENDING.isEmpty()) {
            GreatWallMod.LOGGER.info("[GreatWall:road] SHOWCASE_GATE_OPEN after {}ms (all pieces stamped)",
                    System.currentTimeMillis() - armedAt);
        }
    }

    public static synchronized void reset() {
        PENDING.clear();
    }

    /** 只等待已登记的展位，超时记录仍未完成的楼台名称。 */
    public static synchronized boolean pending() {
        if (PENDING.isEmpty()) return false;
        long elapsed = System.currentTimeMillis() - armedAt;
        if (elapsed <= DEADLINE_MILLIS) return true;
        GreatWallMod.LOGGER.warn("[GreatWall:road] SHOWCASE_GATE_OPEN forced after {}ms (pending={})",
                elapsed, PENDING.toString());
        PENDING.clear();
        return false;
    }
}
