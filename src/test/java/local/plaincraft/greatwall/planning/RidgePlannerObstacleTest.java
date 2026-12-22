package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.generation.CorridorStructureScan.OwnedBox;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.junit.jupiter.api.Test;

class RidgePlannerObstacleTest {
    private static RouteShape routeWith(WorldRecipe recipe, StructureObstacleIndex obstacles, int slice) {
        var planner = new RidgePlanner(recipe, new AnchorField(recipe));
        planner.setObstacles(obstacles);
        try (var oracle = AnalyticTerrainOracle.ridge(true)) {
            var cursor = planner.begin(new SegmentKey(recipe.recipeHash(), recipe.dimension(), 0), oracle);
            while (planner.advance(cursor, slice) != WorkState.DONE) { }
            return planner.finish(cursor);
        }
    }

    @Test void emptyIndexMatchesUnmodifiedPlanner() {
        var recipe = PlanningFixtures.recipe(9282026);
        var plain = routeWith(recipe, StructureObstacleIndex.empty(8), 64);
        var base = new RidgePlanner(recipe, new AnchorField(recipe));
        try (var oracle = AnalyticTerrainOracle.ridge(true)) {
            var cursor = base.begin(new SegmentKey(recipe.recipeHash(), recipe.dimension(), 0), oracle);
            while (base.advance(cursor, 64) != WorkState.DONE) { }
            var expected = base.finish(cursor);
            assertEquals(expected.points().size(), plain.points().size());
            for (int i = 0; i < expected.points().size(); i++) {
                assertEquals(expected.points().get(i), plain.points().get(i));
            }
        }
    }

    @Test void routePointsAvoidInjectedObstacle() {
        // 轴线由 (1000,64,0) 沿正 X 方向延伸，在北半走廊放置障碍，保留靠近中轴的绕行空间。
        var recipe = PlanningFixtures.recipe(9282026);
        var box = new OwnedBox("minecraft:village", 0L,
                new BoundingBox(1400, 0, -279, 1600, 256, -100));
        var obstacles = StructureObstacleIndex.of(List.of(box), 8);
        var route = routeWith(recipe, obstacles, 64);

        for (Point2q point : route.points()) {
            int x = FixedMath.floorBlock(point.xQ8());
            int z = FixedMath.floorBlock(point.zQ8());
            boolean insideBody = x >= 1400 && x <= 1600 && z >= -279 && z <= -100;
            assertFalse(insideBody, "route point (" + x + "," + z + ") entered the obstacle body at segment 0");
        }
    }

    @Test void landCorridorAvoidsAStructureAndReportsAnUnavoidableOne() {
        var recipe = AdaptiveSiteSearchTest.recipe();
        var village = new OwnedBox("minecraft:village", 0L,
                new BoundingBox(1400, 0, -32, 1600, 256, 32));
        var index = StructureObstacleIndex.of(List.of(village), 8);
        var route = routeWith(recipe, index, 64);
        assertEquals(0, route.degradation());
        for (var point : route.points()) assertFalse(index.blocked(point.xQ8(), point.zQ8()));

        var barrier = new OwnedBox("minecraft:village", 0L,
                new BoundingBox(1400, 0, -600, 1600, 256, 600));
        var blocked = routeWith(recipe, StructureObstacleIndex.of(List.of(barrier), 8), 64);
        assertEquals(1, blocked.degradation(), "两侧都被挡住时向施工阶段报告冲突");
        assertEquals(route.end(), blocked.end());
    }

    @Test void fullBlockedCorridorDegradesInsteadOfCuttingThrough() {
        // 用宽 20000 格的合成障碍覆盖整个侧移走廊，验证不可绕行时上报退化。
        var recipe = PlanningFixtures.recipe(9282026);
        var box = new OwnedBox("minecraft:village", 0L,
                new BoundingBox(1400, 0, -10000, 1600, 256, 10000));
        var obstacles = StructureObstacleIndex.of(List.of(box), 8);
        var route = routeWith(recipe, obstacles, 64);
        // 退化计数应标明候选未能完成正常绕行。
        assertTrue(route.degradation() >= 1, "full-blocked corridor should degrade, got " + route.degradation());
    }
}
