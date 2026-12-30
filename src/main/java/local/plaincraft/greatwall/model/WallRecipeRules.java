package local.plaincraft.greatwall.model;

import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallTypes.Axis;
import local.plaincraft.greatwall.model.WallTypes.Point3i;

/** 冻结在世界配方里的分界；续建不能用新版的方块结果覆盖旧凭证。 */
public final class WallRecipeRules {
    public static final int AUTHORED = 2;
    public static final int INTACT = 3;
    public static final int AUTHORED_ACCESS = 4;
    /** 敌楼外梯、楼内驻军及楼体到访区改变了施工计划。 */
    public static final int LANDMARKS = 5;
    /** 敌楼转身平台和烽火台梯脚纳入地形定高及续阶。 */
    public static final int GROUNDED_STAIRS = 6;
    /** 调整悬灯托座和遮挡木桶，已冻结的世界沿用原坐标和容器收据。 */
    public static final int LANTERNS_AND_BARRELS = 7;
    /** 在 v7 楼体的室内空格增设陈设。 */
    public static final int INTERIORS = 8;
    /** 军驿院与铺房隔巡轮换，保留既有墙身及里程。 */
    public static final int POST_HOUSE = 9;
    /** 军驿院两翼楼梯、侧门和院内六组屋面。 */
    public static final int POST_HOUSE_STAIRS = 10;
    /** 军驿院传信与理马、澄海楼舆图案、烽火台备炬台。 */
    public static final int WORKSTATIONS = 11;
    private static final int FIRST_LAND_FIRST_PLANNING = 2;
    // 横向找山口、按实物墙幅定高和山地变坡都会改变几何及施工凭据。
    private static final int FIRST_TERRAIN_FOLLOWING = 15;
    private static final int FIRST_GROUNDED_APPROACHES = 16;
    // 沿等高线选路、临海台跨段接引共同改变了站表及施工凭证。
    private static final int FIRST_CONTOUR_ROUTING = 19;
    private static final int FIRST_NARROW_PASS_ROUTING = 20;
    // 低缓走廊与短水面共同评分，海洋按实测长度收口，水关可跨段共用楼址。
    private static final int FIRST_WATER_PASS_ROUTING = 21;
    // 岸线选址、过水孔位和陡坡绕行会改变站表。已冻结的 v21 世界继续按原路线续建。
    private static final int FIRST_SHORE_ROUTING = 22;
    public static final int LAND_FIRST_PLANNING = FIRST_SHORE_ROUTING;

    private WallRecipeRules() {}

    /** 新规划与历史夹具共享模板；算法号单独标记走线规则。 */
    public static boolean landFirst(WallTypes.GenerationConfig config) {
        return config.algorithmVersion() >= FIRST_LAND_FIRST_PLANNING;
    }

    public static boolean terrainFollowing(WallTypes.GenerationConfig config) {
        return config.algorithmVersion() >= FIRST_TERRAIN_FOLLOWING;
    }

    /** 海岸、楼口接坡和跨缝选线同时改变站表与构件，已有世界沿用原施工凭据。 */
    public static boolean groundedApproaches(WallTypes.GenerationConfig config) {
        return config.algorithmVersion() >= FIRST_GROUNDED_APPROACHES;
    }

    public static boolean contourRouting(WallTypes.GenerationConfig config) {
        return config.algorithmVersion() >= FIRST_CONTOUR_ROUTING;
    }

    public static boolean narrowPassRouting(WallTypes.GenerationConfig config) {
        return config.algorithmVersion() >= FIRST_NARROW_PASS_ROUTING;
    }

    public static boolean waterPassRouting(WallTypes.GenerationConfig config) {
        return config.algorithmVersion() >= FIRST_WATER_PASS_ROUTING;
    }

    public static boolean shoreRouting(WallTypes.GenerationConfig config) {
        return config.algorithmVersion() >= FIRST_SHORE_ROUTING;
    }

    public static boolean usesAuthoredTemplates(int version) {
        return version == AUTHORED || version == INTACT || hasAuthoredAccess(version);
    }

    public static boolean hasAuthoredAccess(int version) {
        return version == AUTHORED_ACCESS || hasLandmarks(version);
    }

    public static boolean hasLandmarks(int version) {
        return version == LANDMARKS || groundedStairs(version);
    }

    public static boolean groundedStairs(int version) {
        return version == GROUNDED_STAIRS || lanternsAndBarrels(version);
    }

    public static boolean lanternsAndBarrels(int version) {
        return version == LANTERNS_AND_BARRELS || interiors(version);
    }

    public static boolean interiors(int version) {
        return version == INTERIORS || postHouse(version);
    }

    public static boolean postHouse(int version) {
        return version == POST_HOUSE || postHouseStairs(version);
    }

    public static boolean postHouseStairs(int version) {
        return version == POST_HOUSE_STAIRS || version == WORKSTATIONS;
    }

    public static boolean weathers(int version) {
        return version < INTACT;
    }

    /** 站表保留末端插值余量，墙体检查只使用冻结终点之前的有效弧长。 */
    public static long activeEnd(WallTypes.SegmentPlan plan) {
        long base = plan.prefix().lengthBeforeQ8();
        long end = base + plan.geometry().localSQ8().getLast();
        return plan.geometry().terminal().map(terminal -> Math.min(end, base + terminal.localSQ8())).orElse(end);
    }

    /** 把出生点附近的安全选址当作有限墙中点；沿用非负段号与原施工凭证格式。 */
    public static Axis centerFiniteAxis(Axis selected, long length, int version) {
        if (version < INTACT || length == 0) return selected;
        long back = length / 2;
        var root = selected.origin();
        return new Axis(new Point3i(Math.toIntExact(root.x() - FixedMath.mulDiv(back, selected.exQ30(), 1L << 30)),
                root.y(), Math.toIntExact(root.z() - FixedMath.mulDiv(back, selected.ezQ30(), 1L << 30))),
                selected.exQ30(), selected.ezQ30());
    }
}
