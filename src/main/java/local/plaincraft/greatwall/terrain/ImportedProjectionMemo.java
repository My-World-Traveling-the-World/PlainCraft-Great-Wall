package local.plaincraft.greatwall.terrain;

import java.util.List;
import local.plaincraft.greatwall.component.ImportedRibbonProjection;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 在四MiB内复用最近的冻结投影；按计划对象身份区分版本，窗口关闭时整体释放。 */
public final class ImportedProjectionMemo {
    public static final long MAX_BYTES = 4L * 1024 * 1024;
    public record Stats(long builds, long hits, int entries, long bytes) {}
    private record Entry(List<SegmentPlan> plans, ImportedRibbonProjection projection) {}
    private final java.util.LinkedList<Entry> entries = new java.util.LinkedList<>();
    private long builds, hits, bytes;

    synchronized ImportedRibbonProjection get(PlanWindow window, List<Station> stations, List<SiteRecord> sites) {
        var iterator = entries.iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (!samePlans(entry.plans(), window.plans())) continue;
            iterator.remove();
            entries.addLast(entry);
            hits++;
            return entry.projection();
        }
        var result = new ImportedRibbonProjection(stations, sites);
        builds++;
        // 不为超大窗口长期占用额外堆；仍使用同一精确算法，不降精度或缩小路线。
        long weight = result.estimatedBytes();
        if (weight <= MAX_BYTES) {
            // 编译相邻段时会交错领取投影，不能每次互相挤掉；总容量仍沿用原上限。
            while (!entries.isEmpty() && (bytes + weight > MAX_BYTES || entries.size() >= 5))
                bytes -= entries.removeFirst().projection().estimatedBytes();
            entries.addLast(new Entry(window.plans(), result));
            bytes += weight;
        }
        return result;
    }
    private static boolean samePlans(List<SegmentPlan> plans, List<SegmentPlan> candidate) {
        if (plans.size() != candidate.size()) return false;
        for (int i=0;i<plans.size();i++) if (plans.get(i)!=candidate.get(i)) return false;
        return true;
    }
    public synchronized Stats stats() { return new Stats(builds,hits,entries.size(),bytes); }
    public synchronized void clear() { entries.clear();bytes=0; }
}
