package local.plaincraft.greatwall.planning;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import local.plaincraft.greatwall.terrain.RealizationWindow;

/** 同一轮真实断点合并补列。只推进当前候选，退让后复用刚到手的相邻列。 */
final class CapEvidenceDemand {
    record Edge(long segment, long arc, boolean reverse) {}
    private record Search(PlanningOwnerIndex.CellWork cell, ArrayDeque<SiteRecord> candidates) {}
    private final FineHeightIndex terrain;
    private final RealizationWindow realization;
    private final PlanningCompileContext context;
    private final List<Search> searches = new ArrayList<>();
    private final Long2ObjectLinkedOpenHashMap<WallFinePlanner.FineColumn> added = new Long2ObjectLinkedOpenHashMap<>();
    private final Set<Edge> checked;

    CapEvidenceDemand(FineHeightIndex terrain, RealizationWindow realization, PlanningCompileContext context,
            Set<Edge> checked) {
        this.terrain = terrain;
        this.realization = realization;
        this.context = context;
        this.checked = checked;
    }

    void add(PlanningOwnerIndex.CellWork cell, List<BreakInterval> gaps) {
        var stations = cell.plan().stations().stations();
        if (stations.size() < 2) return;
        long from = stations.getFirst().globalSQ8();
        long to = Math.min(stations.getLast().globalSQ8(), WallRecipeRules.activeEnd(cell.plan()));
        for (var gap : gaps) {
            long left = gap.range().fromQ8(), right = gap.range().toQ8();
            if (left >= from && left <= to) addEdge(cell, left, false);
            if (right >= from && right < to) addEdge(cell, right, true);
        }
    }

    private void addEdge(PlanningOwnerIndex.CellWork cell, long arc, boolean reverse) {
        // 当前窗只追加原先缺失的列。完成过的端点拥有完整的独立承重及出口证据。
        if (!checked.add(new Edge(cell.plan().geometry().key().index(), arc, reverse))) return;
        var attempts = realization.capCandidates(cell.plan(), arc, reverse);
        if (!attempts.isEmpty()) searches.add(new Search(cell, new ArrayDeque<>(attempts)));
    }

    List<WallFinePlanner.Target> next(Runnable active) {
        var boxes = new ArrayList<Bounds>();
        for (var search : searches) {
            var candidates = search.candidates();
            while (!candidates.isEmpty()) {
                active.run();
                var candidate = candidates.getFirst();
                var box = ImportedSamplingFootprint.withApron(candidate.bounds());
                if (!complete(box)) {
                    boxes.add(box);
                    break;
                }
                candidates.removeFirst();
                // 最后一个位置证据已齐，不需为决定下一次采样再编译它。
                if (candidates.isEmpty() || realization.acceptsCap(context.input(search.cell(), columns(box)), candidate))
                    candidates.clear();
            }
        }
        searches.removeIf(search -> search.candidates().isEmpty());
        return SupplementalColumns.missing(boxes, this::contains);
    }

    private boolean complete(Bounds box) {
        for (int z = box.minZ(); z < box.maxZExclusive(); z++)
            for (int x = box.minX(); x < box.maxXExclusive(); x++)
                if (!contains(x, z)) return false;
        return true;
    }

    private boolean contains(int x, int z) {
        return terrain.contains(x, z) || added.containsKey(FineSampleCache.pack(x, z));
    }

    private HashMap<Point3i, SurfaceProbe.ColumnView> columns(Bounds box) {
        var columns = new HashMap<Point3i, SurfaceProbe.ColumnView>();
        for (int z = box.minZ(); z < box.maxZExclusive(); z++) {
            for (int x = box.minX(); x < box.maxXExclusive(); x++) {
                var sample = terrain.at(x, z);
                if (sample == null) sample = added.get(FineSampleCache.pack(x, z)).sample();
                columns.put(new Point3i(x, 0, z), new PlanningColumnView(x, z, sample));
            }
        }
        return columns;
    }

    void accept(List<WallFinePlanner.FineColumn> columns) {
        for (var column : columns) added.put(FineSampleCache.pack(column.x(), column.z()), column);
    }

    /** 所有退让结束后只复制一次整窗索引。 */
    FineHeightIndex finish() { return terrain.withSupplemental(List.copyOf(added.values())); }
}
