package local.plaincraft.greatwall.terrain;

/** 调度器按本次可用硬件决定几何并发上限，各批任务仍须取得内存预算。 */
public final class ConcurrencyPlan {
    /** 几何任务并发上限与采样通道数一致。 */
    public static final int MAX_GEOMETRY_INFLIGHT = LanePolicy.MAX_LANES;
    /** 运行时的最低档位。 */
    public static final int MIN_GEOMETRY_INFLIGHT = 4;
    /** 诊断时可固定开局并发数。 */
    public static final String GEOMETRY_PROPERTY = "greatwall.geometry.inflight";

    private ConcurrencyPlan() {
    }

    /** 开局按本机处理器数选择并发。 */
    public static int startupGeometryInflight() {
        return resolve();
    }

    /** 游玩期预留最低档位，减少与区块生成争用。 */
    public static int gameplayGeometryInflight() {
        return MIN_GEOMETRY_INFLIGHT;
    }

    /** 诊断运行可显式指定并发；默认按处理器数选择档位。 */
    private static int resolve() {
        String override = System.getProperty(GEOMETRY_PROPERTY);
        if (override != null && !override.isBlank()) {
            try {
                return clamp(Integer.parseInt(override.trim()));
            } catch (NumberFormatException malformed) {
                throw new IllegalArgumentException("malformed -D" + GEOMETRY_PROPERTY + " value: " + override,
                        malformed);
            }
        }
        return clamp(quantiseDown(Runtime.getRuntime().availableProcessors()));
    }

    /** 按二次幂分档，超过相邻两档中点才向上取整。 */
    private static int quantiseDown(int value) {
        int quantised = Integer.highestOneBit(Math.max(1, value));
        if (value > quantised + quantised / 2) quantised <<= 1;
        return quantised;
    }

    private static int clamp(int value) {
        return Math.max(MIN_GEOMETRY_INFLIGHT, Math.min(MAX_GEOMETRY_INFLIGHT, value));
    }
}
