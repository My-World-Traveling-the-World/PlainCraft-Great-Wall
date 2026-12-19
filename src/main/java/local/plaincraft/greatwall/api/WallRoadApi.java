package local.plaincraft.greatwall.api;

/**
 * 道路模组使用的长城占地查询接口。烽火进度见 {@link WallBeaconApi}。
 *
 * <p>消费方（道路 mod）只需 compileOnly 依赖本类所在的 interop jar，即可类型安全地调用；
 * 运行时若没装长城，调用方必须先用 {@code isModLoaded} 挡住（实现隔离在单独类里）。
 *
 * <p><b>加方法前先想清楚：</b>任何签名变化都会让消费方编译失败 —— 这是刻意的，
 * 比运行时静默失效好。
 */
public final class WallRoadApi {
    private WallRoadApi() {
    }

    /** 查询长城实体或自有净空，含水平两格与竖直四格余量。展示模板无高度时保护整列。 */
    public static boolean blocks(int x, int y, int z) {
        return local.plaincraft.greatwall.compat.road.WallRoadGuard.blocks(x, y, z);
    }

    /** 检查包含端点的包围盒是否碰到实体、净空或无高度的展示占地。 */
    public static boolean blocksVolume(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        return local.plaincraft.greatwall.compat.road.WallRoadGuard.blocksVolume(
                minX, minY, minZ, maxX, maxY, maxZ);
    }

    /** 同上，但余量由调用方指定（灯柱/路牌这类横向有伸展的道具用 3）。 */
    public static boolean blocksWithin(int x, int y, int z, int radius) {
        return local.plaincraft.greatwall.compat.road.WallRoadGuard.blocksWithin(x, y, z, radius);
    }

    /** 已发布的长城群系范围停止铺路，按四格群系单元查询，不加载世界区块。 */
    public static boolean biomeExcludesRoad(int x, int z) {
        return local.plaincraft.greatwall.compat.road.WallRoadGuard.biomeExcludesRoad(x, z);
    }

    /** 核对路幅半径内任一列是否进入长城群系；半径不含额外墙脚余量。 */
    public static boolean biomeExcludesRoad(int x, int z, int radius) {
        return local.plaincraft.greatwall.compat.road.WallRoadGuard.biomeExcludesRoad(x, z, radius);
    }

    /** 查询包含端点的水平包围盒是否与已发布的长城群系停铺范围相交。 */
    public static boolean biomeExcludesRoadBox(int minX, int minZ, int maxX, int maxZ) {
        return local.plaincraft.greatwall.compat.road.WallRoadGuard.biomeExcludesRoadBox(
                minX, minZ, maxX, maxZ);
    }

    /** 高热点的水平粗筛。命中后须用 blocks 复核高度与实际列，不能直接判定拒建。 */
    public static boolean coarseMayAffect(int x, int z) {
        return local.plaincraft.greatwall.compat.road.WallRoadGuard.coarseMayAffect(x, z);
    }

    /** 距上一次打标记过了多少毫秒。 */
    public static long millisSinceLastMark() {
        return local.plaincraft.greatwall.compat.road.WallRoadGuard.millisSinceLastMark();
    }

    /** 是否已经标过任何一列。 */
    public static boolean hasMarks() {
        return local.plaincraft.greatwall.compat.road.WallRoadGuard.hasMarks();
    }
}
