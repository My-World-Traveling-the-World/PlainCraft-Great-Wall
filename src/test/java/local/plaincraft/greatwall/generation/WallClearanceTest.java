package local.plaincraft.greatwall.generation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.model.WallTypes.BlockSpec;
import org.junit.jupiter.api.Test;
import static local.plaincraft.greatwall.generation.WallClearance.Material.*;
import static org.junit.jupiter.api.Assertions.*;

class WallClearanceTest {
    private static final ChunkKey OWNER = new ChunkKey("minecraft:overworld", -95, -26);

    @Test void edgeClearanceSkipsOnlyTheProtectedColumnAcrossYields() {
        int x = -1512, z = -405;
        var outline = new WallClearance.Outline();
        outline.include(voxel(x + 1, 90, z, Part.ROOF));
        var terrain = new Terrain();
        terrain.fill(x, z, 92, 100);
        terrain.fill(x + 1, z, 92, 100);
        var cursor = new WallClearance(outline, OWNER, 640, new SanctuaryAvoidance(x - 1024, z, 1024));
        var ticks = new AtomicInteger();
        while (!cursor.advance(terrain, () -> ticks.incrementAndGet() % 8 == 0)) assertTrue(ticks.get() < 2000);
        for (int y = 92; y <= 100; y++) {
            assertEquals(NATURAL, terrain.material(x, y, z));
            assertEquals(AIR, terrain.material(x + 1, y, z));
        }
    }

    @Test void stairEdgeDoesNotLowerTheYardAroundTheRestOfTheTower() {
        var site = new SiteId("fixture", SiteKind.BEACON, 2);
        var stone = new BlockSpec("minecraft:stone", Map.of());
        var outline = new WallClearance.Outline();
        outline.include(new VoxelIntent(new Point3i(0, 82, 0), IntentKind.SOLID, Part.CORE, stone, site, 400, true, false));
        outline.include(new VoxelIntent(new Point3i(12, 72, 0), IntentKind.SOLID, Part.PARAPET, stone, site, 400, true, false));
        assertEquals(81, outline.floor(1));
        assertEquals(71, outline.floor(13));
        assertEquals(75, outline.floor(12 + 6 * 16));
    }

    @Test void fullGateRemovesAllElevenIntrusionsIncludingSevenBelowItsEaves() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var gate = local.plaincraft.greatwall.component.ImportedGateBody.compile(
                new SiteId("fixture", SiteKind.GATE, 2), new Point3i(-1541, 88, -370),
                net.minecraft.world.level.block.Rotation.NONE, 42);
        var dirt = List.of(new Point3i(-1539, 82, -388), new Point3i(-1540, 78, -387),
                new Point3i(-1539, 81, -387), new Point3i(-1540, 78, -386), new Point3i(-1540, 78, -385),
                new Point3i(-1540, 78, -384), new Point3i(-1539, 78, -383), new Point3i(-1524, 90, -366),
                new Point3i(-1524, 90, -365), new Point3i(-1525, 90, -364), new Point3i(-1524, 90, -364));
        var owners = new HashMap<ChunkKey, Terrain>();
        for (var p : dirt) {
            var owner = new ChunkKey(OWNER.dimension(), p.x() >> 4, p.z() >> 4);
            owners.computeIfAbsent(owner, Terrain::new).map.put(p, NATURAL);
        }
        owners.forEach((owner, terrain) -> {
            var outline = new WallClearance.Outline();
            for (var voxel : gate.voxels()) {
                var p = voxel.pos();
                if (p.x() >> 4 == owner.x() && p.z() >> 4 == owner.z()) outline.include(voxel);
            }
            assertTrue(new WallClearance(outline, owner, 640).advance(terrain, () -> false));
            assertTrue(terrain.map.isEmpty(), terrain.map::toString);
        });
    }

    @Test void gateClearsSuspendedDirtBetweenStoreysAndReservesAnApronAcrossChunks() {
        int x = OWNER.x() * 16 - 1, z = OWNER.z() * 16 + 7;
        var source = new WallClearance.Outline();
        var adjacent = new WallClearance.Outline();
        var here = new ChunkKey(OWNER.dimension(), OWNER.x() - 1, OWNER.z());
        var terrain = new Terrain(here);
        var east = new Terrain();
        for (int y : new int[]{87, 97, 98}) {
            var p = new Point3i(x, y, z);
            source.include(new VoxelIntent(p, IntentKind.SOLID, Part.CORE, new BlockSpec("minecraft:oak_log", Map.of()),
                    new SiteId("gate", SiteKind.GATE, 2), 700, true, false));
            terrain.map.put(p, NATURAL);
        }
        terrain.map.put(new Point3i(x, 90, z), NATURAL);
        terrain.map.put(new Point3i(x, 92, z), PROTECTED);
        var guard = new StructurePlacementGuard();
        guard.publishBorder(OWNER.x() - 1, OWNER.z(), source);
        adjacent.neighbors(guard.bordersAround(OWNER.x(), OWNER.z()));
        for (int d = 1; d <= 7; d++) east.fill(x + d, z, 87, 109);
        assertTrue(new WallClearance(source, here, 640).advance(terrain, () -> false));
        assertTrue(new WallClearance(adjacent, OWNER, 640).advance(east, () -> false));
        assertEquals(AIR, terrain.material(x, 90, z));
        assertEquals(PROTECTED, terrain.material(x, 92, z));
        assertEquals(NATURAL, terrain.material(x, 97, z));
        assertEquals(AIR, east.material(x + 2, 87, z));
        assertEquals(AIR, east.material(x + 6, 91, z));
        assertEquals(NATURAL, east.material(x + 7, 92, z));
    }

    @Test void publishedEdgeCutsOnlyTwoNaturalColumnsAcrossTheSeamInEitherOrder() {
        int x = OWNER.x() * 16, z = OWNER.z() * 16 + 7;
        for (boolean neighborFirst : new boolean[]{true, false}) {
            var published = new StructurePlacementGuard();
            var west = new WallClearance.Outline();
            west.include(voxel(x - 1, 80, z, Part.ROOF));
            var local = new WallClearance.Outline();
            local.include(voxel(x, 74, z + 1, Part.FOUNDATION));
            if (neighborFirst) published.publishBorder(OWNER.x() - 1, OWNER.z(), west);
            published.publishBorder(OWNER.x(), OWNER.z(), local);
            if (!neighborFirst) published.publishBorder(OWNER.x() - 1, OWNER.z(), west);
            local.neighbors(published.bordersAround(OWNER.x(), OWNER.z()));
            var terrain = new Terrain();
            for (int dx = 0; dx < 3; dx++) terrain.fill(x + dx, z, 80, 87);
            terrain.fill(x, z + 1, 82, 88);
            assertTrue(new WallClearance(local, OWNER, 640).advance(terrain, () -> false));
            assertEquals(AIR, terrain.material(x, 82, z));
            assertEquals(NATURAL, terrain.material(x, 81, z));
            assertEquals(AIR, terrain.material(x + 1, 83, z));
            assertEquals(NATURAL, terrain.material(x + 1, 82, z));
            assertEquals(NATURAL, terrain.material(x + 2, 84, z));
            assertEquals(NATURAL, terrain.material(x, 84, z + 1));
        }
    }

    @Test void emptyCornerUsesDiagonalRoofButNeverTheFoundationOrASupersededPlan() {
        var published = new StructurePlacementGuard();
        var corner = new WallClearance.Outline();
        var local = new WallClearance.Outline();
        corner.include(voxel(16, 80, 16, Part.ROOF));
        published.publishBorder(1, 1, corner);
        local.neighbors(published.bordersAround(0, 0));
        assertEquals(82, local.floor(255));
        assertEquals(Integer.MIN_VALUE, local.floor(254));
        var foundation = new WallClearance.Outline();
        foundation.include(voxel(16, 80, 16, Part.FOUNDATION));
        published.publishBorder(1, 1, foundation);
        assertNull(published.bordersAround(0, 0));
    }

    @Test void clearsTheHillsideOverTheWalkwayAndStopsAtTheTemplateRoof() {
        var outline = new WallClearance.Outline();
        var blocks = new Terrain();
        int x = -1512, z = -405;
        outline.include(voxel(x, 90, z, Part.FLOOR));
        outline.include(voxel(x + 1, 103, z, Part.ROOF));
        outline.include(voxel(x + 1, 90, z, Part.FLOOR));
        blocks.fill(x, z, 93, 111);
        blocks.fill(x + 1, z, 102, 108);
        blocks.fill(x - 1, z, 89, 93);
        blocks.fill(x - 3, z, 89, 94);
        blocks.fill(x, z, 120, 125);
        var cursor = new WallClearance(outline, OWNER, 640);
        var ticks = new AtomicInteger();
        while (!cursor.advance(blocks, () -> ticks.incrementAndGet() % 7 == 0))
            assertTrue(ticks.get() < 2_000);
        for (int y = 93; y <= 111; y++) assertEquals(AIR, blocks.material(x, y, z));
        assertEquals(NATURAL, blocks.material(x, 120, z));
        assertEquals(AIR, blocks.material(x + 1, 104, z));
        assertEquals(NATURAL, blocks.material(x + 1, 103, z));
        assertEquals(NATURAL, blocks.material(x + 1, 102, z));
        assertEquals(NATURAL, blocks.material(x - 1, 91, z));
        assertEquals(AIR, blocks.material(x - 1, 92, z));
        assertEquals(NATURAL, blocks.material(x - 3, 93, z));
    }

    @Test void respectsProtectedBlocksReservedColumnsAndTheChunkEdge() {
        var outline = new WallClearance.Outline();
        int x = OWNER.x() * 16, z = OWNER.z() * 16;
        var blocks = new Terrain();
        outline.include(voxel(x, 82, z, Part.ROOF));
        outline.include(voxel(x + 1, 80, z, Part.FOUNDATION));
        blocks.fill(x, z, 83, 103);
        blocks.fill(x + 1, z, 81, 90);
        blocks.map.put(new Point3i(x, 87, z), PROTECTED);
        var cursor = new WallClearance(outline, OWNER, 640);
        assertTrue(cursor.advance(blocks, () -> false));
        assertEquals(AIR, blocks.material(x, 86, z));
        assertEquals(PROTECTED, blocks.material(x, 87, z));
        assertEquals(NATURAL, blocks.material(x, 88, z));
        assertEquals(NATURAL, blocks.material(x + 1, 85, z));
    }

    @Test void waterUnderTheGateDoesNotExemptItsRoofFromClearance() {
        var outline = new WallClearance.Outline();
        for (int x = 0; x <= 1; x++) {
            outline.include(new VoxelIntent(new Point3i(x, 63, 0), IntentKind.FLUID, Part.WATER,
                    new BlockSpec("minecraft:water", Map.of()), new SiteId("water", SiteKind.WATER_GATE, 1),
                    400, true, true));
            outline.include(voxel(x, x == 0 ? 85 : 60, 0, Part.ROOF));
        }
        assertEquals(85, outline.floor(0));
        assertEquals(Integer.MIN_VALUE, outline.floor(1));
    }

    @Test void flowerAndCanopyFootprintsUseRealColumnsIncludingThoseAcrossTheBoundary() {
        var structures = new StructurePlacementGuard();
        structures.mark(1, 0, new long[]{1, 0, 0, 0});
        var tree = new Bounds(7, -64, 0, 10, 512, 3);
        assertTrue(structures.intersects(tree, 7));
        assertFalse(structures.intersects(tree, 2));
        assertTrue(structures.intersects(tree));
    }

    @Test void plantingLocationsAreStableAndEveryChunkTriesTwoToFourTrees() {
        var first = landscape(104);
        assertEquals(first, landscape(104));
        assertNotEquals(first, landscape(105));
        assertTrue(first.stream().anyMatch(p -> p.y() == 1));
        assertTrue(first.stream().anyMatch(p -> p.y() == 2));
        for (int x = -32; x < 32; x++) {
            int owner = x;
            long count = first.stream().filter(p -> p.y() == 2 && (p.x() >> 4) == owner).count();
            assertTrue(count >= 2 && count <= 4);
        }
    }

    private static List<Point3i> landscape(long seed) {
        var points = new ArrayList<Point3i>();
        for (int cx = -32; cx < 32; cx++) {
            int chunk = cx;
            WallLandscaping.plant((x, z, tree, color) -> {
                int radius = tree ? 3 : 0;
                assertEquals(chunk, (x - radius) >> 4);
                assertEquals(chunk, (x + radius) >> 4);
                assertEquals(-1, (z - radius) >> 4);
                assertEquals(-1, (z + radius) >> 4);
                points.add(new Point3i(x, tree ? 2 : 1, z));
                return true;
            }, seed, chunk, -1);
        }
        return points;
    }

    private static VoxelIntent voxel(int x, int y, int z, Part part) {
        return new VoxelIntent(new Point3i(x, y, z), IntentKind.SOLID, part,
                new BlockSpec("minecraft:stone_bricks", Map.of()), new SiteId("wall", SiteKind.WALL, 1),
                400, true, true);
    }

    private static final class Terrain implements WallClearance.Column {
        final ChunkKey owner;
        Terrain() { this(OWNER); }
        Terrain(ChunkKey owner) { this.owner = owner; }
        final Map<Point3i, WallClearance.Material> map = new HashMap<>();
        void fill(int x, int z, int start, int end) {
            for (int y = start; y <= end; y++) map.put(new Point3i(x, y, z), NATURAL);
        }
        public WallClearance.Material material(int x, int y, int z) {
            assertEquals(owner.x(), x >> 4);
            assertEquals(owner.z(), z >> 4);
            return map.getOrDefault(new Point3i(x, y, z), AIR);
        }
        public void clear(int x, int y, int z) {
            assertEquals(NATURAL, map.remove(new Point3i(x, y, z)));
        }
    }
}
