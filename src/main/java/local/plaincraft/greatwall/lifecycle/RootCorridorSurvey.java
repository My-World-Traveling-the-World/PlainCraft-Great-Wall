package local.plaincraft.greatwall.lifecycle;

import java.util.ArrayList;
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
import local.plaincraft.greatwall.terrain.WaterBiome;
import local.plaincraft.greatwall.terrain.MountainTerrain;

/** 从已通过出生区和圣域筛选的方向中，复查实际水面、沿岸余量及远端。 */
final class RootCorridorSurvey {
    private static final int DIRECTIONS = 8;
    private static final int[] ACROSS = {0, -16, 16};
    private final List<RootEndpointSite> trials;
    private final List<Long> costs = new ArrayList<>(DIRECTIONS);
    private final Point3i spawn;
    private final MacroRiverWater rivers;
    private final int limit;
    private final long length;
    private final int[] along;
    private final int directions;
    private final int oceanBreakBlocks;
    private final boolean preferLowlands;
    private MacroLandSurvey.WaterCost water;
    private Axis start;
    private final int[] center, upper;
    private int column, run;
    private long penalty;

    RootCorridorSurvey(List<RootEndpointSite> trials, RootAxisWindow window, Point3i spawn,
                       DimensionBounds bounds, MacroRiverWater rivers) {
        this(trials, window, spawn, bounds, rivers, 0);
    }

    RootCorridorSurvey(List<RootEndpointSite> trials, RootAxisWindow window, Point3i spawn,
                       DimensionBounds bounds, MacroRiverWater rivers, int oceanBreakBlocks) {
        this(trials, window, spawn, bounds, rivers, oceanBreakBlocks, false);
    }

    RootCorridorSurvey(List<RootEndpointSite> trials, RootAxisWindow window, Point3i spawn,
                       DimensionBounds bounds, MacroRiverWater rivers, int oceanBreakBlocks, boolean preferLowlands) {
        this.preferLowlands = preferLowlands;
        this.trials = trials;
        this.oceanBreakBlocks = oceanBreakBlocks;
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
        center = new int[along.length];
        upper = new int[along.length];
        selectAxis();
    }

    private void selectAxis() {
        start = WallRecipeRules.centerFiniteAxis(trials.get(costs.size()).midpoint, length, WallRecipeRules.INTACT);
        if (oceanBreakBlocks > 0) water = new MacroLandSurvey.WaterCost(oceanBreakBlocks);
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
        return RootSearch.ColumnKey.route(x, z);
    }

    List<RootSearch.ColumnKey> pending(boolean reading) {
        var keys = new ArrayList<RootSearch.ColumnKey>();
        // 每个方向须比较完全部横截面才能定分。只预取本方向，平原可在下一方向前提前试楼。
        for (int i = column + (reading ? 1 : 0); i < Math.min(column + 256, size()); i++) {
            var key = key(i);
            if (key != null) keys.add(key);
        }
        return keys;
    }

    boolean accept(RootSearch.ColumnKey key, ColumnSample sample) {
        // 越界或截断列都没有干地证据。原生平原上的模组水网依然要按冻结查询半径取证。
        boolean unknown = key == null || sample.quality() != Quality.REFERENCE || sample.upperCensored();
        boolean unsafe = unknown || sample.waterTopY().isPresent() || rivers.wet(spawn, key.x(), key.z());
        int station = column / ACROSS.length;
        if (unknown) penalty += 1_000_000;
        int surface = unknown ? spawn.y() : sample.waterTopY().orElse(sample.groundTopY());
        if (column % ACROSS.length == 0) {
            if (preferLowlands && !unsafe && MountainTerrain.exposed(sample.biomeKey()))
                penalty += Math.ceilDiv(spanTwice(station), 12);
            if (water == null) {
                run = unsafe ? run + 1 : 0;
                penalty += 128L * run;
            } else {
                boolean ocean = !unknown && sample.waterTopY().isPresent()
                        && WaterBiome.from(sample.biomeKey()) == WaterBiome.OCEAN;
                water.center(spanTwice(station), unsafe, ocean);
            }
            center[station] = upper[station] = surface;
        } else {
            if (unsafe) {
                if (water == null) penalty += 24;
                else water.wing(spanTwice(station));
            }
            upper[station] = Math.max(upper[station], surface);
            penalty += Math.abs((long) surface - center[station]);
        }
        if (++column < size()) return false;
        long cost = penalty + terrainCost() + (water == null ? 0 : water.cost());
        int rank = costs.size();
        while (rank > 0 && cost < costs.get(rank - 1)) rank--;
        if (rank < costs.size()) trials.add(rank, trials.remove(costs.size()));
        costs.add(rank, cost);
        // 只有零代价的平原才能提前试楼。同分保留粗筛次序，已拒的端楼不会因重排被重试。
        boolean tryEndpoint = cost == 0 || done();
        column = run = 0;
        penalty = 0;
        if (!done()) selectAxis();
        return tryEndpoint;
    }

    private int spanTwice(int station) {
        return along[Math.min(along.length - 1, station + 1)] - along[Math.max(0, station - 1)];
    }

    /** 双向估算两翼高地抬升后的谷地填高。接缝旁的加密站只按实际距离计算坡长。 */
    private long terrainCost() {
        long cost = 0;
        for (int i = 1; i < along.length; i++) {
            cost += Math.abs((long) center[i] - center[i - 1]);
            upper[i] = Math.max(upper[i], upper[i - 1] - (along[i] - along[i - 1]) / 4);
        }
        int highRun = 0;
        for (int i = along.length - 1; i >= 0; i--) {
            if (i + 1 < along.length)
                upper[i] = Math.max(upper[i], upper[i + 1] - (along[i + 1] - along[i]) / 4);
            long extra = (long) upper[i] - center[i];
            highRun = extra > 20 ? highRun + 1 : 0;
            cost += extra * (2 + highRun);
        }
        return cost;
    }
}
