package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;
import local.plaincraft.greatwall.generation.CorridorStructureScan.Candidate;
import local.plaincraft.greatwall.generation.CorridorStructureScan.Corridor;
import local.plaincraft.greatwall.generation.CorridorStructureScan.OwnedBox;
import local.plaincraft.greatwall.planning.StartupWallRange;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.BuiltinStructureSets;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.structures.DesertPyramidStructure;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class StructureCandidateCacheTest {
    private static final long SEED = 20261220L;
    private static NoiseBasedChunkGenerator generator;
    private static ChunkGeneratorStructureState state;
    private static Holder<StructureSet> pyramids;

    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries = VanillaRegistries.createLookup();
        var settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        var biomes = MultiNoiseBiomeSource.createFromPreset(registries
                .lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
                .getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD));
        generator = new NoiseBasedChunkGenerator(biomes, settings);
        var random = RandomState.create(settings.value(), registries.lookupOrThrow(Registries.NOISE), SEED);
        // 保留沙漠神殿原版放置和地面判定，放宽测试群系，让同一窗口同时有落地与空起点。
        var placement = registries.lookupOrThrow(Registries.STRUCTURE_SET)
                .getOrThrow(BuiltinStructureSets.DESERT_PYRAMIDS).value().placement();
        var pyramid = new DesertPyramidStructure(new Structure.StructureSettings(
                HolderSet.direct(List.copyOf(biomes.possibleBiomes()))));
        pyramids = Holder.direct(new StructureSet(Holder.direct(pyramid), placement));
        state = ChunkGeneratorStructureState.createForFlat(random, SEED, biomes, Stream.of(pyramids));
    }

    @Test void adjacentRemoteWindowsAssembleEachStartOnceIncludingEmptyResults() {
        var windows = List.of(remote(4), remote(5), remote(6));
        var unique = new HashSet<Candidate>();
        int baseline = 0;
        int generated = 0;
        var empty = new AtomicInteger();
        // 有限墙的扫描器按窗口独立拼装，可与无限墙的复用结果逐盒对拍。
        try (var finite = new CorridorStructureScanner(new StartupWallRange(4, 4, 4, 8192));
             var infinite = new CorridorStructureScanner(new StartupWallRange(4, 4, 0, 8192))) {
            for (var window : windows) {
                unique.addAll(window);
                var expected = finite.assemble(state, window, this::assemble, null);
                var actual = infinite.assemble(state, window, start -> {
                    var result = assemble(start);
                    if (result.isEmpty()) empty.incrementAndGet();
                    return result;
                }, null);
                assertEquals(expected.boxes(), actual.boxes());
                assertEquals(window.size(), expected.resolved());
                baseline += expected.resolved();
                generated += actual.resolved();
            }
        }
        assertTrue(generated < baseline);
        assertEquals(unique.size(), generated);
        assertTrue(empty.get() > 0 && empty.get() < generated);
        System.out.printf("长城相邻三段原版拼装次数 %d → %d，唯一空起点 %d%n", baseline, generated, empty.get());
    }

    private static List<Candidate> remote(int segment) {
        int start = (segment - 1) * 2048 - 192;
        int end = (segment + 2) * 2048 + 192;
        var corridor = new Corridor(start, 0, end, 0, 576);
        return CorridorStructureScan.predictCandidates(state, (start - 576) >> 4, -36,
                (end + 576) >> 4, 36, corridor, null, 2);
    }

    private List<OwnedBox> assemble(Candidate candidate) {
        var structure = candidate.structureSet().value().structures().getFirst().structure().value();
        // 单部件神殿使用原版噪声列，拼装不需要结构模板或服务端区块。
        var start = structure.generate(RegistryAccess.EMPTY, generator, generator.getBiomeSource(),
                state.randomState(), null, SEED, candidate.startChunk(), 0, LevelHeightAccessor.create(-64, 384),
                structure.biomes()::contains);
        if (!start.isValid()) return List.of();
        return start.getPieces().stream().map(piece -> new OwnedBox("test:pyramid",
                candidate.startChunk().toLong(), piece.getBoundingBox())).toList();
    }

    @Test void aDuplicateBoxStillBelongsToTheSecondCandidateInADifferentWindow() {
        var starts = java.util.stream.IntStream.range(0, 100)
                .mapToObj(i -> new Candidate(new ChunkPos(i, -2), pyramids)).toList();
        var progress = new AtomicInteger();
        try (var scanner = new CorridorStructureScanner()) {
            var together = scanner.assemble(state, starts, start -> List.of(
                    new OwnedBox("test:duplicate", start.startChunk().toLong(), new BoundingBox(1, 2, 3, 4, 5, 6))),
                    done -> progress.accumulateAndGet(done, Math::max));
            assertEquals(starts.size(), progress.get());
            assertEquals(1, together.boxes().size());
            assertEquals(starts.getFirst().startChunk().toLong(), together.boxes().getFirst().startChunkKey());
            var one = scanner.assemble(state, List.of(starts.getLast()), ignored -> fail("重复结构盒的起点被漏存"), null);
            assertEquals(0, one.resolved());
            assertEquals(starts.getLast().startChunk().toLong(), one.boxes().getFirst().startChunkKey());
            assertEquals(together.boxes().getFirst().box(), one.boxes().getFirst().box());
        }
    }

    @Test void emptyResultsAreScopedByStateAndStructureSetAndEvictedByWeight() {
        var cache = new StructureCandidateCache(2);
        var original = new Candidate(new ChunkPos(0, 0), pyramids);
        var anotherSet = new Candidate(original.startChunk(), Holder.direct(new StructureSet(List.of(),
                pyramids.value().placement())));
        var anotherState = ChunkGeneratorStructureState.createForFlat(state.randomState(), SEED,
                generator.getBiomeSource(), Stream.of(pyramids));
        var loads = new AtomicInteger();
        Function<Candidate, List<OwnedBox>> generate = candidate -> {
            loads.incrementAndGet();
            return List.of();
        };
        cache.resolve(state, original, generate);
        cache.resolve(state, original, generate);
        assertEquals(1, loads.get());
        cache.resolve(state, anotherSet, generate);
        cache.resolve(anotherState, original, generate);
        assertEquals(3, loads.get());
        cache.resolve(state, original, generate);
        assertEquals(4, loads.get());
    }

    @Test void failureAndInterruptedGenerationAllowRetryButRetiredScansRejectLateResults() {
        var cache = new StructureCandidateCache(4);
        var start = new Candidate(new ChunkPos(-2, 3), pyramids);
        assertThrows(IllegalStateException.class, () -> cache.resolve(state, start, ignored -> {
            throw new IllegalStateException("模板加载失败");
        }));
        try {
            assertThrows(CancellationException.class, () -> cache.resolve(state, start, ignored -> {
                Thread.currentThread().interrupt();
                return List.of();
            }));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertThrows(CancellationException.class, () -> cache.resolve(state, start, ignored -> {
            cache.close();
            return List.of();
        }));
        assertThrows(CancellationException.class, () -> cache.resolve(state, start, ignored -> List.of()));
    }

    @Test void concurrentWindowsAssembleTheSameCandidateOnlyOnce() throws Exception {
        var start = new Candidate(new ChunkPos(3, 4), pyramids);
        var first = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2); var cache = new StructureCandidateCache(4)) {
            var owner = pool.submit(() -> cache.resolve(state, start, ignored -> {
                first.countDown();
                try {
                    assertTrue(second.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
                return List.of();
            }));
            assertTrue(first.await(5, TimeUnit.SECONDS));
            var other = pool.submit(() -> {
                second.countDown();
                return cache.resolve(state, start, ignored -> fail("重叠窗口重复拼装"));
            });
            assertTrue(owner.get(5, TimeUnit.SECONDS).isEmpty());
            assertTrue(other.get(5, TimeUnit.SECONDS).isEmpty());
        }
    }
}
