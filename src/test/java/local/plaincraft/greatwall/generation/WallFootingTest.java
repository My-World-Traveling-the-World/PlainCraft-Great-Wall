package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.compat.road.WallRoadGuard;
import local.plaincraft.greatwall.component.ImportedTowerBody;
import local.plaincraft.greatwall.component.ImportedWallTemplate;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.model.WallTypes.BlockSpec;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class WallFootingTest {
    @BeforeAll static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @AfterEach void resetRoadGuard() { WallRoadGuard.clear(); }

    @Test void ownershipCodecKeepsCoordinateOrderAndRejectsDuplicatePoints() {
        var points = new HashSet<Point3i>();
        for (int y : List.of(Integer.MIN_VALUE, -64, 0, Integer.MAX_VALUE)) {
            for (int z = -16; z < 0; z++) {
                points.add(new Point3i(-16, y, z));
                points.add(new Point3i(-1, y, z));
            }
        }
        var beacon = new Point3i(-1, -64, -1);
        var owned = new TerrainMarkers.Ownership(7, points, Set.of(beacon));
        var mask = assertInstanceOf(OwnershipMask.class, owned.mask());
        assertEquals(points, mask);
        assertEquals(points.hashCode(), mask.hashCode());
        var foreign = new Point3i(15, -64, -1);
        points.add(foreign);
        assertFalse(mask.contains(foreign));
        assertThrows(IllegalArgumentException.class, () -> new TerrainMarkers.Ownership(7, mask, Set.of(foreign)));
        var mixed = new TerrainMarkers.Ownership(7, points, Set.of(beacon, foreign));
        assertEquals(points, mixed.mask());
        points.clear();
        assertEquals(129, mixed.mask().size());

        var codec = TerrainMarkers.OWNERSHIP_CODEC;
        var ops = com.mojang.serialization.JsonOps.INSTANCE;
        var saved = codec.encodeStart(ops, owned).getOrThrow();
        var entries = saved.getAsJsonObject().getAsJsonArray("mask");
        var expected = mask.stream().sorted(java.util.Comparator.comparingInt(Point3i::x)
                .thenComparingInt(Point3i::y).thenComparingInt(Point3i::z)).toList();
        for (int i = 0; i < expected.size(); i++) {
            var row = entries.get(i).getAsJsonObject();
            assertEquals(expected.get(i), new Point3i(row.get("x").getAsInt(),
                    row.get("y").getAsInt(), row.get("z").getAsInt()));
        }
        var restored = codec.parse(ops, saved).getOrThrow();
        assertInstanceOf(OwnershipMask.class, restored.mask());
        assertEquals(owned, restored);
        entries.add(entries.get(0));
        assertTrue(codec.parse(ops, saved).error().isPresent());
    }

    @Test void fillsAirAndWaterBelowTheFrozenFootWithItsOwnMaterial() {
        var bastion = new Terrain(-1821, -169);
        bastion.solid(-1821, 72, -169, SiteKind.BASTION, Part.FOUNDATION, Blocks.POLISHED_ANDESITE);
        bastion.set(-1821, 68, -169, Blocks.MUD);
        bastion.finish();
        assertEquals(List.of(69, 70, 71), bastion.written.stream().map(Point3i::y).toList());
        assertTrue(bastion.written.stream().allMatch(p -> bastion.read(p).is(Blocks.POLISHED_ANDESITE)));

        var pier = new Terrain(-2320, 477);
        pier.solid(-2320, 62, 477, SiteKind.SLUICE, Part.FOUNDATION, Blocks.POLISHED_ANDESITE);
        pier.set(-2320, 61, 477, Blocks.WATER);
        pier.set(-2320, 60, 477, Blocks.WATER);
        pier.set(-2320, 59, 477, Blocks.CLAY);
        pier.finish();
        assertEquals(List.of(60, 61), pier.written.stream().map(Point3i::y).toList());
        assertTrue(pier.written.stream().allMatch(p -> pier.read(p).is(Blocks.POLISHED_ANDESITE)));
        assertTrue(pier.read(new Point3i(-2320, 59, 477)).is(Blocks.CLAY));
    }

    @Test void deepEmbeddedBaseUsesTheSameSiteDeckFromAnotherChunkAndRetriesFromBelow() {
        var terrain = new Terrain(-2044, 352);
        terrain.solid(-2044, 74, 352, SiteKind.OUTPOST, Part.CORE, Blocks.POLISHED_ANDESITE);
        terrain.set(-2044, 39, 352, Blocks.STONE);
        terrain.finish();
        assertTrue(terrain.written.isEmpty(), "只有本块的悬空实物不足以确认模板底板");
        var neighbor = new Terrain(-2060, 352);
        neighbor.solid(-2060, 88, 352, SiteKind.OUTPOST, Part.FLOOR, Blocks.STONE_BRICKS);
        terrain.structures.publishBorder(neighbor.owner.x(), neighbor.owner.z(), neighbor.outline);
        terrain.rejectY = 46;
        assertThrows(IllegalStateException.class, terrain::finish);
        assertEquals(6, terrain.written.size());
        assertEquals(7, terrain.ownership.mask().size());
        terrain.rejectY = Integer.MIN_VALUE;
        var cursor = terrain.cursor();
        var budget = new AtomicInteger();
        while (!terrain.advance(cursor, () -> budget.incrementAndGet() % 4 == 0))
            assertTrue(budget.get() < 1000);
        terrain.finish();
        assertEquals(34, terrain.written.size());
        for (int y = 40; y < 74; y++) {
            assertEquals(new Point3i(-2044, y, 352), terrain.written.get(y - 40));
            assertTrue(terrain.read(terrain.written.get(y - 40)).is(Blocks.POLISHED_ANDESITE));
        }
        assertTrue(WallRoadGuard.blocksExact(-2044, 40, 352));
        assertEquals(35, terrain.ownership.mask().size());
        var box = new Bounds(-2044, 40, 352, -2043, 41, 353);
        assertTrue(terrain.structures.intersects(box, 0));
        var saved = TerrainMarkers.OWNERSHIP_CODEC.encodeStart(com.mojang.serialization.JsonOps.INSTANCE,
                terrain.ownership).getOrThrow();
        var restored = TerrainMarkers.OWNERSHIP_CODEC.parse(com.mojang.serialization.JsonOps.INSTANCE, saved).getOrThrow();
        WallRoadGuard.clear();
        var reloaded = new StructurePlacementGuard();
        WallPlanSupport.publishOwnedColumns(terrain.plan(), restored, reloaded);
        assertTrue(WallRoadGuard.blocksExact(-2044, 40, 352));
        assertTrue(reloaded.intersects(box, 0));
        assertFalse(reloaded.intersects(new Bounds(-2044, 39, 352, -2043, 40, 353), 0));
    }

    @Test void actualThreeOpeningSluiceExtendsOnlyItsBottomPiers() {
        var component = ImportedTowerBody.compile(ImportedWallTemplate.Asset.WATER,
                new SiteId("test", SiteKind.SLUICE, 144282), new Point3i(41, 15, 10),
                new Point3i(-2297, 78, 469), Rotation.NONE, 1, null, null);
        var chunks = new HashMap<ChunkKey, Terrain>();
        var structures = new StructurePlacementGuard();
        var palette = new HashMap<BlockSpec, BlockState>();
        for (var voxel : component.voxels()) {
            var p = voxel.pos();
            var owner = owner(p.x(), p.z());
            var terrain = chunks.computeIfAbsent(owner, key -> new Terrain(p.x(), p.z()));
            terrain.structures = structures;
            terrain.voxels.add(voxel);
            terrain.outline.include(voxel);
            terrain.blocks.put(p, palette.computeIfAbsent(voxel.state(), BlockCatalog::resolveState));
        }
        chunks.forEach((key, t) -> structures.publishBorder(key.x(), key.z(), t.outline));
        for (int x = -2338; x <= -2256; x++) for (int z = 459; z <= 479; z++) {
            var terrain = chunks.get(owner(x, z));
            if (terrain == null) continue;
            terrain.set(x, 62, z, Blocks.WATER);
            terrain.set(x, 61, z, Blocks.WATER);
            terrain.set(x, 60, z, Blocks.SAND);
        }
        chunks.values().forEach(Terrain::finish);
        assertTrue(chunks.get(owner(-2256, 469)).read(new Point3i(-2256, 61, 469)).is(Blocks.STONE));
        for (int x : new int[]{-2314, -2297, -2280}) {
            assertTrue(chunks.get(owner(x, 469)).read(new Point3i(x, 62, 469)).is(Blocks.WATER));
        }
        for (var terrain : chunks.values()) for (var p : terrain.written) {
            int distance = Math.abs(p.x() + 2297);
            assertFalse(distance <= 7 || distance >= 12 && distance <= 22, p::toString);
        }
    }

    @Test void lowestReservedIntentArchAndPassPavingBlockDownwardExtensions() {
        var terrain = new Terrain(0, 0);
        int x = 0;
        for (var kind : List.of(IntentKind.KEEP, IntentKind.FLUID, IntentKind.OWNED_VOID)) {
            terrain.solid(x, 67, 0, SiteKind.GATE, Part.FOUNDATION, Blocks.STONE);
            terrain.outline.include(new VoxelIntent(new Point3i(x, 63, 0), kind, Part.AIR,
                    new BlockSpec("minecraft:air", Map.of()), new SiteId("test", SiteKind.GATE, 1),
                    900, true, false));
            terrain.set(x++, 57, 0, Blocks.STONE);
        }
        terrain.solid(3, 63, 0, SiteKind.PASS, Part.FLOOR, Blocks.POLISHED_ANDESITE);
        terrain.solid(4, 77, 0, SiteKind.PASS, Part.FLOOR, Blocks.STONE);
        terrain.solid(5, 69, 0, SiteKind.PASS, Part.CORE, Blocks.STONE);
        for (x = 3; x <= 5; x++) terrain.set(x, 57, 0, Blocks.STONE);
        terrain.finish();
        assertTrue(terrain.written.isEmpty());
    }

    @Test void stopsAtWorldBoundsAndProtectsEntitiesFluidsEditsAndSanctuaryColumns() {
        var terrain = new Terrain(0, 0);
        for (int x = 0; x <= 9; x++) {
            terrain.solid(x, 5, 0, SiteKind.WALL, Part.CORE, Blocks.STONE);
            if (x != 0) terrain.set(x, 0, 0, Blocks.STONE);
        }
        terrain.set(1, 3, 0, Blocks.CHEST);
        terrain.set(2, 3, 0, Blocks.LAVA);
        terrain.set(3, 3, 0, Blocks.OAK_FENCE);
        terrain.changed.add(new Point3i(4, 3, 0));
        terrain.sanctuaries = new SanctuaryAvoidance(6, 0, 1);
        terrain.set(8, 4, 0, Blocks.GRASS_BLOCK);
        terrain.set(9, 1, 0, Blocks.SEAGRASS);
        terrain.set(9, 2, 0, Blocks.WATER);
        terrain.set(9, 3, 0, Blocks.SHORT_GRASS);
        terrain.solid(31, 5, 0, SiteKind.WALL, Part.CORE, Blocks.STONE);
        terrain.finish();
        assertEquals(4, terrain.written.size());
        assertTrue(terrain.written.stream().allMatch(p -> p.x() == 9));
    }

    @Test void rechecksChangesBetweenProbeAndFirstWrite() {
        var terrain = new Terrain(0, 0);
        terrain.solid(0, 4, 0, SiteKind.WALL, Part.CORE, Blocks.STONE);
        terrain.set(0, 0, 0, Blocks.GRAVEL);
        var cursor = terrain.cursor();
        var calls = new AtomicInteger();
        assertFalse(cursor.advance(terrain, () -> calls.incrementAndGet() > 4));
        terrain.set(0, 1, 0, Blocks.CHEST);
        assertTrue(cursor.advance(terrain, () -> false));
        assertTrue(terrain.written.isEmpty());
    }

    private static ChunkKey owner(int x, int z) {
        return new ChunkKey("minecraft:overworld", x >> 4, z >> 4);
    }

    private static final class Terrain implements PublishedPlanPainter.World<BlockState> {
        final ChunkKey owner;
        final WallClearance.Outline outline = new WallClearance.Outline();
        final Map<Point3i, BlockState> blocks = new HashMap<>();
        final List<Point3i> written = new ArrayList<>();
        final Set<Point3i> changed = new HashSet<>();
        final List<VoxelIntent> voxels = new ArrayList<>();
        TerrainMarkers.Ownership ownership;
        StructurePlacementGuard structures = new StructurePlacementGuard();
        SanctuaryAvoidance sanctuaries = SanctuaryAvoidance.none();
        int rejectY = Integer.MIN_VALUE;

        Terrain(int x, int z) { owner = owner(x, z); }
        void set(int x, int y, int z, Block block) {
            blocks.put(new Point3i(x, y, z), block.defaultBlockState());
        }
        void solid(int x, int y, int z, SiteKind kind, Part part, Block block) {
            set(x, y, z, block);
            var voxel = new VoxelIntent(new Point3i(x, y, z), IntentKind.SOLID, part,
                    BlockCatalog.specification(block.defaultBlockState()), new SiteId("test", kind, 1),
                    400, true, part == Part.FLOOR);
            voxels.add(voxel);
            outline.include(voxel);
        }
        ChunkWritePlan plan() {
            String hash = "0".repeat(64);
            return new ChunkWritePlan(owner, hash, hash, voxels, List.of(), List.of(), List.of(),
                    List.of(), List.of(), hash);
        }
        WallFooting cursor() {
            return new WallFooting(outline.footings, owner, structures, sanctuaries, changed::contains);
        }
        boolean advance(WallFooting cursor, java.util.function.BooleanSupplier shouldYield) {
            try {
                return cursor.advance(this, shouldYield);
            } finally {
                cursor.publish(points -> {
                    var plan = plan();
                    if (ownership == null) ownership = WallPlanSupport.prepare(plan, () -> {}).ownership();
                    ownership = WallPlanSupport.includeFootings(plan, ownership, points, structures);
                });
            }
        }
        void finish() { assertTrue(advance(cursor(), () -> false)); }
        public boolean validHeight(int y) { return y >= 0 && y < 320; }
        public BlockState resolve(BlockSpec spec) { return BlockCatalog.resolveState(spec); }
        public BlockState read(Point3i p) {
            assertEquals(owner, owner(p.x(), p.z()));
            assertTrue(validHeight(p.y()));
            return blocks.getOrDefault(p, Blocks.AIR.defaultBlockState());
        }
        public boolean write(Point3i p, BlockState state) {
            if (p.y() == rejectY) return false;
            written.add(p);
            blocks.put(p, state);
            return true;
        }
        public void finish(Set<Point3i> satisfied, boolean complete) { fail(); }
        public void failure(Point3i p, RuntimeException failure) { throw failure; }
    }
}
