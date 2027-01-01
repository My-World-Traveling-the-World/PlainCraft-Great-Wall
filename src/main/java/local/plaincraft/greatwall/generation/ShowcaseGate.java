package local.plaincraft.greatwall.generation;

import java.util.LinkedHashMap;
import java.util.Map;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.compat.road.WallRoadGuard;

/** 每个待施工展位单独记录道路保护。马道与烽火台共用一个展位。 */
public final class ShowcaseGate {
    private static final Map<String, Boolean> PROTECTED_PENDING = new LinkedHashMap<>();
    private static long armedAt;

    private ShowcaseGate() {}

    public static synchronized void expect(String name) {
        if (PROTECTED_PENDING.isEmpty()) armedAt = System.currentTimeMillis();
        PROTECTED_PENDING.put(name, false);
    }

    static synchronized void publish(ImportedShowcase.Plot plot) {
        // 重开时也恢复已完工展位的占地，只有待施工的展位需要更新进度。
        WallRoadGuard.publishRect(plot.minX(), plot.minZ(), plot.maxX(), plot.maxZ());
        PROTECTED_PENDING.replace(plot.name(), true);
    }

    public static synchronized boolean waitingForProtection() {
        return PROTECTED_PENDING.containsValue(false);
    }

    public static synchronized void done(String name) {
        if (PROTECTED_PENDING.remove(name) != null && PROTECTED_PENDING.isEmpty()) {
            GreatWallMod.LOGGER.info("[GreatWall:展台] SHOWCASE_STAMPED elapsedMs={}",
                    System.currentTimeMillis() - armedAt);
        }
    }

    public static synchronized void reset() {
        PROTECTED_PENDING.clear();
    }

    /** 落块从首个服务端 tick 开始，待办一直保留到相应展位完成。 */
    public static synchronized boolean pending() {
        return !PROTECTED_PENDING.isEmpty();
    }
}
