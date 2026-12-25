package local.plaincraft.greatwall.compat.biome;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Lifecycle;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import local.plaincraft.greatwall.compat.road.WallRoadGuard;
import local.plaincraft.greatwall.generation.CorridorIndex;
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
        biomes.freeze();
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        sampler = RandomState.create(settings.value(), lookup.lookupOrThrow(Registries.NOISE), 20261225L).sampler();
    }

    @AfterEach void reset() { WallRoadGuard.clear(); }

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
        var chunk = new ProtoChunk(new ChunkPos(-2, -3), UpgradeData.EMPTY,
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
