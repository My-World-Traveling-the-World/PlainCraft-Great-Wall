package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import local.plaincraft.greatwall.model.StructureRemoval;
import local.plaincraft.greatwall.model.WallTypes.Bounds;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import org.junit.jupiter.api.Test;

class StructureCleanupCursorTest {
    private static StructureRemoval structure(Bounds... pieces) {
        return new StructureRemoval("minecraft:village_plains@0,0",
                new Bounds(-32, 0, -32, 64, 100, 64), List.of(pieces));
    }

    private static final class World implements StructureCleanupCursor.World<String> {
        private final Map<Point3i, String> blocks = new HashMap<>();
        private final Set<Point3i> owned = new HashSet<>();
        private final Set<Point3i> containers = new HashSet<>();
        private final Set<Point3i> written = new HashSet<>();
        private boolean fail;
        private int groundTop = 10, waterTop = 10;
        public int minY() { return 0; }
        public int maxYExclusive() { return 100; }
        public int naturalTop(int x, int z) { return groundTop; }
        public String natural(int x, int y, int z) { return y < groundTop ? "stone" : y < waterTop ? "water" : "air"; }
        public boolean owned(int x, int y, int z) { return owned.contains(new Point3i(x, y, z)); }
        public String read(int x, int y, int z) {
            return blocks.getOrDefault(new Point3i(x, y, z), natural(x, y, z));
        }
        public void write(int x, int y, int z, String state) {
            if (fail) throw new IllegalStateException("模拟一次写入失败");
            var pos = new Point3i(x, y, z);
            blocks.put(pos, state);
            containers.remove(pos);
            written.add(pos);
        }
        private void put(int x, int y, int z, String value) { blocks.put(new Point3i(x, y, z), value); }
    }

    private static void finish(StructureCleanupCursor<String> cursor) {
        int calls = 0;
        while (!cursor.advance(17, () -> false)) assertTrue(++calls < 10000);
    }

    @Test void wholeCrossChunkBuildingLosesBothHalvesAndItsBasement() {
        var removal = structure(new Bounds(14, 6, 0, 19, 24, 2));
        var world = new World();
        for (int x = 14; x < 19; x++) for (int z = 0; z < 2; z++) {
            world.put(x, 6, z, "air");
            world.put(x, 12, z, "bricks");
            world.put(x, 23, z, "roof");
        }
        finish(new StructureCleanupCursor<>(removal, 0, 0, world));
        assertEquals("roof", world.read(16, 23, 0), "尚未加载的另一块等待续办");
        finish(new StructureCleanupCursor<>(removal, 1, 0, world));
        for (int x = 14; x < 19; x++) for (int z = 0; z < 2; z++) {
            assertEquals("stone", world.read(x, 6, z));
            assertEquals("air", world.read(x, 12, z));
            assertEquals("air", world.read(x, 23, z));
        }
    }

    @Test void foundationsBelowPieceBoundsAreRemovedWithoutLiftingGroundToRoof() {
        var removal = structure(new Bounds(0, 17, 0, 1, 24, 1));
        var world = new World();
        for (int y = 10; y < 24; y++) world.put(0, y, 0, "bricks");
        finish(new StructureCleanupCursor<>(removal, 0, 0, world));
        assertEquals("stone", world.read(0, 9, 0));
        for (int y = 10; y < 24; y++) assertEquals("air", world.read(0, y, 0));
    }

    @Test void gapsBetweenVillagePiecesAndNeighbouringBuildingsStayOutsideCleanup() {
        var removal = structure(new Bounds(0, 10, 0, 1, 14, 1), new Bounds(3, 10, 0, 4, 14, 1));
        var world = new World();
        for (int x = 0; x < 5; x++) world.put(x, 11, 0, "bricks");
        finish(new StructureCleanupCursor<>(removal, 0, 0, world));
        assertEquals("air", world.read(0, 11, 0));
        assertEquals("bricks", world.read(1, 11, 0));
        assertEquals("bricks", world.read(2, 11, 0));
        assertEquals("air", world.read(3, 11, 0));
        assertEquals("bricks", world.read(4, 11, 0));
    }

    @Test void alreadyBuiltWallAndItsOwnedAirSurviveCleanup() {
        var removal = structure(new Bounds(0, 6, 0, 2, 24, 2));
        var world = new World();
        world.put(0, 11, 0, "wall");
        world.owned.add(new Point3i(0, 11, 0));
        world.put(1, 7, 0, "air");
        world.owned.add(new Point3i(1, 7, 0));
        world.put(1, 11, 1, "bricks");
        finish(new StructureCleanupCursor<>(removal, 0, 0, world));
        assertEquals("wall", world.read(0, 11, 0));
        assertEquals("air", world.read(1, 7, 0));
        assertEquals("air", world.read(1, 11, 1));
    }

    @Test void negativeChunkCoordinatesDoNotWriteAcrossTheOwnerBoundary() {
        var removal = structure(new Bounds(-17, 10, -2, 1, 14, 1));
        var world = new World();
        for (int x = -17; x <= 0; x++) for (int z = -2; z <= 0; z++) world.put(x, 11, z, "bricks");
        finish(new StructureCleanupCursor<>(removal, -1, -1, world));
        assertEquals("bricks", world.read(-17, 11, -1));
        assertEquals("bricks", world.read(-1, 11, 0));
        assertEquals("bricks", world.read(0, 11, -1));
        assertEquals("air", world.read(-16, 11, -2));
        assertTrue(world.written.stream().allMatch(p -> Math.floorDiv(p.x(), 16) == -1
                && Math.floorDiv(p.z(), 16) == -1));
    }

    @Test void yieldAndWriteFailureKeepTheSameUnfinishedVoxelForRetry() {
        var removal = structure(new Bounds(0, 10, 0, 1, 14, 1));
        var world = new World();
        world.put(0, 10, 0, "bricks");
        var cursor = new StructureCleanupCursor<>(removal, 0, 0, world);
        assertFalse(cursor.advance(4096, () -> true));
        assertEquals(0, cursor.changed());
        world.fail = true;
        assertThrows(IllegalStateException.class, () -> cursor.advance(4096, () -> false));
        world.fail = false;
        finish(cursor);
        assertEquals("air", world.read(0, 10, 0));
        assertEquals(1, cursor.changed());
    }

    @Test void reloadingAndRepeatingTheCleanupIsIdempotentAndRemovesContainers() {
        var removal = structure(new Bounds(0, 10, 0, 1, 14, 1));
        var world = new World();
        world.put(0, 10, 0, "chest");
        world.containers.add(new Point3i(0, 10, 0));
        finish(new StructureCleanupCursor<>(removal, 0, 0, world));
        assertTrue(world.containers.isEmpty());
        var retry = new StructureCleanupCursor<>(removal, 0, 0, world);
        finish(retry);
        assertEquals(0, retry.changed());
    }

    @Test void foundationsUnderWaterAreRemovedDownToTheNaturalBed() {
        var removal = structure(new Bounds(0, 10, 0, 1, 14, 1));
        var world = new World();
        world.groundTop = 5;
        world.waterTop = 10;
        for (int y = 5; y < 14; y++) world.put(0, y, 0, "bricks");
        finish(new StructureCleanupCursor<>(removal, 0, 0, world));
        for (int y = 5; y < 10; y++) assertEquals("water", world.read(0, y, 0));
        assertEquals("stone", world.read(0, 4, 0));
        assertEquals("air", world.read(0, 13, 0));
    }
}
