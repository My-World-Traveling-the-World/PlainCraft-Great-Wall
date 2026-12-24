package local.plaincraft.greatwall.planning;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntPredicate;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.Priority;
import local.plaincraft.greatwall.model.WallTypes.RoutePath;
import local.plaincraft.greatwall.model.WallTypes.WorkState;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;

/** 单个精采切片持有游标和统计，入队、提权、预算与关闭归原调度器统一管理。 */
final class FineSampleJob extends PlannerJob<List<WallFinePlanner.FineColumn>> {
    private final RoutePath path;
    /** 路线半开区间，切片边界不能重复计作完整区间。 */
    private final int fromPoint, toPoint;
    private final FineSampleCache cache;
    /** 全局里程确定建筑邻域的全幅截面。 */
    private final long globalBaseQ8;
    private final IntPredicate wideAt;
    /** 同一会话复用已走过的地形列，跨切片认领避免重复原生探测。 */
    private final Map<Long, ColumnSample> walks;
    private final Set<Long> claims;
    private WallFinePlanner.Cursor cursor;

    FineSampleJob(long sequence, RoutePath path, int fromPoint, int toPoint, Priority priority,
            CompletableFuture<List<WallFinePlanner.FineColumn>> result, FineSampleCache cache,
            IntPredicate wideAt, Map<Long, ColumnSample> walks, Set<Long> claims, long globalBaseQ8) {
        super(sequence, priority, "FINE_SAMPLE", result);
        this.globalBaseQ8 = globalBaseQ8;
        this.path = path;
        this.fromPoint = Math.max(0, fromPoint);
        this.toPoint = Math.min(path.points().size(), Math.max(this.fromPoint, toPoint));
        this.cache = cache;
        this.wideAt = wideAt;
        this.walks = walks;
        this.claims = claims;
    }

    @Override boolean advance(NaturalTerrainOracle oracle, int limit) {
        if (cursor == null) {
            cursor = WallFinePlanner.begin(path, oracle, fromPoint, toPoint, cache, wideAt, walks, claims,
                    fromPoint > 0, globalBaseQ8);
        }
        operations += limit;
        return WallFinePlanner.advance(cursor, limit) == WorkState.DONE;
    }

    @Override List<WallFinePlanner.FineColumn> value() { return WallFinePlanner.finish(cursor); }
    @Override void abandon(NaturalTerrainOracle oracle) { WallFinePlanner.abandon(cursor); }
    long segment() { return path.key().index(); }
    CompletableFuture<List<WallFinePlanner.FineColumn>> result() { return result; }
    /** 仅将本切片实际探测的地形列加入缓存。 */
    List<WallFinePlanner.FineColumn> probed() { return WallFinePlanner.probed(cursor); }
    /** 记录去重前列数，量化截面重叠开销。 */
    int emittedRaw() { return cursor == null ? 0 : WallFinePlanner.emittedRaw(cursor); }
    /** 总截面、宽截面与实际探测分开累计，缓存命中不算原生探测。 */
    long sections() { return cursor == null ? 0 : WallFinePlanner.sections(cursor); }
    long wideSections() { return cursor == null ? 0 : WallFinePlanner.wideSections(cursor); }
    long probedColumns() { return cursor == null ? 0 : WallFinePlanner.probedColumns(cursor); }
}
