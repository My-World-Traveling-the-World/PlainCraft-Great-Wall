package local.plaincraft.greatwall.generation;

import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.compat.biome.RouteBiomeMask;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import local.plaincraft.greatwall.model.WallTypes.Bounds;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

/** 与墙体同一次装饰。根部使用本块真实群系，树冠按完整写入位置避开已发布的墙、楼和通道。 */
final class WallLandscaping {
    private static final AtomicBoolean REPORTED = new AtomicBoolean();
    private static final ResourceLocation GRASS_SPROUTS = ResourceLocation.parse("regions_unexplored:grass_sprouts");
    private static final List<String> FLOWERS = List.of(
            "minecraft:poppy", "minecraft:cornflower", "minecraft:oxeye_daisy", "minecraft:azure_bluet",
            "minecraft:dandelion", "minecraft:allium", "minecraft:white_tulip", "minecraft:blue_orchid",
            "natures_spirit:purple_wildflower", "natures_spirit:yellow_wildflower", "natures_spirit:tiger_lily",
            "regions_unexplored:day_lily", "regions_unexplored:orange_coneflower",
            "biomeswevegone:alpine_bellflower", "biomeswevegone:kovan_flower",
            "mysticsbiomes:wildflower", "biomesoplenty:wildflower");

    /** 与圣域共用已核过资源的树种，按开阔程度和水岸分配。可选模组由运行期注册表解析。 */
    enum Grove {
        MEADOW(List.of("minecraft:oak", "minecraft:birch", "minecraft:fancy_oak", "minecraft:cherry",
                "biomesoplenty:origin_tree", "biomesoplenty:rainbow_birch_tree", "biomesoplenty:jacaranda_tree",
                "biomesoplenty:orange_maple_tree", "biomesoplenty:yellow_maple_tree",
                "biomeswevegone:aspen_tree3", "biomeswevegone:silver_maple_tree3", "biomeswevegone:orchard_tree2",
                "biomeswevegone:white_sakura_tree3", "biomeswevegone:jacaranda_tree2",
                "regions_unexplored:tree/big_flowering_oak", "regions_unexplored:tree/big_maple",
                "regions_unexplored:tree/silver_birch_tall", "regions_unexplored:tree/wisteria_large_lavender",
                "natures_spirit:blue_wisteria_tree", "natures_spirit:yellow_aspen_tree", "mysticsbiomes:pink_cherry_tree",
                "mysticsbiomes:lavender_tree", "mysticsbiomes:maple_tree", "mysticsbiomes:yellow_maple_tree",
                "mysticsbiomes:white_cherry_tree")),
        OUTER(List.of("minecraft:dark_oak", "minecraft:cherry", "minecraft:fancy_oak",
                "biomesoplenty:big_origin_tree", "biomesoplenty:big_rainbow_birch_tree", "biomesoplenty:big_jacaranda_tree",
                "biomesoplenty:big_red_maple_tree", "biomesoplenty:big_yellow_maple_tree",
                "biomeswevegone:rainbow_eucalyptus_tree1", "biomeswevegone:rainbow_eucalyptus_large_tree1",
                "biomeswevegone:large_oak_tree2", "biomeswevegone:spirit_tree2", "biomeswevegone:white_sakura_tree6",
                "biomeswevegone:ironwood_tree3", "biomeswevegone:skyris_tree3",
                "regions_unexplored:tree/big_magnolia", "regions_unexplored:tree/wisteria_large_sky",
                "regions_unexplored:tree/eucalyptus")),
        SLOPE(List.of("minecraft:birch", "biomesoplenty:cypress_tree", "biomesoplenty:redwood_tree_medium",
                "biomeswevegone:cypress_tree2", "regions_unexplored:tree/giant_cypress",
                "regions_unexplored:tree/redwood_medium", "natures_spirit:cypress_tree", "natures_spirit:large_redwood_tree")),
        BANK(List.of("natures_spirit:willow_tree", "biomesoplenty:willow_tree", "regions_unexplored:tree/big_willow"));

        final List<String> species;
        Grove(List<String> species) { this.species = species; }
    }

    private WallLandscaping() {}

    static boolean decorate(ServerLevel level, WorldGenLevel world, ChunkKey key, ChunkGenerator generator) {
        try {
            var services = WorldServices.find(level.getServer());
            if (services == null || !services.productionFixture() || services.recipeRejected()) return false;
            var runtime = services.biomeRuntime();
            if (runtime == null || runtime.closed() || !runtime.identityBound()) return false;
            var mask = runtime.find(key).orElse(null);
            if (mask == null) return false;
            var chunk = world.getChunk(key.x(), key.z());
            if (chunk instanceof LevelChunk || chunk instanceof ImposterProtoChunk) return false;
            var ground = new Ground(chunk, mask, runtime.requireIdentity(), services.structures(), world, generator,
                    WholeStructureRemoval.sanctuaries(level));
            return plant(ground, level.getSeed(), key.x(), key.z());
        } catch (RuntimeException failure) {
            report(failure);
            return false;
        }
    }

    private static void report(RuntimeException failure) {
        if (REPORTED.compareAndSet(false, true))
            GreatWallMod.LOGGER.warn("[GreatWall] 可选景观未能放置，跳过本次尝试", failure);
    }

    interface Plot {
        boolean plant(int x, int z, boolean tree, int variation);
    }

    /** 每块独立随机序列。失败和模组缺失只影响当次选点，后续花木坐标仍可复现。 */
    static boolean plant(Plot plot, long seed, int cx, int cz) {
        var random = new SplittableRandom(seed ^ (cx * 341873128712L + cz * 132897987541L));
        int x = cx * 16, z = cz * 16;
        boolean changed = false;
        int trees = random.nextInt(2, 5);
        for (int tree = 0; tree < trees; tree++)
            changed |= plot.plant(x + random.nextInt(3, 13), z + random.nextInt(3, 13), true, random.nextInt());
        int clusters = random.nextInt(1, 4);
        for (int i = 0; i < clusters; i++) {
            int centerX = x + random.nextInt(3, 13), centerZ = z + random.nextInt(3, 13);
            int color = random.nextInt(FLOWERS.size());
            for (int j = 0; j < 5; j++)
                changed |= plot.plant(centerX + random.nextInt(-2, 3), centerZ + random.nextInt(-2, 3), false, color);
        }
        return changed;
    }

    /** 每点最多尝试三种，最后一次留给原版，按点的种子确定候选次序。 */
    static boolean tryTrees(Grove grove, int seed, Predicate<String> place) {
        int start = Math.floorMod(seed, grove.species.size());
        String fallback = (seed & 1) == 0 ? "minecraft:oak" : "minecraft:birch";
        for (int i = 0; i < 3; i++) {
            String species = i == 2 ? fallback : grove.species.get((start + i) % grove.species.size());
            if (i < 2 && species.equals(fallback)) continue;
            try {
                if (place.test(species)) return true;
            } catch (RuntimeException failure) {
                report(failure);
            }
        }
        return false;
    }

    static boolean soil(BlockState state) {
        return state.is(BlockTags.DIRT) || state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.DIRT)
                || state.is(Blocks.PODZOL) || state.is(Blocks.MOSS_BLOCK);
    }

    /** 允许替换可穿过的草芽，保留有流体、实体、双层植物和已有花木的列。 */
    static boolean sprouts(BlockState state) {
        return !state.isAir() && state.getFluidState().isEmpty() && !state.hasBlockEntity()
                && !state.is(BlockTags.FLOWERS) && !(state.getBlock() instanceof DoublePlantBlock)
                && !state.is(BlockTags.SAPLINGS) && (state.is(Blocks.SHORT_GRASS)
                || state.getBlock() instanceof BushBlock && state.canBeReplaced()
                || GRASS_SPROUTS.equals(BuiltInRegistries.BLOCK.getKey(state.getBlock())));
    }

    private record Ground(ChunkAccess chunk, RouteBiomeMask mask, Holder<Biome> biome, StructurePlacementGuard structures,
                          WorldGenLevel world, ChunkGenerator generator, SanctuaryAvoidance sanctuaries) implements Plot {
        @Override public boolean plant(int x, int z, boolean tree, int variation) {
            if (!mask.biomeAt(x, z) || sanctuaries.contains(x, z)) return false;
            int floor = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x & 15, z & 15);
            if (floor < chunk.getMinBuildHeight() || floor + 1 >= chunk.getMaxBuildHeight()) return false;
            var pos = new BlockPos(x, floor + 1, z);
            var state = chunk.getBlockState(pos);
            if (!state.isAir() && !sprouts(state) || !soil(chunk.getBlockState(pos.below()))) return false;
            if (!biome.equals(chunk.getNoiseBiome(QuartPos.fromBlock(x), QuartPos.fromBlock(pos.getY()),
                    QuartPos.fromBlock(z)))) return false;
            if (structures.intersects(new Bounds(x, Integer.MIN_VALUE, z, x + 1, Integer.MAX_VALUE, z + 1),
                    tree ? 5 : 2)) return false;
            if (tree) {
                var registry = world.registryAccess().registryOrThrow(Registries.CONFIGURED_FEATURE);
                return tryTrees(grove(pos), variation, name -> {
                    var feature = registry.getOptional(ResourceLocation.parse(name)).orElse(null);
                    if (feature == null) return false;
                    var random = RandomSource.create(variation ^ pos.asLong() ^ name.hashCode());
                    var buffer = new TreePlacementBuffer(world, chunk, random);
                    return feature.place(buffer, generator, random, pos) && buffer.commit(structures,
                            part -> sanctuaries.contains(part.getX(), part.getZ()));
                });
            }
            try {
                var flower = BuiltInRegistries.BLOCK.getOptional(ResourceLocation.parse(FLOWERS.get(variation)))
                        .orElse(variation % 2 == 0 ? Blocks.POPPY : Blocks.CORNFLOWER);
                var target = flower.defaultBlockState();
                if (flower instanceof DoublePlantBlock || target.hasBlockEntity() || !target.canSurvive(world, pos))
                    return false;
                chunk.setBlockState(pos, target, false);
                return true;
            } catch (RuntimeException failure) {
                report(failure);
                return false;
            }
        }

        private Grove grove(BlockPos pos) {
            boolean slope = false;
            for (var direction : Direction.Plane.HORIZONTAL) {
                var p = pos.relative(direction, 3);
                int floor = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, p.getX() & 15, p.getZ() & 15);
                if (chunk.getFluidState(new BlockPos(p.getX(), floor + 1, p.getZ())).is(FluidTags.WATER))
                    return Grove.BANK;
                if (Math.abs(floor + 1 - pos.getY()) > 2) slope = true;
            }
            if (slope) return Grove.SLOPE;
            return mask.edgeAt(pos.getX(), pos.getZ()) ? Grove.OUTER : Grove.MEADOW;
        }
    }
}
