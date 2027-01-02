package local.plaincraft.greatwall.terrain;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 根据处理器数、堆容量和显式诊断覆盖值选择地形采样通道数。
 * 每个通道独占可变采样器，生产输入复用世界的噪声状态；进入世界后缩小可用通道集合。
 */
public final class LanePolicy {
    /** 通道总数硬上限，用于约束原生采样器的初始化和内存开销。 */
    public static final int MAX_LANES = 16;
    /** 最少保留两个采样通道。 */
    public static final int MIN_LANES = 2;
    /** 可同时构建原生采样器的通道数上限，与总通道硬上限一致。 */
    public static final int MAX_CONCURRENT_INITIALIZATIONS = MAX_LANES;

    private static final String PROPERTY = "greatwall.lanes";
    private final ConcurrentHashMap<String, Boolean> state = new ConcurrentHashMap<>();
    private final int startupLanes;
    private final int gameplayLanes;

    private LanePolicy(int startupLanes, int gameplayLanes) {
        this.startupLanes = startupLanes;
        this.gameplayLanes = gameplayLanes;
    }

    /** 启动阶段可创建的通道数量，索引范围为 0 至该数量减 1。 */
    public int startupLaneCount() { return startupLanes; }
    /** 普通游玩阶段允许使用的通道数量。 */
    public int gameplayLaneCount() { return gameplayLanes; }
    public int maxIndex() { return startupLanes - 1; }
    public Map<String, Boolean> diagnostics() { return Map.copyOf(state); }

    /**
     * 由可用处理器和堆容量推导策略，greatwall.lanes 可固定诊断通道数，
     * 覆盖值仍受内存与通道总数限制。
     */
    public static LanePolicy resolve() {
        String override = System.getProperty(PROPERTY);
        int startup;
        if (override != null && !override.isBlank()) {
            startup = clamp(parse(override));
        } else {
            startup = laneCeiling();
        }
        // 堆容量继续约束显式覆盖值，控制各通道独占采样器的总内存。
        startup = clamp(Math.min(startup, memoryBudgetLanes()));
        int gameplay = MIN_LANES;
        var policy = new LanePolicy(startup, gameplay);
        policy.state.put("lanes-from-property", override != null && !override.isBlank());
        policy.state.put("lanes-heap-capped", startup < clamp(Runtime.getRuntime().availableProcessors()));
        return policy;
    }

    /** 按最大堆容量分档计算采样通道上限。 */
    private static int memoryBudgetLanes() {
        long heapGiB = Math.max(1L,
                Math.max(512L, Runtime.getRuntime().maxMemory() / (1024L * 1024L)) / 1024L);
        // Extra sampler lanes require a live post-GC signal. Keep the original
        // allocation on smaller heaps and on clients without the monitor.
        if (heapGiB >= 8L && heapGiB <= 16L
                && Integer.getInteger("plaincraft.autotune.heapPressure", -1) == 0) {
            return Math.min(MAX_LANES, Math.max(8, Runtime.getRuntime().availableProcessors() - 2));
        }
        return heapGiB <= 4L ? 4
                : heapGiB <= 8L ? 8
                : heapGiB <= 16L ? 12
                : MAX_LANES;
    }

    /** Limit new work at batch boundaries without invalidating a lane's owned cursor. */
    public static int availableLanes(int allocated) {
        return switch (Integer.getInteger("plaincraft.autotune.heapPressure", 0)) {
            case 1 -> Math.max(MIN_LANES, allocated * 3 / 4);
            case 2 -> Math.max(MIN_LANES, allocated / 2);
            case 3 -> MIN_LANES;
            default -> allocated;
        };
    }

    /** 返回默认硬件预算下可创建的通道数量，供 StageBudget 使用同一并发口径。 */
    public static int laneCeiling() {
        return clamp(Math.min(Runtime.getRuntime().availableProcessors(), memoryBudgetLanes()));
    }

    /** 为测试或已知预算的调用方构造显式策略。 */
    public static LanePolicy of(int startupLanes, int gameplayLanes) {
        if (startupLanes < MIN_LANES) throw new IllegalArgumentException("startup lanes below minimum");
        if (gameplayLanes < MIN_LANES) throw new IllegalArgumentException("gameplay lanes below minimum");
        if (gameplayLanes > startupLanes) throw new IllegalArgumentException("gameplay lanes exceed startup lanes");
        return new LanePolicy(Math.min(startupLanes, MAX_LANES), Math.min(gameplayLanes, MAX_LANES));
    }

    private static int clamp(int value) {
        return Math.max(MIN_LANES, Math.min(MAX_LANES, value));
    }

    private static int parse(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException malformed) {
            throw new IllegalArgumentException("malformed -D" + PROPERTY + " value: " + value, malformed);
        }
    }
}
