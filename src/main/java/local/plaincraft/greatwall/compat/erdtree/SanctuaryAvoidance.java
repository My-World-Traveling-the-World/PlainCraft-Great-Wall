package local.plaincraft.greatwall.compat.erdtree;

import java.util.Objects;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.FailureCode;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.level.ServerLevel;

/**
 * 按可选依赖读取金色赐福圣树已持久化的圣域中心，供长城绕行。
 * 模组缺席时返回无禁区；在场但读取失败时由加载入口报告故障。
 */
public record SanctuaryAvoidance(long centerX, long centerZ, long radiusBlocks) {
    private static final String MOD_ID = "plaincraft_erdtree_sanctuary";
    private static final String MOD_CLASS = "local.plaincraft.erdtreesanctuary.GoldenErdtreeSanctuaryMod";
    // 完整避让半径为 2600 格，包含半径 2000 格的核心区及外围过渡带。

    private static final long SANCTUARY_RADIUS = 2600L;

    public SanctuaryAvoidance {
        if (radiusBlocks < 0) throw new IllegalArgumentException("negative avoidance radius");
    }

    public static SanctuaryAvoidance none() { return new SanctuaryAvoidance(0L, 0L, 0L); }

    public boolean active() { return radiusBlocks > 0L; }

    /** 整座建筑碰到保护圆时保留完整，避免从圆外清掉伸入圣域的建筑部分。 */
    public boolean intersects(local.plaincraft.greatwall.model.WallTypes.Bounds bounds) {
        if (!active()) return false;
        long x = Math.clamp(centerX, (long) bounds.minX(), bounds.maxXExclusive() - 1L);
        long z = Math.clamp(centerZ, (long) bounds.minZ(), bounds.maxZExclusive() - 1L);
        double dx = x - centerX, dz = z - centerZ;
        return dx * dx + dz * dz <= (double) radiusBlocks * radiusBlocks;
    }

    /**
     * 反射读取已持久化的圣域中心。模组未安装时返回 none()；已安装但读取失败时抛出 WallFailure，
     * 读取成功后返回真实圆心和保护半径。
     */
    public static SanctuaryAvoidance of(ServerLevel level) {
        Objects.requireNonNull(level, "level");
        if (level.getServer() == null || !FabricLoader.getInstance().isModLoaded(MOD_ID)) return none();
        try {
            Class<?> mod = Class.forName(MOD_CLASS);
            var dataMethod = mod.getMethod("data", ServerLevel.class);
            Object data = dataMethod.invoke(null, level);
            Object layout = data.getClass().getMethod("layout").invoke(data);
            long cx = ((Number) layout.getClass().getMethod("centerX").invoke(layout)).longValue();
            long cz = ((Number) layout.getClass().getMethod("centerZ").invoke(layout)).longValue();
            return new SanctuaryAvoidance(cx, cz, SANCTUARY_RADIUS);
        } catch (Throwable failure) {
            throw new WallFailure(FailureCode.UNSUPPORTED_ADAPTER,
                    "golden erdtree sanctuary is present but its persisted centre could not be read;"
                            + " refusing to plan without sanctuary avoidance", failure);
        }
    }
}
