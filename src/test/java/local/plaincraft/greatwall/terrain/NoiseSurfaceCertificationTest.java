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
            int mismatches = 0, legacyMismatches = 0;
            try {
                for (int ix = 0; ix < 16; ix++) for (int iz = 0; iz < 16; iz++) {
                    int x = (ix - 8) * 497 + 13, z = (iz - 8) * 509 + 29;
                    int expected = generator.getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, limits, random);
                    if (expected != sampler.column(x, z).surface()) mismatches++;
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
            } finally { sampler.close(); legacy.close(); }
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
        } finally { sampler.close(); }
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
