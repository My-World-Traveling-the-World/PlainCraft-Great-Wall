package local.plaincraft.greatwall.lifecycle;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.Axis;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.DimensionBounds;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.Quality;
import local.plaincraft.greatwall.planning.AnchorField;

/** 从已通过出生区和圣域筛选的方向中，复查实际水面、沿岸余量及远端。 */
final class RootCorridorSurvey {
    private static final int DIRECTIONS = 8;
    private static final int[] ACROSS = {0, -16, 16};
    private record Cost(int wet, int longest, int wings) {}
    private static final Comparator<Cost> BY_WATER = Comparator.comparingInt(Cost::wet)
            .thenComparingInt(Cost::longest).thenComparingInt(Cost::wings);

    private final List<RootEndpointSite> trials;
    private final List<Cost> costs = new ArrayList<>(DIRECTIONS);
    private final Point3i spawn;
    private final MacroRiverWater rivers;
    private final int limit;
    private final long length;
    private final int[] along;
    private final int directions;
    private Axis start;
    private int column, wet, run, longest, wings;

    RootCorridorSurvey(List<RootEndpointSite> trials, RootAxisWindow window, Point3i spawn,
                       DimensionBounds bounds, MacroRiverWater rivers) {
        this.trials = trials;
        this.spawn = spawn;
        this.rivers = rivers;
        this.limit = bounds.horizontalLimit();
        this.length = window.wallLength();
        directions = Math.min(DIRECTIONS, trials.size());
        int reach = length > 0 ? Math.toIntExact(length) : window.forwardBlocks();
        var positions = new TreeSet<Integer>();
        // 全窗等距取样至多 65 站。无论窗长，额外保留每个接缝、接缝两侧和真正的墙端。
        int step = Math.max(128, Math.ceilDiv(reach, 64));
        for (int u = 0; u < reach; u += step) positions.add(u);
        for (int u = 2048; u <= reach; u += 2048) {
            positions.add(u - 8);
            positions.add(u);
            if (u + 8 <= reach) positions.add(u + 8);
        }
        positions.add(reach);
        along = positions.stream().mapToInt(Integer::intValue).toArray();
        selectAxis();
    }

    private void selectAxis() {
        start = WallRecipeRules.centerFiniteAxis(trials.get(costs.size()).midpoint, length, WallRecipeRules.INTACT);
    }

    boolean done() { return costs.size() == directions; }
    int examined() { return costs.size() * size() + column; }
    int budget() { return directions * size(); }
    private int size() { return along.length * ACROSS.length; }
    RootSearch.ColumnKey next() { return key(column); }

    private RootSearch.ColumnKey key(int i) {
        var point = AnchorField.onAxis(start, along[i / ACROSS.length] * 256L, ACROSS[i % ACROSS.length] * 256L);
        int x = FixedMath.floorBlock(point.xQ8()), z = FixedMath.floorBlock(point.zQ8());
        if (Math.abs((long) x) > limit || Math.abs((long) z) > limit) return null;
        return new RootSearch.ColumnKey(x, z, false);
    }

    List<RootSearch.ColumnKey> pending(boolean reading) {
        var keys = new ArrayList<RootSearch.ColumnKey>();
        for (int i = column + (reading ? 1 : 0); i < Math.min(column + 48, size()); i++) {
            var key = key(i);
            if (key != null) keys.add(key);
        }
        return keys;
    }

    boolean accept(RootSearch.ColumnKey key, ColumnSample sample) {
        // 越界或截断列都没有干地证据。原生平原上的模组水网依然要按冻结查询半径取证。
        boolean unsafe = key == null || sample.quality() != Quality.REFERENCE || sample.upperCensored()
                || sample.waterTopY().isPresent() || rivers.wet(spawn, key.x(), key.z());
        if (column % ACROSS.length == 0) {
            run = unsafe ? run + 1 : 0;
            longest = Math.max(longest, run);
            if (unsafe) wet++;
        } else if (unsafe) wings++;
        if (++column < size()) return false;
        // 只重排已复查的前缀。同分保持粗采排序，已被端楼淘汰的全干轴始终留在最前面。
        var cost = new Cost(wet, longest, wings);
        int rank = costs.size();
        while (rank > 0 && BY_WATER.compare(cost, costs.get(rank - 1)) < 0) rank--;
        if (rank < costs.size()) trials.add(rank, trials.remove(costs.size()));
        costs.add(rank, cost);
        boolean tryEndpoint = wet == 0 && wings == 0 || done();
        column = wet = run = longest = wings = 0;
        if (!done()) selectAxis();
        return tryEndpoint;
    }
}
