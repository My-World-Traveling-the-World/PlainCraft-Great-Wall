package local.plaincraft.greatwall.lifecycle;

import java.util.EnumMap;
import java.util.Map;
import local.plaincraft.greatwall.lifecycle.PrewarmProgress.Stage;

/** 各工序独立计时，允许规划、扫描和精采重叠；调用方在进度锁内访问。 */
final class StageWorkClock {
    private final long[] started = new long[Stage.values().length];
    private final long[] ended = new long[Stage.values().length];

    void start(Stage stage, long now) {
        if (started[stage.ordinal()] == 0L) started[stage.ordinal()] = now;
    }

    void finish(Stage stage, long now) {
        int index = stage.ordinal();
        if (started[index] != 0L && ended[index] == 0L) ended[index] = now;
    }

    Map<Stage, Long> snapshot(long now) {
        var result = new EnumMap<Stage, Long>(Stage.class);
        for (Stage stage : Stage.values()) {
            int index = stage.ordinal();
            long end = ended[index] == 0L ? now : ended[index];
            result.put(stage, started[index] == 0L ? 0L : Math.max(0L, end - started[index]) / 1_000_000L);
        }
        return Map.copyOf(result);
    }

    void clear() {
        java.util.Arrays.fill(started, 0L);
        java.util.Arrays.fill(ended, 0L);
    }
}
