package local.plaincraft.greatwall.terrain;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 天然顶部与原版入口逐列对照，悬空地层不能由较低地面冒充完整证据。 */
class NoiseSurfaceCertificationTest {
    private static HolderLookup.Provider registries;
    private static MultiNoiseBiomeSource biomes;

    @BeforeAll static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        registries = VanillaRegistries.createLookup();
        biomes = MultiNoiseBiomeSource.createFromPreset(registries
                .lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
                .getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD));
    }

    @Test void unchangedVanillaOverworldAndAmplifiedGridsHaveTheSameHighestSurface() throws Exception {
        var shortSweep = NoiseSurfaceSampler.class.getDeclaredMethod("sweepCell", int.class, int.class, int.class);
        shortSweep.setAccessible(true);
        for (var key : java.util.List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED)) {
            var holder = registries.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key);
            var settings = holder.value();
            var random = RandomState.create(settings, registries.lookupOrThrow(Registries.NOISE), 20261224L);
            var generator = new NoiseBasedChunkGenerator(biomes, holder);
            var limits = LevelHeightAccessor.create(settings.noiseSettings().minY(), settings.noiseSettings().height());
            var sampler = new NoiseSurfaceSampler(random, settings.noiseSettings(), settings,
                    NoiseSurfaceSampler.fluidPicker(settings));
            var legacy = new NoiseSurfaceSampler(random, settings.noiseSettings(), settings,
                    NoiseSurfaceSampler.fluidPicker(settings));
            var sparse = new NoiseSurfaceSampler(random, settings.noiseSettings(), settings,
                    NoiseSurfaceSampler.fluidPicker(settings));
            int mismatches = 0, legacyMismatches = 0;
            try {
                for (int ix = 0; ix < 16; ix++) for (int iz = 0; iz < 16; iz++) {
                    int x = (ix - 8) * 497 + 13, z = (iz - 8) * 509 + 29;
                    int expected = generator.getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, limits, random);
                    var denseColumn = sampler.column(x, z);
                    if (expected != denseColumn.surface()) mismatches++;
                    var sparseColumn = sparse.routeColumn(x, z);
                    assertEquals(denseColumn.surface(), sparseColumn.surface());
                    assertEquals(denseColumn.solid(), sparseColumn.solid());
                    assertArrayEquals(denseColumn.support(), sparseColumn.support(),
                            "逐列选线的水下地面与四层承重状态必须保持一致");
                    int width = settings.noiseSettings().getCellWidth();
                    var shortResult = (NoiseSurfaceSampler.Heights) shortSweep.invoke(legacy,
                            Math.floorDiv(x, width), Math.floorDiv(z, width), 32);
                    // 复用旧完整性分支，只有起始行在实体内等旧回退条件才补一次全高扫描。
                    if (!shortResult.complete()) shortResult = (NoiseSurfaceSampler.Heights) shortSweep.invoke(
                            legacy, Math.floorDiv(x, width), Math.floorDiv(z, width), settings.noiseSettings().height());
                    int index = Math.floorMod(x, width) + Math.floorMod(z, width) * width;
                    if (expected != shortResult.worldSurface()[index]) legacyMismatches++;
                }
                assertEquals(0, mismatches, key.location().toString());
                assertEquals(key.equals(NoiseGeneratorSettings.AMPLIFIED) ? 6 : 0, legacyMismatches);
                System.out.printf("SURFACE_WORK settings=%s columns=256 legacyMismatches=%d certifiedMismatches=%d "
                                + "legacyStates=%d certifiedStates=%d legacyCells=%d certifiedCells=%d%n",
                        key.location(), legacyMismatches, mismatches, legacy.scannedStates(), sampler.scannedStates(),
                        legacy.scannedCells(), sampler.scannedCells());
                System.out.printf("SPARSE_SURFACE_WORK settings=%s columns=256 denseStates=%d sparseStates=%d%n",
                        key.location(), sampler.scannedStates(), sparse.scannedStates());
            } finally { sampler.close(); legacy.close(); sparse.close(); }
        }
    }

    @Test void anAirGapAboveTheEstimatedSurfaceStillKeepsTheNaturalShelfAndItsActualSupport() {
        var original = registries.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var base = DensityFunctions.yClampedGradient(64, 65, 1, -1);
        var shelf = DensityFunctions.min(DensityFunctions.yClampedGradient(128, 129, -1, 1),
                DensityFunctions.yClampedGradient(140, 141, 1, -1));
        var source = original.noiseRouter();
        var router = new NoiseRouter(source.barrierNoise(), source.fluidLevelFloodednessNoise(),
                source.fluidLevelSpreadNoise(), source.lavaNoise(), source.temperature(), source.vegetation(),
                source.continents(), source.erosion(), source.depth(), source.ridges(), base,
                DensityFunctions.max(base, shelf), source.veinToggle(), source.veinRidged(), source.veinGap());
        var settings = new NoiseGeneratorSettings(original.noiseSettings(), original.defaultBlock(),
                original.defaultFluid(), router, original.surfaceRule(), original.spawnTarget(), original.seaLevel(),
                original.disableMobGeneration(), false, false, original.useLegacyRandomSource());
        var random = RandomState.create(settings, registries.lookupOrThrow(Registries.NOISE), 20261224L);
        var generator = new NoiseBasedChunkGenerator(biomes, Holder.direct(settings));
        var limits = LevelHeightAccessor.create(settings.noiseSettings().minY(), settings.noiseSettings().height());
        var sampler = new NoiseSurfaceSampler(random, settings.noiseSettings(), settings,
                NoiseSurfaceSampler.fluidPicker(settings));
        try {
            assertEquals(141, generator.getBaseHeight(0, 0, Heightmap.Types.WORLD_SURFACE_WG, limits, random));
            var actual = sampler.column(0, 0);
            assertEquals(141, actual.surface());
            assertEquals(141, actual.solid());
            assertNotNull(actual.support());
            for (var state : actual.support()) assertFalse(state.isAir());
            var sparse = new NoiseSurfaceSampler(random, settings.noiseSettings(), settings,
                    NoiseSurfaceSampler.fluidPicker(settings));
            try {
                var sparseColumn = sparse.routeColumn(0, 0);
                assertEquals(actual.surface(), sparseColumn.surface(), "逐列扫描仍须保留高处悬浮地层");
                assertArrayEquals(actual.support(), sparseColumn.support());
            } finally { sparse.close(); }
        } finally { sampler.close(); }
    }

    @Test void sparseColumnsShareCompletedResultsAcrossLanesAndKeepDenseSamplingAvailable() {
        var settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var random = RandomState.create(settings, registries.lookupOrThrow(Registries.NOISE), 20261225L);
        try (var cells = new SessionCellCache<NoiseSurfaceSampler.Heights>(2);
                var columns = new SessionCellCache<NoiseSurfaceSampler.Column>(2)) {
            var first = new NoiseSurfaceSampler(random, settings.noiseSettings(), settings,
                    NoiseSurfaceSampler.fluidPicker(settings), cells, columns);
            var second = new NoiseSurfaceSampler(random, settings.noiseSettings(), settings,
                    NoiseSurfaceSampler.fluidPicker(settings), cells, columns);
            try {
                var actual = first.routeColumn(-1, -3);
                assertSame(actual, second.routeColumn(-1, -3), "跨通道复用完整列，坐标不能按单元混淆");
                assertEquals(0, second.scannedStates());
                var dense = second.column(-1, -3);
                assertEquals(actual.surface(), dense.surface());
                assertEquals(actual.solid(), dense.solid());
                assertArrayEquals(actual.support(), dense.support());
                long scanned = first.scannedStates();
                first.routeColumn(-2, -4);
                assertEquals(scanned, first.scannedStates(), "已完成整单元可直接交付邻列");
                first.routeColumn(100, 100);
                first.routeColumn(200, 200);
                assertNotNull(first.routeColumn(-1, -3), "容量只淘汰缓存，不能阻断后续选线");
            } finally { first.close(); second.close(); }
        }
    }

    @Test void denseSamplingReusesEveryPreviouslyCertifiedRouteColumn() {
        var settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var random = RandomState.create(settings, registries.lookupOrThrow(Registries.NOISE), 20261225L);
        var sampler = new NoiseSurfaceSampler(random, settings.noiseSettings(), settings,
                NoiseSurfaceSampler.fluidPicker(settings));
        try {
            int width = settings.noiseSettings().getCellWidth();
            for (int z = -width; z < 0; z++) for (int x = -width; x < 0; x++)
                assertNotNull(sampler.routeColumn(x, z).support());
            long states = sampler.scannedStates(), cells = sampler.scannedCells();
            assertNotNull(sampler.column(-1, -1).support());
            assertEquals(states, sampler.scannedStates(), "精采不得再计算已认证的四层支撑及其上方空气");
            assertEquals(cells, sampler.scannedCells());
        } finally { sampler.close(); }
    }

    @Test void sparseAndDenseSweepsCanReuseAquiferProbesWithoutSharingFinishedColumns() {
        var settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var random = RandomState.create(settings, registries.lookupOrThrow(Registries.NOISE), -286747615445546L);
        var noise = settings.noiseSettings();
        var fluids = NoiseSurfaceSampler.fluidPicker(settings);
        try (var levels = new SessionCellCache<Integer>(4096)) {
            var original = new NoiseSurfaceSampler(random, noise, settings, fluids);
            var sparse = new NoiseSurfaceSampler(random, noise, settings, fluids, null, null, levels);
            var dense = new NoiseSurfaceSampler(random, noise, settings, fluids, null, null, levels);
            int wet = 0, dry = 0;
            try {
                // 两片相隔数千格的陆地与水域，覆盖负 X、负 Z 和四格网边界。
                for (int i = 0; i < 32; i++) {
                    int x = (i < 16 ? -2851 : 3300) + i % 4 * 4;
                    int z = (i < 16 ? 625 : -4200) + i % 16 / 4 * 4;
                    var expected = original.column(x, z);
                    if (expected.surface() > expected.solid()) wet++;
                    else dry++;
                    for (var actual : java.util.List.of(sparse.routeColumn(x, z), dense.column(x, z))) {
                        assertEquals(expected.surface(), actual.surface());
                        assertEquals(expected.solid(), actual.solid());
                        assertArrayEquals(expected.support(), actual.support());
                    }
                }
                assertTrue(wet > 0 && dry > 0);
                assertEquals(original.scannedStates(), dense.scannedStates());
                assertEquals(32, sparse.routeMisses());
                assertEquals(32, dense.cacheMisses());
                assertTrue(sparse.aquiferSurfaceMisses() > 0);
                assertTrue(sparse.aquiferSurfaceHits() > 0);
                assertTrue(dense.aquiferSurfaceHits() > 0);
                assertEquals(levels.size(), sparse.aquiferSurfaceMisses() + dense.aquiferSurfaceMisses(),
                        "同一格点由第一个单元求值，后续单元直接读取");
            } finally { original.close(); sparse.close(); dense.close(); }
        }
    }

    @Test void everyAcceptedCellWidthUsesTheActualColumnOffsetAcrossNegativeCoordinates() {
        var original = registries.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var random = RandomState.create(original, registries.lookupOrThrow(Registries.NOISE), 20261225L);
        for (int horizontal = 1; horizontal <= 4; horizontal++) {
            var noise = NoiseSettings.create(-64, 384, horizontal, 2);
            int width = noise.getCellWidth();
            int[] heights = new int[width * width];
            for (int n = 0; n < heights.length; n++) heights[n] = 64 + n;
            try (var completed = new SessionCellCache<NoiseSurfaceSampler.Heights>(1)) {
                completed.get((long) -2 << 32 | 0xffffffffL, () -> new NoiseSurfaceSampler.Heights(
                        heights, heights.clone(), new net.minecraft.world.level.block.state.BlockState[heights.length][],
                        true));
                var sampler = new NoiseSurfaceSampler(random, noise, original,
                        NoiseSurfaceSampler.fluidPicker(original), completed);
                try {
                    for (int z = 0; z < width; z++) for (int x = 0; x < width; x++) {
                        int worldX = -2 * width + x, worldZ = -width + z;
                        int expected = 64 + x + z * width;
                        assertEquals(expected, sampler.worldSurface(worldX, worldZ), "噪声单元宽度=" + width);
                        assertEquals(expected, sampler.solidTop(worldX, worldZ));
                        assertEquals(expected, sampler.column(worldX, worldZ).surface());
                        assertEquals(expected, sampler.routeColumn(worldX, worldZ).surface());
                    }
                    assertEquals(0, sampler.scannedStates(), "完整缓存取列不能重新计算地形");
                } finally { sampler.close(); }
            }
        }
    }

    @Test void certifiedAirScanningCostGrowsWithTheActualWorldHeightAndCacheHitsAddNoWork() {
        var original = registries.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var base = DensityFunctions.yClampedGradient(64, 65, 1, -1);
        var source = original.noiseRouter();
        var router = new NoiseRouter(source.barrierNoise(), source.fluidLevelFloodednessNoise(),
                source.fluidLevelSpreadNoise(), source.lavaNoise(), source.temperature(), source.vegetation(),
                source.continents(), source.erosion(), source.depth(), source.ridges(), base, base,
                source.veinToggle(), source.veinRidged(), source.veinGap());
        for (int height : new int[]{384, 2048}) {
            var noise = NoiseSettings.create(-64, height, 1, 2);
            var settings = new NoiseGeneratorSettings(noise, original.defaultBlock(), original.defaultFluid(), router,
                    original.surfaceRule(), original.spawnTarget(), original.seaLevel(),
                    original.disableMobGeneration(), false, false, original.useLegacyRandomSource());
            var random = RandomState.create(settings, registries.lookupOrThrow(Registries.NOISE), 20261224L);
            var sampler = new NoiseSurfaceSampler(random, noise, settings, NoiseSurfaceSampler.fluidPicker(settings));
            try {
                assertEquals(65, sampler.column(0, 0).solid());
                long expected = (long) noise.getCellWidth() * noise.getCellWidth()
                        * (noise.minY() + noise.height() - 65 + NoiseSurfaceSampler.SUPPORT_STATES);
                assertEquals(expected, sampler.scannedStates(), "从世界上沿到真实第四支撑层的逐格调用数");
                sampler.column(1, 1);
                assertEquals(expected, sampler.scannedStates(), "同一噪声单元命中不能重复扫描");
                assertEquals(1, sampler.cacheMisses());
                assertEquals(1, sampler.cacheHits());
                System.out.printf("TALL_SURFACE_WORK height=%d columns=%d scannedStates=%d scannedCells=%d%n",
                        height, noise.getCellWidth() * noise.getCellWidth(), expected, sampler.scannedCells());
            } finally { sampler.close(); }
        }
    }
}
