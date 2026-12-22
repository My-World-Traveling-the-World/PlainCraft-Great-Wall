package local.plaincraft.greatwall.generation;

/**
 * 按模板占用行带发布展台道路保护矩形，保留行间通道。
 * 坐标相对布局西北角，盖章与完成标记恢复共用同一张表。
 */
final class ShowcaseGuardRects {
    /** 每个占用行带一项，格式为 {@code {relMinX, relMinZ, relMaxX, relMaxZ}}。 */
    private static final int[][] KITSET_BANDS = {
            {0, 0, 531, 54},
            {0, 65, 442, 126},
            {0, 137, 440, 194},
            {0, 205, 286, 242},
            {0, 253, 783, 301},
            {0, 312, 554, 345},
            {0, 356, 426, 379},
            {0, 390, 448, 410},
    };

    private ShowcaseGuardRects() {
    }

    /** 发布相对布局西北角的行带保护范围，无对应表时返回假，由调用方发布完整矩形。 */
    static boolean publish(String csvName, int originX, int originZ) {
        int[][] bands = bandsFor(csvName);
        if (bands == null) return false;
        for (int[] band : bands) {
            local.plaincraft.greatwall.compat.road.WallRoadGuard.publishRect(
                    originX + band[0], originZ + band[1], originX + band[2], originZ + band[3]);
        }
        return true;
    }

    private static int[][] bandsFor(String csvName) {
        // 按完整模板文件名匹配，避免相似后缀误用其他模板的分带表。
        return "kitset.csv".equals(csvName) ? KITSET_BANDS : null;
    }
}
