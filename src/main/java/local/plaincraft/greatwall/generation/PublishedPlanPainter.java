package local.plaincraft.greatwall.generation;

import java.util.Set;
import java.util.function.BooleanSupplier;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.model.WallTypes.BlockSpec;

/** 首次施工只落实已发布计划；世界访问由入口持有，离线可验证成功与结案次序。 */
final class PublishedPlanPainter {
    interface World<S> {
        boolean validHeight(int y);
        S resolve(BlockSpec spec);
        S read(Point3i point);
        /** 旧存档增补时，已有建筑和玩家改动也不能被纳入本轮实体初始化。 */
        default boolean preserve(Point3i point, S state) { return false; }
        boolean write(Point3i point,S state);
        void finish(Set<Point3i> satisfied,boolean complete);
        /** 回填结案允许暂停；普通生成继续使用一次性结案入口。 */
        default boolean finish(Set<Point3i> satisfied, boolean complete, BooleanSupplier shouldYield) {
            finish(satisfied, complete);
            return true;
        }
        void failure(Point3i point,RuntimeException failure);
        default void written(Point3i point,S state,int count) {}
        /** 正式施工只有实体结案消费满足坐标，其他调用方仍可读取完整集合。 */
        default boolean trackOnlyEntityPositions() { return false; }
        /** 回填可直接使用后台准备的只读实体坐标，省去世界线程重建索引。 */
        default Set<Point3i> trackedEntityPositions() { return null; }
    }

    record Result(boolean complete,int written,int failed) {}

    /** 装饰尾部只接手从未进入特征施工的非空计划。已有未完成章也说明本轮尝试过。 */
    static boolean missedFeature(ChunkWritePlan plan, TerrainMarkers.Marker marker) {
        return marker == null && !plan.voxels().isEmpty();
    }

    static boolean preserveCompleted(boolean forced,boolean complete,String existingHash,String planHash) {
        // 完成证据绑定确切计划；仅显式修复可以越过保护，重开不能把玩家修改重新抹掉。
        return !forced && complete && planHash.equals(existingHash);
    }

    static boolean preserveCompleted(net.minecraft.server.level.ServerLevel level, boolean forced,
            TerrainMarkers.Marker marker, ChunkWritePlan plan) {
        if (marker == null) return false;
        return preserveCompleted(forced, marker.complete(), marker.planHash(), plan.hash())
                || !forced && marker.complete() && WallWorldgenPlanCache.completedBeforeProtection(level, plan, marker.planHash());
    }

    static <S> Result paint(ChunkWritePlan plan,World<S> world) {
        // 正式入口仍一次跑完；可暂停状态先离线守卫，不能提前释放区块或给半块盖完成章。
        return new PublishedPlanCursor<>(plan,world).runAll();
    }
}
