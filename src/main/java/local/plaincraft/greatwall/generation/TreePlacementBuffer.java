package local.plaincraft.greatwall.generation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Predicate;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.model.WallTypes.DimensionBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.DifficultyInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.ticks.BlackholeTickAccess;
import net.minecraft.world.ticks.LevelTickAccess;
import net.minecraft.world.ticks.TickPriority;

/**
 * 每次配置树尝试独占一个缓冲。模组可使用自己的树干、树冠和装饰器，先在本次写集上读写，
 * 整株成功后才按真实冠幅复核保护与可写区块。失败的候选不会留下半棵树。
 */
final class TreePlacementBuffer implements WorldGenLevel {
    private static final int MAX_BLOCKS = 8192;
    private final WorldGenLevel world;
    private final RandomSource random;
    private final int cx, cz;
    private final LinkedHashMap<BlockPos, BlockState> writes = new LinkedHashMap<>();
    private final List<Runnable> ticks = new ArrayList<>();
    private boolean blocked;

    TreePlacementBuffer(WorldGenLevel world, ChunkAccess center, RandomSource random) {
        this.world = world;
        this.random = random;
        this.cx = center.getPos().x;
        this.cz = center.getPos().z;
    }

    <C extends FeatureConfiguration> boolean place(ConfiguredFeature<C, ?> tree, ChunkGenerator generator, BlockPos origin) {
        // ConfiguredFeature.place 上的河流拦截会索取真实世界。直接调用其原版委托，保留 ensureCanWrite 检查。
        return tree.feature().place(tree.config(), this, generator, random, origin);
    }

    private boolean local(int x, int z) {
        return Math.abs(x - cx) <= 1 && Math.abs(z - cz) <= 1;
    }

    @Override public boolean ensureCanWrite(BlockPos pos) {
        return local(pos.getX() >> 4, pos.getZ() >> 4) && !world.isOutsideBuildHeight(pos)
                && world.ensureCanWrite(pos);
    }

    @Override public BlockState getBlockState(BlockPos pos) {
        var pending = writes.get(pos);
        if (pending != null) return pending;
        if (!local(pos.getX() >> 4, pos.getZ() >> 4)) return Blocks.BEDROCK.defaultBlockState();
        var old = world.getBlockState(pos);
        return WallLandscaping.sprouts(old) ? Blocks.AIR.defaultBlockState() : old;
    }

    @Override public boolean setBlock(BlockPos pos, BlockState state, int flags, int recursion) {
        if (blocked || writes.size() >= MAX_BLOCKS || state.hasBlockEntity() || !ensureCanWrite(pos)) {
            blocked = true;
            return false;
        }
        writes.put(pos.immutable(), state);
        return true;
    }

    boolean commit(StructurePlacementGuard structures, SanctuaryAvoidance sanctuaries) {
        if (blocked || writes.isEmpty()) return false;
        var bounds = TreeBoundsCatalog.actualPositions(writes.keySet(), 2,
                new DimensionBounds(getMinBuildHeight(), getMaxBuildHeight(), 29_999_000));
        if (structures.intersects(bounds, 0)) return false;
        // 复用整株真实写集的包围盒，树冠可能超出树根所在区块。包围盒命中时仍逐点判定。
        boolean checkSanctuaries = sanctuaries.intersects(bounds);
        var checked = new boolean[9];
        var before = new LinkedHashMap<BlockPos, BlockState>();
        for (var entry : writes.entrySet()) {
            var pos = entry.getKey();
            if (checkSanctuaries && sanctuaries.contains(pos.getX(), pos.getZ())) return false;
            int x = pos.getX() >> 4, z = pos.getZ() >> 4;
            int slot = 4 + 3 * (z - cz) + x - cx;
            if (!checked[slot]) {
                // 区域读取只接受已提供的原型区块，拒绝跨入已完成的玩家区块。
                var chunk = world.getChunk(x, z, ChunkStatus.EMPTY, false);
                if (chunk == null || chunk instanceof LevelChunk || chunk instanceof ImposterProtoChunk) return false;
                checked[slot] = true;
            }
            var old = world.getBlockState(pos);
            if (old == entry.getValue()) continue;
            if (old.hasBlockEntity() || !old.getFluidState().isEmpty()
                    || !(old.isAir() || WallLandscaping.sprouts(old) || WallLandscaping.soil(old)
                    || old.is(BlockTags.LEAVES))) return false;
            before.put(pos, old);
        }
        if (before.isEmpty()) return false;
        int attempted = 0;
        boolean complete = false;
        try {
            for (var entry : before.entrySet()) {
                var pos = entry.getKey();
                if (world.getBlockState(pos) != entry.getValue()) return false;
                attempted++;
                if (!world.setBlock(pos, writes.get(pos), 19)) return false;
            }
            ticks.forEach(Runnable::run);
            complete = true;
            return true;
        } finally {
            if (!complete) {
                for (var entry : before.entrySet()) {
                    if (attempted-- <= 0) break;
                    var pos = entry.getKey();
                    if (world.getBlockState(pos) == writes.get(pos)) world.setBlock(pos, entry.getValue(), 19);
                }
            }
        }
    }

    // 叶距及流体更新只能随成功的一株发布，不允许失败的候选给邻株排刻。
    @Override public void scheduleTick(BlockPos pos, Block block, int delay) {
        scheduleTick(pos, block, delay, TickPriority.NORMAL);
    }
    @Override public void scheduleTick(BlockPos pos, Block block, int delay, TickPriority priority) {
        if (writes.containsKey(pos) && ticks.size() < MAX_BLOCKS) {
            var fixed = pos.immutable();
            ticks.add(() -> world.scheduleTick(fixed, block, delay, priority));
        }
    }
    @Override public void scheduleTick(BlockPos pos, Fluid fluid, int delay) {
        scheduleTick(pos, fluid, delay, TickPriority.NORMAL);
    }
    @Override public void scheduleTick(BlockPos pos, Fluid fluid, int delay, TickPriority priority) {
        if (writes.containsKey(pos) && ticks.size() < MAX_BLOCKS) {
            var fixed = pos.immutable();
            ticks.add(() -> world.scheduleTick(fixed, fluid, delay, priority));
        }
    }

    // 原版树会在生成后计算叶距、形状和流体。读操作必须看到本株尚未提交的方块。
    @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
    @Override public boolean isStateAtPosition(BlockPos pos, Predicate<BlockState> test) { return test.test(getBlockState(pos)); }
    @Override public boolean isFluidAtPosition(BlockPos pos, Predicate<FluidState> test) { return test.test(getFluidState(pos)); }
    @Override public boolean removeBlock(BlockPos pos, boolean moving) { return setBlock(pos, Blocks.AIR.defaultBlockState(), 2); }
    @Override public boolean destroyBlock(BlockPos pos, boolean drop, Entity entity, int depth) { return removeBlock(pos, false); }
    @Override public int getHeight(Heightmap.Types type, int x, int z) {
        return local(x >> 4, z >> 4) ? world.getHeight(type, x, z) : getMinBuildHeight();
    }
    @Override public int getMinBuildHeight() { return world.getMinBuildHeight(); }
    @Override public int getHeight() { return world.getHeight(); }
    @Override public int getSeaLevel() { return world.getSeaLevel(); }
    @Override public RandomSource getRandom() { return random; }
    @Override public long getSeed() { return world.getSeed(); }
    @Override public boolean isClientSide() { return false; }
    @Override public boolean hasChunk(int x, int z) { return local(x, z) && world.hasChunk(x, z); }
    @Override public float getShade(Direction direction, boolean shade) { return world.getShade(direction, shade); }
    @Override public int getBlockTint(BlockPos pos, ColorResolver resolver) { return world.getBlockTint(pos, resolver); }
    @Override public int getSkyDarken() { return world.getSkyDarken(); }
    @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
    @Override public <T extends Entity> List<T> getEntities(EntityTypeTest<Entity, T> test, AABB box,
            Predicate<? super T> filter) { return List.of(); }
    @Override public List<Entity> getEntities(Entity entity, AABB box, Predicate<? super Entity> filter) { return List.of(); }
    @Override public List<? extends Player> players() { return List.of(); }
    @Override public List<VoxelShape> getEntityCollisions(Entity entity, AABB box) { return List.of(); }
    @Override public FeatureFlagSet enabledFeatures() { return world.enabledFeatures(); }
    @Override public long dayTime() { return world.dayTime(); }
    @Override public long nextSubTickCount() { return 0L; }
    @Override public void playSound(Player player, BlockPos pos, SoundEvent sound, SoundSource source, float volume, float pitch) {}
    @Override public void addParticle(ParticleOptions options, double x, double y, double z, double dx, double dy, double dz) {}
    @Override public void levelEvent(Player player, int event, BlockPos pos, int data) {}
    @Override public void gameEvent(Holder<GameEvent> event, Vec3 position, GameEvent.Context context) {}
    @Override public RegistryAccess registryAccess() { return world.registryAccess(); }
    @Override public DimensionType dimensionType() { return world.dimensionType(); }
    @Override public BiomeManager getBiomeManager() { return world.getBiomeManager(); }
    @Override public Holder<Biome> getUncachedNoiseBiome(int x, int y, int z) { return world.getUncachedNoiseBiome(x, y, z); }
    @Override public WorldBorder getWorldBorder() { return world.getWorldBorder(); }
    @Override public LevelLightEngine getLightEngine() { return world.getLightEngine(); }
    @Override public LevelData getLevelData() { return world.getLevelData(); }
    @Override public DifficultyInstance getCurrentDifficultyAt(BlockPos pos) { return world.getCurrentDifficultyAt(pos); }
    @Override public LevelTickAccess<Block> getBlockTicks() { return BlackholeTickAccess.emptyLevelList(); }
    @Override public LevelTickAccess<Fluid> getFluidTicks() { return BlackholeTickAccess.emptyLevelList(); }

    // 禁止候选绕过缓冲直接修改区块或服务端。这类树种由外层换成下一株。
    @Override public ServerLevel getLevel() { throw new UnsupportedOperationException("树木试放无法直接访问服务端世界"); }
    @Override public MinecraftServer getServer() { throw new UnsupportedOperationException("树木试放无法直接访问服务器"); }
    @Override public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean create) {
        throw new UnsupportedOperationException("树木试放无法直接访问区块");
    }
    @Override public ChunkSource getChunkSource() { throw new UnsupportedOperationException("树木试放无法直接访问区块源"); }
    @Override public BlockGetter getChunkForCollisions(int x, int z) { return this; }
}
