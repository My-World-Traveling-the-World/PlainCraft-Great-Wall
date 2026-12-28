package local.plaincraft.greatwall.compat.road;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import local.plaincraft.greatwall.api.WallRoadApi;
import local.plaincraft.greatwall.compat.biome.RouteBiomeMask;
import local.plaincraft.greatwall.generation.CorridorBoxes;
import local.plaincraft.greatwall.generation.CorridorIndex;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.planning.PlanningFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 用实际四格群系涂写结果对拍道路停铺查询，覆盖边界、路幅、弯道与会话清理。 */
final class WallBiomeRoadExclusionTest {
    private static final String OVERWORLD = "minecraft:overworld";
    private static final UUID SESSION = UUID.fromString("00000000-0000-0000-0000-0000000000ab");

    @AfterEach void reset() { WallRoadGuard.clear(); }

    @Test void chunkySelectionMatchesTwoSeparatePublishedCorridors() {
        for (int x : new int[]{-256, 256, 256}) {
            var line = plans(OVERWORLD, new int[][]{{x, -17}, {x + 4, -17}});
            WallRoadGuard.publishBiomeCorridor(CorridorIndex.prepare(line, OVERWORLD));
        }
        var actual = WallRoadGuard.publishedBiomeChunks();
        var unique = new java.util.HashSet<Long>();
        for (long chunk : actual) assertTrue(unique.add(chunk));
        assertFalse(unique.contains(0L));
        for (int z = -10; z <= 10; z++) {
            for (int x = -25; x <= 25; x++) {
                boolean painted = WallRoadGuard.biomeExcludesRoadBox(x * 16, z * 16, x * 16 + 15, z * 16 + 15);
                assertEquals(painted, unique.contains((long) z << 32 | (x & 0xffffffffL)));
            }
        }
        WallRoadGuard.clear();
        assertEquals(0, WallRoadGuard.publishedBiomeChunks().length);
    }

    @Test void everyQuartPhaseMatchesActualPaintingAtNegativeAndPositiveEdges() {
        var plans = plans(OVERWORLD, new int[][]{{-19, -9}, {-15, -9}});
        WallRoadGuard.publishBiomeCorridor(CorridorIndex.prepare(plans, OVERWORLD));
        var masks = new HashMap<Long, RouteBiomeMask>();
        var boxes = CorridorBoxes.hard(plans, OVERWORLD);
        int minX = boxes.stream().mapToInt(Bounds::minX).min().orElseThrow() - RouteBiomeMask.BIOME_GROWTH;
        int maxX = boxes.stream().mapToInt(Bounds::maxXExclusive).max().orElseThrow() + RouteBiomeMask.BIOME_GROWTH;
        int minZ = boxes.stream().mapToInt(Bounds::minZ).min().orElseThrow() - RouteBiomeMask.BIOME_GROWTH;
        int maxZ = boxes.stream().mapToInt(Bounds::maxZExclusive).max().orElseThrow() + RouteBiomeMask.BIOME_GROWTH;
        for (int x = minX - 5; x <= maxX + 5; x++) {
            for (int offset = -5; offset <= 5; offset++) {
                compare(plans, masks, x, minZ + offset);
                compare(plans, masks, x, maxZ + offset);
            }
        }
        for (int z = minZ - 5; z <= maxZ + 5; z++) {
            for (int offset = -5; offset <= 5; offset++) {
                compare(plans, masks, minX + offset, z);
                compare(plans, masks, maxX + offset, z);
            }
        }
        assertTrue(WallRoadApi.biomeExcludesRoad(-19, -9));
        assertFalse(WallRoadApi.biomeExcludesRoad(1000, 1000));
    }

    @Test void roadWidthMatchesPaintingOfEveryCoveredColumnWithoutExtraPadding() {
        var plans = plans(OVERWORLD, new int[][]{{-19, -9}, {-15, -9}});
        WallRoadGuard.publishBiomeCorridor(CorridorIndex.prepare(plans, OVERWORLD));
        var masks = new HashMap<Long, RouteBiomeMask>();
        int edge = CorridorBoxes.hard(plans, OVERWORLD).stream()
                .mapToInt(Bounds::maxXExclusive).max().orElseThrow() + RouteBiomeMask.BIOME_GROWTH;
        for (int radius : new int[]{0, 1, 3, 7}) {
            for (int x = edge - 12; x <= edge + 12; x++) {
                boolean expected = false;
                for (int dx = -radius; dx <= radius; dx++) {
                    for (int dz = -radius; dz <= radius; dz++) {
                        expected |= painted(plans, masks, x + dx, -9 + dz);
                    }
                }
                assertEquals(expected, WallRoadApi.biomeExcludesRoad(x, -9, radius),
                        "路幅 x=" + x + " radius=" + radius);
            }
        }
        assertEquals(WallRoadApi.biomeExcludesRoad(edge, -9),
                WallRoadApi.biomeExcludesRoad(edge, -9, -1));
    }

    @Test void bendKeepsTheUnpaintedHoleInsideItsOverallEnvelope() {
        var plans = plans(OVERWORLD, new int[][]{{-360, -360}, {-360, 360}, {360, 360}});
        WallRoadGuard.publishBiomeCorridor(CorridorIndex.prepare(plans, OVERWORLD));
        assertTrue(WallRoadApi.biomeExcludesRoad(-360, 0));
        assertTrue(WallRoadApi.biomeExcludesRoad(0, 360));
        assertFalse(WallRoadApi.biomeExcludesRoad(0, 0));
        assertFalse(WallRoadApi.biomeExcludesRoad(0, 0, 7));
    }

    @Test void repeatedOwnerPublicationAndReopenKeepOnlyCurrentCorridors() {
        var plans = plans(OVERWORLD, new int[][]{{-19, -9}, {-15, -9}});
        var corridor = CorridorIndex.prepare(plans, OVERWORLD);
        for (int owner = 0; owner < 10000; owner++) WallRoadGuard.publishBiomeCorridor(corridor);
        assertEquals(1, WallRoadGuard.biomeCorridorCount());
        WallRoadGuard.clear();
        assertEquals(0, WallRoadGuard.biomeCorridorCount());
        assertFalse(WallRoadApi.biomeExcludesRoad(-19, -9));
        WallRoadGuard.publishBiomeCorridor(CorridorIndex.prepare(plans, OVERWORLD));
        assertEquals(1, WallRoadGuard.biomeCorridorCount());
        assertTrue(WallRoadApi.biomeExcludesRoad(-19, -9));
    }

    @Test void foreignDimensionCannotPublishAnOverworldRoadExclusion() {
        String dimension = "minecraft:the_nether";
        var plans = plans(dimension, new int[][]{{-19, -9}, {-15, -9}});
        var corridor = CorridorIndex.prepare(plans, dimension);
        assertThrows(IllegalArgumentException.class, () -> WallRoadGuard.publishBiomeCorridor(corridor));
        assertEquals(0, WallRoadGuard.biomeCorridorCount());
    }

    @Test void horizontalStructureBroadphaseUsesTheSameQuartFootprintAtEveryHeight() {
        var plans = plans(OVERWORLD, new int[][]{{-19, -9}, {-15, -9}});
        WallRoadGuard.publishBiomeCorridor(CorridorIndex.prepare(plans, OVERWORLD));
        for (int x = -110; x <= 80; x += 3) {
            for (int z = -100; z <= 80; z += 5) {
                for (int[] size : List.of(new int[]{1, 1}, new int[]{19, 2}, new int[]{2, 19})) {
                    boolean expected = false;
                    for (int dx = 0; dx < size[0]; dx++) for (int dz = 0; dz < size[1]; dz++)
                        expected |= WallRoadApi.biomeExcludesRoad(x + dx, z + dz);
                    for (int y : new int[]{-64, 64, 300}) {
                        var building = new Bounds(x, y, z, x + size[0], y + 2, z + size[1]);
                        assertEquals(expected, WallRoadGuard.biomeExcludesStructure(building), building.toString());
                    }
                }
            }
        }
        WallRoadGuard.clear();
        assertFalse(WallRoadGuard.biomeExcludesStructure(new Bounds(-20, 64, -10, -14, 72, -8)));
    }

    @Test void roadBoxQueryMatchesEveryCoveredColumn() {
        var plans = plans(OVERWORLD, new int[][]{{-360, -360}, {-360, 360}, {360, 360}});
        WallRoadGuard.publishBiomeCorridor(CorridorIndex.prepare(plans, OVERWORLD));
        var random = new java.util.Random(20261219L);
        for (int trial = 0; trial < 300; trial++) {
            int minX = random.nextInt(900) - 450;
            int minZ = random.nextInt(900) - 450;
            int maxX = minX + random.nextInt(20);
            int maxZ = minZ + random.nextInt(20);
            boolean expected = false;
            for (int x = minX; x <= maxX && !expected; x++) {
                for (int z = minZ; z <= maxZ && !expected; z++) {
                    expected = WallRoadGuard.biomeExcludesRoad(x, z);
                }
            }
            assertEquals(expected, WallRoadGuard.biomeExcludesRoadBox(minX, minZ, maxX, maxZ),
                    "整盒群系查询须等价于盒内任意列命中");
        }
        assertFalse(WallRoadGuard.biomeExcludesRoadBox(0, 0, 0, 0), "弯道包围盒里的未涂写空洞仍可用");
    }

    private static void compare(PlanWindow plans, Map<Long, RouteBiomeMask> masks, int x, int z) {
        assertEquals(painted(plans, masks, x, z), WallRoadApi.biomeExcludesRoad(x, z),
                "群系涂写 x=" + x + " z=" + z);
    }

    private static boolean painted(PlanWindow plans, Map<Long, RouteBiomeMask> masks, int x, int z) {
        int ownerX = Math.floorDiv(x, 16), ownerZ = Math.floorDiv(z, 16);
        long key = ((long) ownerX << 32) ^ (ownerZ & 0xffffffffL);
        var mask = masks.computeIfAbsent(key, ignored -> RouteBiomeMask.compile(
                new RouteBiomeMask.MaskKey(SESSION, OVERWORLD, PlanningFixtures.HASH, 1L, ownerX, ownerZ),
                plans, 0, ownerX * 16, ownerZ * 16));
        return mask.paintQuart(Math.floorDiv(x, 4) * 4, Math.floorDiv(z, 4) * 4);
    }

    private static PlanWindow plans(String dimension, int[][] points) {
        var recipe = PlanningFixtures.recipe(0, dimension);
        var geometry = PlanningFixtures.geometry(recipe, 0, Optional.empty());
        var stations = new ArrayList<Station>();
        for (int i = 0; i < points.length; i++) {
            stations.add(new Station(i * 4L * 256, new Point2q(points[i][0] * 256L, points[i][1] * 256L), 84, 0));
        }
        return new PlanWindow(List.of(new SegmentPlan(geometry,
                new PrefixSummary(0, 0, Optional.empty(), PlanningFixtures.HASH),
                new StationTable(stations, List.of(), PlanningFixtures.HASH), List.of(), PlanningFixtures.HASH)));
    }
}
