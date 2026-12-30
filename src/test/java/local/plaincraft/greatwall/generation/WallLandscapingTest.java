package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Lifecycle;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.data.worldgen.features.TreeFeatures;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 直接调用原版配置树，底层仅提供已交给本次 FEATURES 的区块。 */
class WallLandscapingTest {
    private static MappedRegistry<Biome> biomes;
    private static ConfiguredFeature<?, ?> oak;
    private static final BlockPos ROOT = new BlockPos(15, 64, 8);
    private final Map<BlockPos, BlockState> placed = new HashMap<>();
    private final Map<ChunkPos, ProtoChunk> chunks = new HashMap<>();
    private final StructurePlacementGuard structures = new StructurePlacementGuard();
    private int writeCount, tickCount, failAt;

    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var lookup = VanillaRegistries.createLookup();
        biomes = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        biomes.register(Biomes.PLAINS, lookup.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS).value(),
                RegistrationInfo.BUILT_IN);
        biomes.freeze();
        oak = lookup.lookupOrThrow(Registries.CONFIGURED_FEATURE).getOrThrow(TreeFeatures.OAK).value();
    }

    @Test void mixedPaletteAndMissingOrBrokenSpeciesFallBackToVanilla() {
        var species = Arrays.stream(WallLandscaping.Grove.values()).flatMap(group -> group.species.stream())
                .distinct().toList();
        assertEquals(51, species.size());
        assertEquals(5, species.stream().filter(key -> key.startsWith("minecraft:")).count());
        var tried = new ArrayList<String>();
        assertTrue(WallLandscaping.tryTrees(WallLandscaping.Grove.BANK, 0, key -> {
            tried.add(key);
            if (tried.size() == 1) throw new IllegalArgumentException("模拟模组树配置不可用");
            return key.startsWith("minecraft:");
        }));
        assertEquals(List.of("natures_spirit:willow_tree", "biomesoplenty:willow_tree", "minecraft:oak"), tried);
        assertFalse(WallLandscaping.tryTrees(WallLandscaping.Grove.OUTER, 1, key -> false));
    }

    @Test void trialRejectsDirectWorldAccessAndOutOfRegionOrigins() {
        var tree = buffer();
        assertThrows(UnsupportedOperationException.class, tree::getLevel);
        assertThrows(UnsupportedOperationException.class, tree::getServer);
        assertThrows(UnsupportedOperationException.class, tree::getChunkSource);
        assertThrows(UnsupportedOperationException.class, () -> tree.getChunk(0, 0, ChunkStatus.EMPTY, false));
        assertFalse(tree.place(oak, null, ROOT.east(17)));
        assertFalse(tree.commit(structures, SanctuaryAvoidance.none()));
        assertEquals(0, writeCount);
        assertEquals(0, tickCount);
    }

    @Test void trialSkipsConfiguredFeatureHooksAndKeepsModdedWritesInTheBuffer() {
        var tree = buffer();
        var feature = new Feature<>(NoneFeatureConfiguration.CODEC) {
            @Override public boolean place(FeaturePlaceContext<NoneFeatureConfiguration> context) {
                // 离线测试没有河流 Mixin，检查它注入的入口是否出现在本次调用栈。
                boolean intercepted = StackWalker.getInstance().walk(frames -> frames.anyMatch(frame ->
                        frame.getClassName().equals(ConfiguredFeature.class.getName())
                                && frame.getMethodName().equals("place")));
                assertFalse(intercepted);
                assertSame(tree, context.level());
                assertSame(tree.getRandom(), context.random());
                assertTrue(context.level().setBlock(context.origin(), Blocks.OAK_LOG.defaultBlockState(), 2));
                context.level().scheduleTick(context.origin(), Blocks.OAK_LOG, 1);
                return false;
            }
        };
        assertFalse(tree.place(new ConfiguredFeature<>(feature, NoneFeatureConfiguration.INSTANCE), null, ROOT));
        assertTrue(tree.getBlockState(ROOT).is(Blocks.OAK_LOG));
        assertEquals(0, writeCount);
        assertEquals(0, tickCount);
    }

    @Test void vanillaTreeSeesGrassAsAirAndCommitsAcrossChunkBorder() {
        placed.put(ROOT, Blocks.SHORT_GRASS.defaultBlockState());
        var tree = buffer();
        assertTrue(tree.place(oak, null, ROOT));
        assertEquals(0, writeCount);
        assertEquals(0, tickCount);
        assertTrue(tree.commit(structures, new SanctuaryAvoidance(-8000, 512, 2600)));
        assertTrue(placed.get(ROOT).is(Blocks.OAK_LOG));
        assertTrue(tickCount > 0);
        assertTrue(placed.entrySet().stream().anyMatch(entry -> entry.getKey().getX() >= 16
                && entry.getValue().is(Blocks.OAK_LEAVES)));
        assertFalse(WallLandscaping.sprouts(Blocks.TALL_GRASS.defaultBlockState()));
        assertFalse(WallLandscaping.sprouts(Blocks.WATER.defaultBlockState()));
        assertTrue(WallLandscaping.soil(Blocks.PODZOL.defaultBlockState()));
    }

    @Test void adjacentProtectedPassageAndSanctuaryBlockTheWholeTree() {
        var tree = buffer();
        assertTrue(tree.place(oak, null, ROOT));
        // 树根所在区块不受保护，东邻整块由快照注入，越界树叶仍然阻止整株写入。
        var injected = new SanctuaryAvoidance(List.of(new SanctuaryAvoidance.Circle(24, 8, 1, true)));
        assertFalse(injected.intersects(0, 0, 16, 16));
        assertFalse(tree.commit(structures, injected));
        structures.mark(1, 0, new long[] {0, 0, 1L << 2, 0});
        assertFalse(tree.commit(structures, SanctuaryAvoidance.none()));
        assertEquals(0, writeCount);
        assertEquals(0, tickCount);
    }

    @Test void onlyActualLeavesInsideTheClosedCircleBlockAnOverlappingCanopyBox() {
        var tree = buffer();
        var leaf = ROOT.east().above(4);
        assertTrue(tree.setBlock(ROOT, Blocks.OAK_LOG.defaultBlockState(), 2));
        assertTrue(tree.setBlock(leaf, Blocks.OAK_LEAVES.defaultBlockState(), 2));
        var tangent = new SanctuaryAvoidance(leaf.getX() + 1024, leaf.getZ(), 1024);
        assertFalse(tree.commit(structures, tangent));
        assertEquals(0, writeCount);
        // 包围盒的两格余量仍然相交，但叶片已经离开闭圆一格。
        var outside = new SanctuaryAvoidance(leaf.getX() + 1025, leaf.getZ(), 1024);
        assertTrue(outside.intersects(leaf.getX(), leaf.getZ(), leaf.getX() + 3, leaf.getZ() + 3));
        assertTrue(tree.commit(structures, outside));
        assertEquals(2, writeCount);
    }

    @Test void outOfRegionAndPartialWritesLeaveNoTree() {
        var tree = buffer();
        assertTrue(tree.setBlock(ROOT, Blocks.OAK_LOG.defaultBlockState(), 2));
        assertFalse(tree.setBlock(ROOT.east(17), Blocks.OAK_LEAVES.defaultBlockState(), 2));
        assertFalse(tree.commit(structures, SanctuaryAvoidance.none()));
        assertEquals(0, writeCount);
        tree = buffer();
        assertTrue(tree.place(oak, null, ROOT));
        failAt = 3;
        assertFalse(tree.commit(structures, SanctuaryAvoidance.none()));
        assertTrue(writeCount > failAt);
        assertEquals(0, tickCount);
        assertTrue(placed.entrySet().stream().allMatch(entry -> entry.getValue() == original(entry.getKey())));
    }

    private static BlockState original(BlockPos pos) {
        return (pos.getY() < 64 ? Blocks.GRASS_BLOCK : Blocks.AIR).defaultBlockState();
    }

    private ProtoChunk chunk(int x, int z) {
        return chunks.computeIfAbsent(new ChunkPos(x, z), pos -> new ProtoChunk(pos, UpgradeData.EMPTY,
                LevelHeightAccessor.create(-64, 384), biomes, null));
    }

    private TreePlacementBuffer buffer() {
        var world = (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                new Class<?>[] {WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getBlockState" -> placed.getOrDefault(args[0], original((BlockPos) args[0]));
                    case "ensureCanWrite" -> true;
                    case "isOutsideBuildHeight" -> false;
                    case "getHeight" -> 384;
                    case "getMinBuildHeight" -> -64;
                    case "getChunk" -> chunk((int) args[0], (int) args[1]);
                    case "scheduleTick" -> {
                        tickCount++;
                        yield null;
                    }
                    case "setBlock" -> {
                        if (++writeCount == failAt) yield false;
                        placed.put(((BlockPos) args[0]).immutable(), (BlockState) args[1]);
                        yield true;
                    }
                    default -> throw new AssertionError(method.toString());
                });
        return new TreePlacementBuffer(world, chunk(0, 0), RandomSource.create(33));
    }
}
