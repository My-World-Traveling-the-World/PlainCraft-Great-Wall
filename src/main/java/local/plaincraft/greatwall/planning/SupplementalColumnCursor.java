package local.plaincraft.greatwall.planning;

import java.util.*;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;

/** 游标始终留在既有原生通道，补列与初采共用REFERENCE口径和原语预算。 */
final class SupplementalColumnCursor {
    private final List<WallFinePlanner.Target> targets;
    private final Map<Long, ColumnSample> memo;
    private final List<WallFinePlanner.FineColumn> output=new ArrayList<>();
    private final List<WallFinePlanner.FineColumn> probed=new ArrayList<>();
    private int index;
    private NaturalTerrainOracle.ColumnCursor column;
    SupplementalColumnCursor(List<WallFinePlanner.Target> targets, Map<Long,ColumnSample> memo) {
        this.targets=targets;this.memo=memo;
    }
    boolean advance(NaturalTerrainOracle oracle,int limit) {
        for(int used=0;used<limit&&index<targets.size();used++) {
            var target = targets.get(index);
            long key = FineSampleCache.pack(target.x(), target.z());
            ColumnSample sample;
            if (column == null) {
                // 选线与楼址已有的完整实测列也能用于补采。首次转为正式列时仍须随本批写盘。
                sample = memo instanceof ReferenceColumnMemo shared ? shared.surveyed(key) : memo.get(key);
                if (sample == null) {
                    column = oracle.begin(target.x(), target.z(), SampleKind.REFERENCE);
                    continue;
                }
            } else if (!column.done()) {
                oracle.advance(column, 1);
                continue;
            } else {
                sample = oracle.finish(column);
                column = null;
            }
            ColumnSample existing = memo.putIfAbsent(key, sample);
            var resolved = target.resolve(existing == null ? sample : existing);
            if (existing == null) probed.add(resolved);
            output.add(resolved);
            index++;
        }
        return index==targets.size();
    }
    List<WallFinePlanner.FineColumn> result(){return List.copyOf(output);}
    /** 失败后在所属通道释放未完成列。 */
    void abandon(NaturalTerrainOracle oracle) {
        try {
            if (column != null) oracle.abandon(column);
        } finally {
            column = null;
            releaseMeasurements();
        }
    }

    void releaseMeasurements() {
        if (memo instanceof ReferenceColumnMemo shared) {
            for (var entry : probed) {
                shared.abandonMeasurement(FineSampleCache.pack(entry.x(), entry.z()), entry.sample());
            }
            probed.clear();
        }
    }
    // 缓存命中不算本轮实测，否则重开时又把全部旧列复制进待写批次。
    List<WallFinePlanner.FineColumn> probed(){return List.copyOf(probed);}
}
