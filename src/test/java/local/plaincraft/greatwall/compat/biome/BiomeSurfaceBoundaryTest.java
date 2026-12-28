package local.plaincraft.greatwall.compat.biome;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.compat.road.WallRoadGuard;
import local.plaincraft.greatwall.component.BuildingLandmarks;
import local.plaincraft.greatwall.generation.CorridorIndex;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.planning.PlanningFixtures;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.QuartPos;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 原生区块离线涂写与三维结构保护逐格对拍，覆盖负坐标、四种取整相位和世界上下界。 */
class BiomeSurfaceBoundaryTest {
    private static MappedRegistry<Biome> biomes;
    private static Climate.Sampler sampler;
    private static final int[] HEIGHTS = {-63, -62, -61, -60, -3, -2, -1, 0, 61, 62, 63, 64, 315, 316, 317, 318};

    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var lookup = VanillaRegistries.createLookup();
        var source = lookup.lookupOrThrow(Registries.BIOME);
        biomes = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        biomes.register(Biomes.PLAINS, source.getOrThrow(Biomes.PLAINS).value(), RegistrationInfo.BUILT_IN);
        biomes.register(Biomes.DESERT, source.getOrThrow(Biomes.DESERT).value(), RegistrationInfo.BUILT_IN);
        biomes.register(GATE, source.getOrThrow(Biomes.FOREST).value(), RegistrationInfo.BUILT_IN);
        biomes.freeze();
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        sampler = RandomState.create(settings.value(), lookup.lookupOrThrow(Registries.NOISE), 20261225L).sampler();
    }

    @AfterEach void reset() { WallRoadGuard.clear(); }

    private static final net.minecraft.resources.ResourceKey<Biome> GATE = net.minecraft.resources.ResourceKey.create(
            Registries.BIOME, GreatWallBiomeRuntime.BIOME_ID.withPath("gate"));

    @Test void citySnapshotKeepsTheOuterQuartAndLetsTheNeighbouringChunkPaint() {
        var identity = biomes.getHolderOrThrow(Biomes.DESERT);
        for (boolean injected : List.of(false, true)) {
            var session = UUID.randomUUID();
            var areas = new SanctuaryAvoidance(List.of(new SanctuaryAvoidance.Circle(0, 0, 1024, injected)));
            var runtime = new GreatWallBiomeRuntime(session, "minecraft:overworld",
                    PlanningFixtures.HASH, 1, Runnable::run, areas);
            runtime.bindIdentity(identity);
            for (int x : new int[]{-544, -548}) {
                var pos = new ChunkPos(x >> 4, -880 >> 4);
                var chunk = chunk(pos);
                chunk.setBlockState(new BlockPos(x + 2, 64, -878), Blocks.STONE.defaultBlockState(), false);
                Heightmap.primeHeightmaps(chunk, EnumSet.of(Heightmap.Types.WORLD_SURFACE));
                var mask = RouteBiomeMask.compile(new RouteBiomeMask.MaskKey(session, "minecraft:overworld",
                        PlanningFixtures.HASH, 1, pos.x, pos.z), plans(x + 2, -878), 0,
                        pos.getMinBlockX(), pos.getMinBlockZ());
                var before = chunk.getNoiseBiome(x >> 2, 16, -880 >> 2);
                boolean protectedQuart = injected && x == -544;
                assertEquals(!protectedQuart, GreatWallBiomeWriter.paint(chunk, sampler, mask, runtime));
                assertEquals(protectedQuart ? before : identity, chunk.getNoiseBiome(x >> 2, 16, -880 >> 2));
            }
            runtime.closeAsync().join();
        }
    }

    @Test void landmarkPackDecodesEveryBuildingAndRegistersItsOwnIdentity() throws IOException {
        var ops = VanillaRegistries.createLookup().createSerializationContext(JsonOps.INSTANCE);
        String root = "/resourcepacks/great_wall_biome/data/plaincraft_great_wall/";
        assertEquals(14, BuildingLandmarks.names().size());
        for (var name : BuildingLandmarks.names()) {
            try (var biome = getClass().getResourceAsStream(root + "worldgen/biome/" + name + ".json");
                 var registration = getClass().getResourceAsStream(root + "lithostitched/biome_injector/"
                         + name + "_registration.json")) {
                assertNotNull(biome, name);
                assertNotNull(registration, name);
                var json = JsonParser.parseString(new String(biome.readAllBytes(), StandardCharsets.UTF_8));
                Biome.DIRECT_CODEC.parse(ops, json).getOrThrow();
                for (var stage : json.getAsJsonObject().getAsJsonArray("features"))
                    for (var feature : stage.getAsJsonArray()) assertNotEquals("minecraft:trees_plains", feature.getAsString());
                var injector = JsonParser.parseString(new String(registration.readAllBytes(), StandardCharsets.UTF_8));
                assertEquals("plaincraft_great_wall:" + name, injector.getAsJsonObject().get("biome").getAsString());
            }
        }
    }

    @Test void publishedBuildingUsesItsOwnVolumeAboveAndBelowTheCorridorBand() {
        var r = PlanningFixtures.recipe(0);
        var h = PlanningFixtures.HASH;
        var config = new GenerationConfig(WallRecipeRules.LAND_FIRST_PLANNING, WallRecipeRules.LANDMARKS,
                2048, 4, 150000, 384, 512, 67108864, 67108864, 33554432, h);
        var recipe = new WorldRecipe(r.instance(), r.wallId(), r.seed(), r.dimension(), r.frozenSpawn(), r.axis(),
                r.bounds(), config, h, h, h, h);
        var key = new ChunkKey(r.dimension(), -2, -3);
        var plan = plans(-24, -40).plans().getFirst();
        var gate = new SiteId(r.wallId(), SiteKind.GATE, 1);
        var frame = new Frame(new Point2q(-44 * 256L + 128, -40 * 256L + 128), 1 << 30, 0, 79, true);
        var site = new SiteRecord(gate, 0, frame, new Bounds(-100, 64, -59, 13, 106, -27),
                SiteState.PLANNED, Optional.empty(), Optional.empty());
        var window = new PlanWindow(List.of(new SegmentPlan(plan.geometry(), plan.prefix(), plan.stations(), List.of(site), h)));
        var corridor = CorridorIndex.prepareStartupWindow(window, recipe);
        var runtime = new GreatWallBiomeRuntime(UUID.randomUUID(), r.dimension(), h, 1, Runnable::run);
        var parent = biomes.getHolderOrThrow(Biomes.DESERT);
        runtime.bindIdentity(parent);
        runtime.bindBuildings(biomes, (x, y, z, climate) -> biomes.getHolderOrThrow(Biomes.PLAINS));
        var empty = new ChunkWritePlan(key, h, h, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), h);
        runtime.refreshPrepared(empty, corridor, 1);
        assertTrue(runtime.buildingPaint(runtime.require(key).key()).zones().isEmpty(), "未编译的楼址不能领取到访任务");
        var built = new ChunkWritePlan(key, h, h, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                new WriteMetadata(h, 0, List.of(), Map.of(gate, DecayState.INTACT)), h);
        var mask = runtime.refreshPrepared(built, corridor, 1);
        var chunk = chunk();
        for (int x = -30; x <= -18; x += 4)
            chunk.setBlockState(new BlockPos(x, 64, -42), Blocks.STONE.defaultBlockState(), false);
        Heightmap.primeHeightmaps(chunk, EnumSet.of(Heightmap.Types.WORLD_SURFACE));
        // 左侧四格列仅一处接触圣名城外沿。该列的长城群系和楼顶覆盖都应被拦住。
        var boundary = new GreatWallBiomeRuntime(UUID.randomUUID(), r.dimension(), h, 1, Runnable::run,
                new SanctuaryAvoidance(-28 - 1024, -42, 1024));
        boundary.bindIdentity(parent);
        boundary.bindBuildings(biomes, (x, y, z, climate) -> biomes.getHolderOrThrow(Biomes.PLAINS));
        var edgeMask = boundary.refreshPrepared(built, corridor, 1);
        var before = chunk.getNoiseBiome(-7, 16, -11);
        assertTrue(GreatWallBiomeWriter.paint(chunk, sampler, edgeMask, boundary));
        assertEquals(before, chunk.getNoiseBiome(-7, 16, -11));
        assertFalse(chunk.getNoiseBiome(-7, 25, -11).is(GATE));
        assertEquals(parent, chunk.getNoiseBiome(-6, 16, -11));
        assertFalse(GreatWallBiomeWriter.paint(chunk, sampler, edgeMask, boundary));
        boundary.closeAsync().join();
        assertTrue(GreatWallBiomeWriter.paint(chunk, sampler, mask, runtime));
        assertTrue(chunk.getNoiseBiome(-7, 16, -11).is(GATE));
        assertTrue(chunk.getNoiseBiome(-7, 25, -11).is(GATE), "楼顶高于普通走廊涂写带");
        assertFalse(chunk.getNoiseBiome(-7, 26, -11).is(GATE));
        assertEquals(parent, chunk.getNoiseBiome(-6, 16, -11), "接墙端属于普通长城群系");
        assertTrue(GreatWallBiomeWriter.intersectsPaintedBiome(chunk, -26, -42, 100, 101, parent));
        assertFalse(GreatWallBiomeWriter.paint(chunk, sampler, mask, runtime));
        runtime.release(key);
        runtime.publishPrepared(new ChunkKey(r.dimension(), -1, -3), corridor, 1);
        assertFalse(GreatWallBiomeWriter.paint(chunk, sampler, runtime.require(key), runtime),
                "只有邻段掩码时不能抢先撤楼");
        assertTrue(chunk.getNoiseBiome(-7, 16, -11).is(GATE));
        assertTrue(chunk.getNoiseBiome(-7, 25, -11).is(GATE));
        runtime.refreshPrepared(built, corridor, 1);
        long revision = runtime.coverageRevision();
        var raised = new Frame(frame.center(), frame.txQ30(), frame.tzQ30(), 119, true);
        var moved = new SiteRecord(gate, 0, raised, new Bounds(-100, 104, -59, 13, 146, -27),
                SiteState.PLANNED, Optional.empty(), Optional.empty());
        var updated = new PlanWindow(List.of(new SegmentPlan(plan.geometry(), plan.prefix(), plan.stations(), List.of(moved), h)));
        var newCorridor = CorridorIndex.prepareStartupWindow(updated, recipe);
        runtime.refreshPrepared(built, newCorridor, 1);
        assertTrue(runtime.coverageRevision() > revision);
        assertTrue(GreatWallBiomeWriter.paint(chunk, sampler, runtime.require(key), runtime));
        assertEquals(parent, chunk.getNoiseBiome(-7, 16, -11));
        assertTrue(chunk.getNoiseBiome(-7, 25, -11).is(Biomes.PLAINS), "改高后旧屋顶应恢复天然群系");
        assertTrue(chunk.getNoiseBiome(-7, 35, -11).is(GATE));
        assertFalse(GreatWallBiomeWriter.intersectsPaintedBiome(chunk, -26, -42, 100, 101, parent));
        revision = runtime.coverageRevision();
        runtime.refreshPrepared(empty, newCorridor, 1);
        assertTrue(runtime.coverageRevision() > revision);
        assertTrue(GreatWallBiomeWriter.paint(chunk, sampler, runtime.require(key), runtime));
        assertTrue(chunk.getNoiseBiome(-7, 35, -11).is(Biomes.PLAINS), "撤楼后仅有带外旧楼层也须重绘");
        assertFalse(GreatWallBiomeWriter.paint(chunk, sampler, runtime.require(key), runtime));
        runtime.release(key);
        assertTrue(runtime.buildingPaint(mask.key()).zones().isEmpty());
        runtime.closeAsync().join();
    }

    @Test void nativeQuartPaintingAndStructureBoundaryAgreeAtEveryBuildHeight() {
        var chunk = chunk();
        int minX = chunk.getPos().getMinBlockX(), minZ = chunk.getPos().getMinBlockZ();
        for (int index = 0; index < HEIGHTS.length; index++) {
            chunk.setBlockState(new BlockPos(minX + (index % 4) * 4 + 2, HEIGHTS[index],
                    minZ + (index / 4) * 4 + 2), Blocks.STONE.defaultBlockState(), false);
        }
        Heightmap.primeHeightmaps(chunk, EnumSet.of(Heightmap.Types.WORLD_SURFACE));
        var plans = plans(minX + 8, minZ + 8);
        var corridor = CorridorIndex.prepareStartupWindow(plans, "minecraft:overworld");
        var runtime = new GreatWallBiomeRuntime(UUID.randomUUID(), "minecraft:overworld",
                PlanningFixtures.HASH, 1, Runnable::run);
        // 发布点远离本块，确认真实涂写可以取得相邻窗口的外圈掩码。
        runtime.publishPrepared(new ChunkKey("minecraft:overworld", 0, 0), corridor, 0);
        var mask = runtime.require(new ChunkKey("minecraft:overworld", -2, -3));
        var identity = biomes.getHolderOrThrow(Biomes.DESERT);
        WallRoadGuard.publishBiomeCorridor(corridor);
        assertTrue(GreatWallBiomeWriter.paint(chunk, sampler, mask, identity));
        for (int index = 0; index < HEIGHTS.length; index++) {
            int x = minX + (index % 4) * 4, z = minZ + (index / 4) * 4;
            int low = Math.floorDiv(Math.max(-64, HEIGHTS[index] - 8), 4) * 4;
            int high = (Math.floorDiv(Math.min(320, HEIGHTS[index] + 32) - 1, 4) + 1) * 4;
            for (int y = -64; y < 320; y++) {
                boolean expected = y >= low && y < high;
                int section = chunk.getSectionIndex(y);
                var actual = chunk.getSection(section).getBiomes().get(
                        QuartPos.quartLocal(QuartPos.fromBlock(x)),
                        QuartPos.quartLocal(QuartPos.fromBlock(y)),
                        QuartPos.quartLocal(QuartPos.fromBlock(z)));
                assertEquals(expected, identity.equals(actual), "实际涂写列=" + index + " y=" + y);
                var structure = new Bounds(x, y, z, x + 1, y + 1, z + 1);
                assertEquals(expected, WallRoadGuard.biomeExcludesStructure(structure,
                        (sx, sz, lowY, highY) -> GreatWallBiomeWriter.intersectsPaintedBiome(
                                chunk, sx, sz, lowY, highY, identity)),
                        "结构保护列=" + index + " y=" + y);
            }
        }
        assertFalse(GreatWallBiomeWriter.paint(chunk, sampler, mask, identity), "同一范围重刷不能重复改调色板");
        runtime.closeAsync().join();
    }

    @Test void absentHeightmapDoesNotCreateTerrainEvidenceOrCancelAnUndergroundStructure() {
        var chunk = chunk();
        var plans = plans(-24, -40);
        WallRoadGuard.publishBiomeCorridor(CorridorIndex.prepareStartupWindow(plans, "minecraft:overworld"));
        var mask = RouteBiomeMask.compile(new RouteBiomeMask.MaskKey(UUID.randomUUID(), "minecraft:overworld",
                PlanningFixtures.HASH, 1, -2, -3), plans, 0, -32, -48);
        assertFalse(chunk.hasPrimedHeightmap(Heightmap.Types.WORLD_SURFACE));
        assertFalse(GreatWallBiomeWriter.paint(chunk, sampler, mask, biomes.getHolderOrThrow(Biomes.DESERT)));
        assertFalse(WallRoadGuard.biomeExcludesStructure(new Bounds(-25, -50, -41, -23, -30, -39),
                (x, z, low, high) -> GreatWallBiomeWriter.intersectsPaintedBiome(
                        chunk, x, z, low, high, biomes.getHolderOrThrow(Biomes.DESERT))));
        assertFalse(chunk.hasPrimedHeightmap(Heightmap.Types.WORLD_SURFACE));
    }

    @Test void horizontalRoadExclusionRemainsIndependentOfTheStructureHeight() {
        WallRoadGuard.publishBiomeCorridor(
                CorridorIndex.prepareStartupWindow(plans(-24, -40), "minecraft:overworld"));
        var underground = new Bounds(-25, -50, -41, -23, -30, -39);
        WallRoadGuard.BiomeColumn actualColumn = (x, z, low, high) -> low < 96 && high > 56;
        assertFalse(WallRoadGuard.biomeExcludesStructure(underground, actualColumn));
        assertTrue(WallRoadGuard.biomeExcludesRoad(-24, -40), "道路仍按用户要求停铺整个水平群系范围");
        assertTrue(WallRoadGuard.biomeExcludesStructure(
                new Bounds(-25, 60, -41, -23, 80, -39), actualColumn));
    }

    @Test void savedPaintedVolumeKeepsItsProtectionWhenTheLiveHeightmapChanges() {
        var chunk = chunk();
        var identity = biomes.getHolderOrThrow(Biomes.DESERT);
        var plans = plans(-24, -40);
        var mask = RouteBiomeMask.compile(new RouteBiomeMask.MaskKey(UUID.randomUUID(), "minecraft:overworld",
                PlanningFixtures.HASH, 1, -2, -3), plans, 0, -32, -48);
        chunk.setBlockState(new BlockPos(-22, 64, -38), Blocks.STONE.defaultBlockState(), false);
        Heightmap.primeHeightmaps(chunk, EnumSet.of(Heightmap.Types.WORLD_SURFACE));
        assertTrue(GreatWallBiomeWriter.paint(chunk, sampler, mask, identity));
        chunk.setBlockState(new BlockPos(-22, 200, -38), Blocks.STONE.defaultBlockState(), false);
        Heightmap.primeHeightmaps(chunk, EnumSet.of(Heightmap.Types.WORLD_SURFACE));
        assertEquals(200, GreatWallBiomeWriter.surfaceHeight(chunk, -22, -38));
        assertTrue(GreatWallBiomeWriter.intersectsPaintedBiome(chunk, -22, -38, 64, 65, identity));
        assertFalse(GreatWallBiomeWriter.intersectsPaintedBiome(chunk, -22, -38, 200, 201, identity),
                "高度图变化不能凭空制造尚未涂写的高空保护");
    }

    private static ProtoChunk chunk() {
        return chunk(new ChunkPos(-2, -3));
    }

    private static ProtoChunk chunk(ChunkPos pos) {
        var chunk = new ProtoChunk(pos, UpgradeData.EMPTY,
                LevelHeightAccessor.create(-64, 384), biomes, null);
        chunk.setPersistedStatus(ChunkStatus.FEATURES);
        return chunk;
    }

    private static PlanWindow plans(int x, int z) {
        var geometry = PlanningFixtures.geometry(PlanningFixtures.recipe(0, "minecraft:overworld"), 0, Optional.empty());
        var stations = new StationTable(List.of(
                new Station(0, new Point2q(x * 256L, z * 256L), 84, 0),
                new Station(4 * 256, new Point2q((x + 4) * 256L, z * 256L), 84, 0)), List.of(), PlanningFixtures.HASH);
        return new PlanWindow(List.of(new SegmentPlan(geometry,
                new PrefixSummary(0, 0, Optional.empty(), PlanningFixtures.HASH),
                stations, List.of(), PlanningFixtures.HASH)));
    }
}
