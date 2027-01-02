package local.plaincraft.greatwall.terrain;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 使用真实原版注册表和 NoiseChunk，逐列对照宿主共享状态与各通道独立构造。 */
class HostNoiseStateReuseTest {
    private static final String FINGERPRINT = "6".repeat(64);
    private static final long SEED = 20261224L;
    private static HolderLookup.Provider registries;
    private static NoiseGeneratorSettings settings;
    private static MultiNoiseBiomeSource biomes;

    @BeforeAll static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        registries = VanillaRegistries.createLookup();
        settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        biomes = MultiNoiseBiomeSource.createFromPreset(registries
                .lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
                .getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD));
    }

    private static RandomState state() {
        return RandomState.create(settings, registries.lookupOrThrow(Registries.NOISE), SEED);
    }

    private static CpuTerrainOracle.FrozenInput frozen(RandomState host) {
        var noise = settings.noiseSettings();
        return new CpuTerrainOracle.FrozenInput(settings, registries.lookupOrThrow(Registries.NOISE),
                NoiseSurfaceSampler.fluidPicker(settings), biomes,
                new DimensionBounds(noise.minY(), noise.minY() + noise.height(), 30_000_000),
                SEED, FINGERPRINT, host);
    }

    @Test void frozenBlockClassificationPreservesLegacyTokensAndSortedMapDigest() {
        var blocks = new BlockCatalog(RegistryAccess.EMPTY);
        var legacy = new TreeMap<String, BlockCatalog.Flags>();
        for (var block : BuiltInRegistries.BLOCK) {
            for (var state : block.getStateDefinition().getPossibleStates()) {
                var spec = BlockCatalog.specification(state);
                var prefix = spec.id() + new TreeMap<>(spec.properties()) + ":fluid="
                        + BuiltInRegistries.FLUID.getKey(state.getFluidState().getType()) + ":be=";
                for (boolean entity : List.of(false, true)) {
                    String token = prefix + entity;
                    assertEquals(token, BlockCatalog.token(state, entity));
                    legacy.put(token, blocks.flags(token));
                }
            }
        }
        assertEquals(DeterministicHash.sha256(legacy.toString().getBytes(StandardCharsets.UTF_8)), blocks.hash());
    }

    @Test void rootAndRouteShareTheSameThreeFrozenSupportLayers() throws Exception {
        var blocks = new BlockCatalog(RegistryAccess.EMPTY);
        var input = frozen(state());
        var withBlocks = new CpuTerrainOracle.FrozenInput(input.settings(), input.noises(), input.fluidPicker(),
                input.biomeSource(), input.bounds(), input.seed(), input.fingerprint(), input.hostRandomState(), blocks);
        try (var lane = new OracleLane(UUID.randomUUID(), 0, FINGERPRINT, withBlocks::createOracle)) {
            lane.submit(oracle -> {
                var cpu = (CpuTerrainOracle) oracle;
                ColumnSample prior = null;
                for (int index = 0; index < 2; index++) {
                    var cursor = cpu.beginRoute(-513, -97);
                    cpu.advance(cursor, 64);
                    var states = cpu.foundationEvidence(cursor);
                    assertEquals(3, states.size());
                    boolean expected = states.stream().allMatch(spec ->
                            blocks.flags(BlockCatalog.token(BlockCatalog.resolveState(spec), false)).support());
                    assertEquals(expected, cpu.hasContinuousFoundation(cursor));
                    var sample = cpu.finish(cursor);
                    assertEquals(expected, sample.hasContinuousFoundation());
                    if (prior != null) {
                        assertEquals(prior, sample);
                        assertSame(prior.foundationSupport().getFirst(), sample.foundationSupport().getFirst());
                    }
                    prior = sample;
                }
                return null;
            }).get(30, TimeUnit.SECONDS);
        }
    }

    @Test void productionLanesBakeTheSameRouteColumnOnceAndCloseTheirSession() throws Exception {
        var factory = frozen(state()).sharedFactory();
        var lanes = new ArrayList<OracleLane>();
        try {
            var results = new ArrayList<java.util.concurrent.CompletableFuture<ColumnSample>>();
            for (int n = 0; n < 4; n++) {
                var lane = new OracleLane(UUID.randomUUID(), n, FINGERPRINT, factory);
                lanes.add(lane);
                results.add(lane.submit(oracle -> {
                    var cursor = oracle.beginRoute(-513, -97);
                    while (!cursor.done()) oracle.advance(cursor, 4096);
                    return oracle.finish(cursor);
                }));
            }
            var expected = results.getFirst().get(30, TimeUnit.SECONDS);
            for (var result : results) assertEquals(expected, result.get(30, TimeUnit.SECONDS));
            assertEquals(1, lanes.stream().mapToLong(
                    lane -> lane.diagnostics().getOrDefault("route-column-misses", 0L)).sum());
            assertEquals(0, lanes.stream().mapToLong(
                    lane -> lane.diagnostics().getOrDefault("chunk-cache-misses", 0L)).sum());
        } finally {
            for (var lane : lanes) { lane.close(); lane.drain().get(10, TimeUnit.SECONDS); }
            factory.close();
        }
        assertThrows(IllegalStateException.class, factory::get);
    }

    @Test
    void productionFactoryReusesTheHostAcrossLanesAndMatchesIndependentReferenceColumns() throws Exception {
        var host = state();
        var frozen = frozen(host);
        var independent = frozen(null);
        var lanes = new ArrayList<OracleLane>();
        try (var factory = frozen.sharedFactory()) {
            var results = new ArrayList<java.util.concurrent.CompletableFuture<List<ColumnSample>>>();
            var expected = new ArrayList<java.util.concurrent.CompletableFuture<List<ColumnSample>>>();
            for (int index = 0; index < 4; index++) {
                final int laneIndex = index;
                var shared = new OracleLane(UUID.randomUUID(), index, FINGERPRINT, factory);
                var separate = new OracleLane(UUID.randomUUID(), index, FINGERPRINT, independent::createOracle);
                lanes.add(shared); lanes.add(separate);
                results.add(shared.submit(oracle -> {
                    assertEquals(0, ((CpuTerrainOracle) oracle).timings().randomStateNanos());
                    assertEquals(1L, ((CpuTerrainOracle) oracle).costModel().get("host-random-state"));
                    return columns(oracle, laneIndex);
                }));
                expected.add(separate.submit(oracle -> columns(oracle, laneIndex)));
            }
            for (int index = 0; index < 4; index++)
                assertEquals(expected.get(index).get(30, TimeUnit.SECONDS),
                        results.get(index).get(30, TimeUnit.SECONDS));
            long hits = lanes.stream().mapToLong(lane -> lane.diagnostics().get("aquifer-surface-hits")).sum();
            long misses = lanes.stream().mapToLong(lane -> lane.diagnostics().get("aquifer-surface-misses")).sum();
            assertTrue(hits > 0 && misses > 0, "会话工厂创建的通道应实际复用含水层格点");
        } finally {
            for (var lane : lanes) { lane.close(); lane.drain().get(10, TimeUnit.SECONDS); }
        }
        // 关闭会话只释放自己的结果缓存，不能破坏世界仍在使用的噪声状态。
        assertTrue(Double.isFinite(host.router().finalDensity().compute(
                new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(0, 64, 0))));
    }

    private static List<ColumnSample> columns(NaturalTerrainOracle oracle, int lane) {
        var output = new ArrayList<ColumnSample>();
        for (int n = 0; n < 12; n++) {
            int x = lane * 256 - 513 + n * 5, z = n * 17 - 97;
            for (var kind : List.of(SampleKind.COARSE, SampleKind.REFERENCE)) {
                var cursor = oracle.begin(x, z, kind);
                while (!cursor.done()) oracle.advance(cursor, 4096);
                output.add(oracle.finish(cursor));
            }
            var route = oracle.beginRoute(x + 1, z - 1);
            while (!route.done()) oracle.advance(route, 4096);
            var actual = oracle.finish(route);
            var dense = oracle.begin(x + 1, z - 1, SampleKind.REFERENCE);
            while (!dense.done()) oracle.advance(dense, 4096);
            assertEquals(oracle.finish(dense), actual,
                    "生产工厂的逐列选线仍须交付相同群系、水面、地面和承重证据");
            output.add(actual);
        }
        return output;
    }

    @Test
    void concurrentNoiseChunksShareOnlyTheHostAndKeepSurfaceFluidAndSupportIdentical() throws Exception {
        var host = state();
        try (var workers = Executors.newFixedThreadPool(4)) {
            var tasks = new ArrayList<Callable<Void>>();
            for (int lane = 0; lane < 4; lane++) {
                final int offset = lane * 300 - 600;
                tasks.add(() -> {
                    var shared = new NoiseSurfaceSampler(host, settings.noiseSettings(), settings,
                            NoiseSurfaceSampler.fluidPicker(settings));
                    var separate = new NoiseSurfaceSampler(state(), settings.noiseSettings(), settings,
                            NoiseSurfaceSampler.fluidPicker(settings));
                    try {
                        for (int n = 0; n < 8; n++) {
                            var actual = shared.column(offset + n * 9, -127 + n * 19);
                            var expected = separate.column(offset + n * 9, -127 + n * 19);
                            assertEquals(expected.surface(), actual.surface());
                            assertEquals(expected.solid(), actual.solid());
                            assertArrayEquals(expected.support(), actual.support());
                        }
                    } finally { shared.close(); separate.close(); }
                    return null;
                });
            }
            for (var result : workers.invokeAll(tasks)) result.get();
        }
    }
}
