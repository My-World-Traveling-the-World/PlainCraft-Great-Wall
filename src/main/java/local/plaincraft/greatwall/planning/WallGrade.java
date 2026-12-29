package local.plaincraft.greatwall.planning;

import java.util.List;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 分段预排与全窗定稿共用的墙身净高和纵坡。站距、楼口边界和段缝都按真实里程计算。 */
final class WallGrade {
    static final int NORMAL_HEIGHT = 20;
    // 实物墙从马道下第十五层开始，平地额外五层是填基，横坡较高的一侧可先收掉填基。
    static final int BODY_HEIGHT = 15;
    static final int BASE_ALLOWANCE = NORMAL_HEIGHT - BODY_HEIGHT;
    private static final int SHOULDER = 2;

    private WallGrade() {}

    static int center(ColumnSample column, boolean grounded) {
        if (grounded) return surface(column) + NORMAL_HEIGHT;
        return Math.max(column.groundTopY() + (column.waterTopY().isPresent() ? BODY_HEIGHT : NORMAL_HEIGHT),
                column.waterTopY().orElse(Integer.MIN_VALUE));
    }

    static int surface(ColumnSample column) {
        return Math.max(column.groundTopY(), column.waterTopY().orElse(Integer.MIN_VALUE));
    }

    /** 楼口直墙先用完整十五层墙身，离开端面后每四格恢复一层填基。水墙始终以水面为底。 */
    static int target(ColumnSample column, boolean grounded, List<SiteRecord> sites, long arc) {
        int height = center(column, grounded);
        if (!grounded) return height;
        for (var site : sites) {
            if (site.state() != SiteState.PLANNED) continue;
            if (column.waterTopY().isPresent() && site.id().kind() != SiteKind.SLUICE && site.id().kind() != SiteKind.COAST)
                continue;
            long outside = Math.max(0, Math.abs(arc - site.globalSQ8()) - levelRadius(site, true));
            height = Math.min(height, surface(column) + BODY_HEIGHT + (int) (outside / (4 * 256)));
        }
        return height;
    }

    /** 门楼外的正交直墙仍长二十四格，端面外四格后即可沿直线接坡。 */
    private static long levelRadius(SiteRecord site, boolean grounded) {
        int flat = grounded && switch (site.id().kind()) {
            case GATE, PASS, CAMP, SIGNAL, POST_HOUSE, COAST, SLUICE -> true;
            default -> false;
        } ? 4 : ImportedSiteGeometry.STRAIGHT;
        return (ImportedSiteGeometry.extent(site.id()) + flat) * 256L;
    }

    static boolean levelAt(SiteRecord site, long arc, boolean grounded) {
        return Math.abs(arc - site.globalSQ8()) <= levelRadius(site, grounded);
    }

    /** 先收低接墙处可省的填基，必要时再按两格一级接山。即使是水墙也至少保留十五层。 */
    static int approach(int target, int platform, SiteRecord site, long arc) {
        long outside = Math.max(0, Math.abs(arc - site.globalSQ8()) - levelRadius(site, true));
        // 只收低楼口接引直墙，远处山体和其他楼位各自定高。
        if (outside > ImportedSiteGeometry.STRAIGHT * 256L) return target;
        int limit = platform + Math.toIntExact(outside / (2 * 256));
        return Math.max(target - BASE_ALLOWANCE, Math.min(target, limit));
    }

    /** 两岸等高的短跨平接。岸上有高崖时仅借用正常墙高的五层填基余量，其余交由纵坡求解。 */
    static void alignBanks(List<Station> stations, FineHeightIndex terrain, int[] targets) {
        int left = -1;
        int leftY = 0;
        for (int i = 0; i < stations.size(); i++) {
            var point = stations.get(i).point();
            var column = terrain.at(FixedMath.floorBlock(point.xQ8()), FixedMath.floorBlock(point.zQ8()));
            if (column == null) { left = -1; continue; }
            if (column.waterTopY().isPresent()) continue;
            int rightY = column.groundTopY() + NORMAL_HEIGHT;
            if (left >= 0 && i - left > 1) {
                long from = stations.get(left).globalSQ8();
                long span = stations.get(i).globalSQ8() - from;
                for (int j = left + 1; j < i; j++) {
                    long along = stations.get(j).globalSQ8() - from;
                    int y = leftY + (int) FixedMath.roundDiv((long) (rightY - leftY) * along, span);
                    // 岸线通常比水面高一格，保持正常水墙净高，避免整条河被滩头抬高。
                    if (y > targets[j] + 1) targets[j] = Math.min(y, targets[j] + NORMAL_HEIGHT - BODY_HEIGHT);
                }
            }
            left = i;
            leftY = rightY;
        }
    }

    /** 原地求解。楼体和两侧直墙不分配坡长，接引曲线被压短时同时限制实际水平距离。 */
    static void solve(List<Station> stations, List<SiteRecord> sites, int[] targets, boolean grounded,
            List<ArcInterval> levelArms) {
        var limits = new int[stations.size()];
        for (int i = 1; i < limits.length; i++) {
            var a = stations.get(i - 1);
            var b = stations.get(i);
            long arc = b.globalSQ8() - a.globalSQ8();
            long chord = FixedMath.hypotQ8(b.point().xQ8() - a.point().xQ8(), b.point().zQ8() - a.point().zQ8());
            // 曲线按格重采时允许累计的定点舍入差，里程本身不足两格的短边始终保持同高。
            limits[i] = Math.toIntExact(Math.min(arc, chord + 8) / (2 * 256));
            for (var arm : levelArms) if (a.globalSQ8() < arm.toQ8() && b.globalSQ8() > arm.fromQ8()) {
                limits[i] = 0;
                break;
            }
            for (var site : sites) if (site.state() == SiteState.PLANNED
                    && levelAt(site, a.globalSQ8(), grounded)
                    && levelAt(site, b.globalSQ8(), grounded)) {
                limits[i] = 0;
                break;
            }
        }
        // 两条最低上包络均满足山地上限，逐点取低仍满足该上限。普通四格缓坡最多多垫两层，
        // 再高就沿山地两格一级的包络提前接坡，避免山头把数百格之外的平地一起顶高。
        int[] gentle = targets.clone();
        raise(gentle, limits, 2);
        raise(targets, limits, 1);
        for (int i = 0; i < targets.length; i++) {
            int allowance = SHOULDER;
            if (grounded) for (var site : sites) {
                if (site.state() == SiteState.PLANNED && levelAt(site, stations.get(i).globalSQ8(), true)) {
                    allowance = 0;
                    break;
                }
            }
            targets[i] = Math.min(gentle[i], targets[i] + allowance);
        }
        if (grounded && !sites.isEmpty()) {
            // 楼外可多垫的两格不能反过来抬高入口。仅收低超出接坡上限的余量，最低山地包络仍满足。
            for (int i = 1; i < targets.length; i++)
                targets[i] = Math.min(targets[i], targets[i - 1] + limits[i]);
            for (int i = targets.length - 2; i >= 0; i--)
                targets[i] = Math.min(targets[i], targets[i + 1] + limits[i + 1]);
        }
    }

    private static void raise(int[] heights, int[] limits, int divisor) {
        for (int i = 1; i < heights.length; i++)
            heights[i] = Math.max(heights[i], heights[i - 1] - limits[i] / divisor);
        for (int i = heights.length - 2; i >= 0; i--)
            heights[i] = Math.max(heights[i], heights[i + 1] - limits[i + 1] / divisor);
    }
}
