package local.plaincraft.greatwall.gameplay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import local.plaincraft.greatwall.component.ImportedWallTemplate;
import local.plaincraft.greatwall.generation.TerrainMarkers;
import local.plaincraft.greatwall.model.WallTypes.*;
import org.junit.jupiter.api.Test;

/** 按真实区块标记登记，核验坐标分桶、半径筛选及原有返回次序。 */
class SiteRuntimeIndexTest {
    private static final String H = "a".repeat(64);
    private static final String DIMENSION = "minecraft:overworld";
    private static final SiteId BEACON = new SiteId("fixture", SiteKind.BEACON, 1);

    @Test void negativeCoordinatesResolveAtBothSidesOfChunkBoundaries() {
        var positions = List.of(new Point3i(-17, 70, -1), new Point3i(-16, 70, -16),
                new Point3i(-1, 70, 0), new Point3i(0, 70, -1),
                new Point3i(15, 70, 15), new Point3i(16, 70, 16));
        try (var index = index()) {
            var buckets = new LinkedHashMap<ChunkKey, List<BlockEntityIntent>>();
            for (int i = 0; i < positions.size(); i++) {
                var pos = positions.get(i);
                buckets.computeIfAbsent(owner(pos), ignored -> new ArrayList<>())
                        .add(firepit(pos, i, Map.of("proof", "proof-" + i)));
            }
            buckets.forEach((key, entities) -> load(index, key, entities, List.of()));
            for (int i = 0; i < positions.size(); i++) {
                var pos = positions.get(i);
                assertEquals(i, index.firepit(pos).orElseThrow().ordinal());
                assertTrue(index.generatedAndUntouched(pos, "proof-" + i));
                assertFalse(index.generatedAndUntouched(pos, "other-proof"));
                assertTrue(index.firepit(new Point3i(pos.x(), pos.y() + 1, pos.z())).isEmpty());
            }
        }
    }

    @Test void aMatchingCoordinateInAnotherChunkCannotSupplyGameplayOwnership() {
        var pos = new Point3i(-1, 70, -17);
        var foreign = new ChunkKey(DIMENSION, 4, 5);
        try (var index = index()) {
            load(index, foreign, List.of(firepit(pos, 99, Map.of("proof", "foreign"))), List.of());
            assertTrue(index.firepit(pos).isEmpty(), "别的区块的同坐标记录不属于查询区块");
            assertTrue(index.spawner(pos).isEmpty());
            assertFalse(index.generatedAndUntouched(pos, "foreign"));

            load(index, owner(pos), List.of(firepit(pos, 2, Map.of("proof", "owner"))), List.of());
            assertEquals(2, index.firepit(pos).orElseThrow().ordinal());
            assertTrue(index.generatedAndUntouched(pos, "owner"));
            assertFalse(index.generatedAndUntouched(pos, "foreign"));

            index.unloaded(owner(pos));
            assertTrue(index.firepit(pos).isEmpty(), "所有者卸载后不能借用其它桶的重复记录");
            assertFalse(index.generatedAndUntouched(pos, "foreign"));
        }
    }

    @Test void bucketLookupKeepsDecorativeFireAndTombstoneRules() {
        var decoration = new Point3i(-16, 70, 0);
        var beacon = new Point3i(-15, 70, 0);
        var removed = new Point3i(-14, 70, 0);
        var entities = List.of(firepit(decoration, 0, Map.of(ImportedWallTemplate.DECORATION, "{}")),
                firepit(beacon, 1, Map.of(ImportedWallTemplate.DECORATION, "{}", "beaconWall", "fixture")),
                firepit(removed, 2, Map.of("proof", "proof", "tombstoned", "true")));
        try (var index = index()) {
            load(index, owner(decoration), entities, List.of());
            assertTrue(index.firepit(decoration).isEmpty());
            assertTrue(index.firepit(beacon).isPresent());
            assertTrue(index.firepit(removed).isEmpty());
            assertFalse(index.generatedAndUntouched(removed, "proof"));
        }
    }

    @Test void nearbySlotsCrossNegativeChunkEdgesAndKeepHorizontalDistanceAndSortOrder() {
        var center = new Point3i(-1, 70, -1);
        var tower = new SiteId("fixture", SiteKind.ENEMY_TOWER, 2);
        var firstTower = new SiteId("fixture", SiteKind.ENEMY_TOWER, 1);
        var fort = new SiteId("fixture", SiteKind.FORT, 1);
        var first = slot(firstTower, 0, new Point3i(-1, 170, -1));
        var second = slot(tower, 0, new Point3i(-4, 70, 3));
        var third = slot(tower, 1, new Point3i(2, 70, 3));
        var fourth = slot(fort, 0, new Point3i(-1, 70, -6));
        var outsideCircle = slot(firstTower, 1, new Point3i(3, 70, 3));
        var outsideChunks = slot(firstTower, 2, new Point3i(80, 70, 80));
        try (var index = index()) {
            loadSlots(index, List.of(fourth, third, outsideChunks, second, outsideCircle, first));
            load(index, new ChunkKey(DIMENSION, 10, 10), List.of(), List.of(first));
            assertEquals(List.of(first, second, third, fourth), index.nearbySlots(center, 5),
                    "保留水平圆形距离、高程不参与距离，以及原站点排序");
            assertEquals(List.of(first), index.nearbySlots(center, 0));
        }
    }

    @Test void maximumRadiusAtIntegerCoordinateEdgesDoesNotOverflow() {
        for (int edge : new int[] {Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            int inside = edge < 0 ? edge + 64 : edge - 64;
            var center = new Point3i(edge, 70, edge);
            var atCenter = slot(BEACON, 0, center);
            var atRadius = slot(BEACON, 1, new Point3i(inside, 70, edge));
            var outsideCircle = slot(BEACON, 2, new Point3i(inside, 70, inside));
            try (var index = index()) {
                loadSlots(index, List.of(outsideCircle, atRadius, atCenter));
                assertEquals(List.of(atCenter, atRadius), index.nearbySlots(center, 64));
            }
        }
    }

    private static BlockEntityIntent firepit(Point3i pos, int ordinal, Map<String, String> fields) {
        return new BlockEntityIntent(pos, "minecraft:campfire", BEACON, ordinal, fields);
    }

    @Test void garrisonSkipsConfirmedSlotsUntilTheirChunkIsReloaded() {
        var tower = new SiteId("fixture", SiteKind.ENEMY_TOWER, 1);
        var fort = new SiteId("fixture", SiteKind.FORT, 1);
        var first = slot(tower, 0, new Point3i(-3, 72, 1));
        var second = slot(fort, 0, new Point3i(-1, 72, 1));
        var both = List.of(first, second);
        try (var index = index()) {
            loadSlots(index, both);
            var original = index.pendingSlots();
            assertEquals(both, original);
            assertSame(original, index.pendingSlots());
            index.markConsumed(first);
            var pending = index.pendingSlots();
            assertEquals(List.of(second), pending);
            assertEquals(both, index.allSlots());
            index.markConsumed(first);
            loadSlots(index, both);
            assertSame(pending, index.pendingSlots());
            index.unloaded(owner(first.feet()));
            index.markConsumed(first);
            assertTrue(index.pendingSlots().isEmpty());
            loadSlots(index, both);
            assertEquals(both, index.pendingSlots(), "重载后重新查询持久记录");
        }
    }

    @Test void splitSiteUsesTheCurrentOwnerAndReplacementResetsOnlyThatChunk() {
        var tower = new SiteId("fixture", SiteKind.ENEMY_TOWER, 1);
        var left = slot(tower, 0, new Point3i(-1, 70, 0));
        var right = slot(tower, 1, new Point3i(0, 70, 0));
        var moved = slot(tower, 1, new Point3i(1, 70, 0));
        var first = new TerrainMarkers.Marker(H, H, H, 1L, true, List.of(), List.of(),
                List.of(left), Map.of(tower, DecayState.INTACT));
        var second = new TerrainMarkers.Marker(H, H, H, 1L, true, List.of(), List.of(),
                List.of(right), Map.of(tower, DecayState.INTACT));
        var replacement = new TerrainMarkers.Marker(H, H, H, 2L, true, List.of(), List.of(),
                List.of(moved), Map.of(tower, DecayState.PARTIAL));
        try (var index = index()) {
            assertFalse(index.loaded(new ChunkKey("minecraft:the_nether", 0, 0), second));
            assertTrue(index.loaded(owner(left.feet()), first));
            assertTrue(index.loaded(owner(right.feet()), second));
            assertFalse(index.loaded(owner(right.feet()), second), "重复完成通知不重建索引");
            index.markConsumed(left);
            index.markConsumed(right);
            assertTrue(index.loaded(owner(right.feet()), replacement));
            assertFalse(index.pending(right));
            assertEquals(List.of(moved), index.pendingSlots());
            assertEquals(DecayState.PARTIAL, index.realized(moved));
            assertEquals(DecayState.INTACT, index.realized(left));
            index.unloaded(owner(left.feet()));
            assertEquals(DecayState.PARTIAL, index.realized(tower).orElseThrow());
            index.unloaded(owner(right.feet()));
            assertTrue(index.realized(tower).isEmpty());
            assertTrue(index.pendingSlots().isEmpty());
        }
    }

    private static SpawnSlot slot(SiteId site, int ordinal, Point3i pos) {
        return new SpawnSlot(site, ordinal, pos, "minecraft:pillager");
    }

    private static ChunkKey owner(Point3i pos) {
        return new ChunkKey(DIMENSION, Math.floorDiv(pos.x(), 16), Math.floorDiv(pos.z(), 16));
    }

    private static void loadSlots(SiteRuntimeIndex index, List<SpawnSlot> slots) {
        var buckets = new LinkedHashMap<ChunkKey, List<SpawnSlot>>();
        for (var slot : slots) buckets.computeIfAbsent(owner(slot.feet()), ignored -> new ArrayList<>()).add(slot);
        buckets.forEach((key, values) -> load(index, key, List.of(), values));
    }

    private static void load(SiteRuntimeIndex index, ChunkKey key, List<BlockEntityIntent> entities,
            List<SpawnSlot> slots) {
        index.loaded(key, new TerrainMarkers.Marker(H, H, H, 0L, true, List.of(), entities, slots, Map.of()));
    }

    private static SiteRuntimeIndex index() {
        var recipe = new WorldRecipe(new UUID(0, 1), "fixture", 0L, DIMENSION, new Point3i(0, 64, 0),
                new Axis(new Point3i(0, 64, 0), 1 << 30, 0), new DimensionBounds(-64, 320, 29_999_000),
                new GenerationConfig(1, 1, 2048, 4, 150000, 256, 512, 64L << 20, 64L << 20,
                        32L << 20, H), H, H, H, H);
        return new SiteRuntimeIndex(recipe);
    }
}
