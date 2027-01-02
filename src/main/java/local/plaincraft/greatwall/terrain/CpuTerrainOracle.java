package local.plaincraft.greatwall.terrain;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.UUID;
import local.plaincraft.greatwall.mixin.NoiseGeneratorAccess;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.synth.NormalNoise;

/** 采样自然噪声地形。可变采样器由通道线程独占，发布高度以持久化的 T0 证据为准。 */
public final class CpuTerrainOracle implements NaturalTerrainOracle {
    /** 冻结世界的噪声输入与已初始化状态，通道只独占可变的噪声单元及游标。 */
    public record FrozenInput(NoiseGeneratorSettings settings, HolderGetter<NormalNoise.NoiseParameters> noises,
            Aquifer.FluidPicker fluidPicker, BiomeSource biomeSource, DimensionBounds bounds,
            long seed, String fingerprint, RandomState hostRandomState, BlockCatalog blocks) {
        public FrozenInput(NoiseGeneratorSettings settings, HolderGetter<NormalNoise.NoiseParameters> noises,
                Aquifer.FluidPicker fluidPicker, BiomeSource biomeSource, DimensionBounds bounds,
                long seed, String fingerprint, RandomState hostRandomState) {
            this(settings, noises, fluidPicker, biomeSource, bounds, seed, fingerprint, hostRandomState, null);
        }
        /** 独立烟测可不绑定宿主状态，继续用给定种子创建本地噪声输入。 */
        public FrozenInput(NoiseGeneratorSettings settings, HolderGetter<NormalNoise.NoiseParameters> noises,
                Aquifer.FluidPicker fluidPicker, BiomeSource biomeSource, DimensionBounds bounds,
                long seed, String fingerprint) {
            this(settings, noises, fluidPicker, biomeSource, bounds, seed, fingerprint, null);
        }

        public FrozenInput {
            Objects.requireNonNull(settings); Objects.requireNonNull(noises); Objects.requireNonNull(fluidPicker);
            Objects.requireNonNull(biomeSource); Objects.requireNonNull(bounds); Objects.requireNonNull(fingerprint);
            if (!fingerprint.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("terrain fingerprint SHA-256 required");
            var noise = settings.noiseSettings().clampToHeightAccessor(
                    LevelHeightAccessor.create(bounds.minY(), Math.subtractExact(bounds.maxYExclusive(), bounds.minY())));
            if (noise.height() == 0 || noise.minY() != bounds.minY()
                    || Math.addExact(noise.minY(), noise.height()) != bounds.maxYExclusive()
                    || Math.floorMod(noise.minY(), noise.getCellHeight()) != 0
                    || Math.floorMod(noise.height(), noise.getCellHeight()) != 0) {
                throw new WallFailure(FailureCode.UNSUPPORTED_ADAPTER, "noise settings do not cover the complete aligned dimension");
            }
        }
        public CpuTerrainOracle createOracle() { return new CpuTerrainOracle(this); }

        /** 冻结输入每次显式创建会话工厂，不按种子字符串复用跨世界状态。 */
        public SharedOracleFactory sharedFactory() { return new SharedOracleFactory(this, true); }
        /** 原有海岸路线算法之前的存档按旧承重证据续建。 */
        public SharedOracleFactory shallowFactory() { return new SharedOracleFactory(this, false); }

    }

    /** 会话共享宿主已构造的噪声状态与完成后的单元结果，NoiseChunk 仍由通道独占。 */
    public static final class SharedOracleFactory implements java.util.function.Supplier<NaturalTerrainOracle>,AutoCloseable {
        private final FrozenInput frozen;
        private final boolean deepFoundation;
        private final SessionCellCache<NoiseSurfaceSampler.Heights> cache=new SessionCellCache<>(NoiseSurfaceSampler.CACHE_CELLS);
        private final SessionCellCache<ColumnSample> coarse=new SessionCellCache<>(NoiseSurfaceSampler.CACHE_CELLS);
        private final SessionCellCache<NoiseSurfaceSampler.Column> routeColumns =
                new SessionCellCache<>(NoiseSurfaceSampler.CACHE_CELLS);
        private final SessionCellCache<Integer> aquiferSurface = new SessionCellCache<>(NoiseSurfaceSampler.CACHE_CELLS);
        private boolean closed;
        private SharedOracleFactory(FrozenInput frozen, boolean deepFoundation) {
            this.frozen = frozen;
            this.deepFoundation = deepFoundation;
        }
        @Override public NaturalTerrainOracle get() {
            synchronized(this) {
                if(closed)throw new IllegalStateException("会话地形工厂已关闭");
            }
            // 构造通道本地的采样器，宿主噪声状态已在世界线程完成初始化并随输入发布。
            return new CpuTerrainOracle(frozen, this);
        }
        @Override public synchronized void close() {
            if(closed)return;
            closed = true;
            cache.close();
            coarse.close();
            routeColumns.close();
            aquiferSurface.close();
        }
    }

    /** 保留烟测诊断格式。当前只统计 RandomState 初始化，其余旧游标计时项固定为零。 */
    public record TimingSnapshot(long randomStateNanos, long maxConstructNanos, long maxCellNanos,
            long maxSlicePointNanos, long maxBlockNanos, long maxCoarseNanos, long maxBiomeNanos,
            long over40msPrimitives, long referencePrimitives, long coarsePrimitives,
            long maxAdvanceNanos, long over40msAdvances) {}

    private final Thread owner = Thread.currentThread();
    private final UUID identity = UUID.randomUUID();
    private final RandomState randomState;
    /** 精采样的高度、水面与支撑证据统一由原版噪声单元扫描得到。 */
    private final NoiseSurfaceSampler surfaceSampler;
    private final SessionCellCache<ColumnSample> coarseCache;
    private final boolean ownsCoarseCache;
    private final NoiseGeneratorSettings settings;
    private final NoiseSettings noise;
    private final BiomeSource biomeSource;
    private final DimensionBounds bounds;
    private final String fingerprint;
    private final BlockCatalog blocks;
    // 方块状态在本世界的注册表中按实例共享。承重证据只在当前通道和冻结分类内复用。
    private final Map<BlockState, SupportLayer> supportLayers = new IdentityHashMap<>();
    private final long randomStateNanos;
    private final boolean hostRandomStateReused;
    private Cursor active;
    private boolean closed;

    /** 当前采样器的噪声单元缓存计数，供会话日志核对实际复用情况。 */
    public long chunkCacheHits() { return surfaceSampler.cacheHits(); }
    public long chunkCacheMisses() { return surfaceSampler.cacheMisses(); }
    /** 地表扫描耗时供规划线程读取；保留既有日志键，已经移除的逐块游标指标固定为零。 */
    public Map<String, Long> costModel() {
        var costs = new java.util.LinkedHashMap<String, Long>();
        costs.put("walked-blocks", 0L);
        costs.put("lead-retries", 0L);
        costs.put("construct-ms", 0L);
        costs.put("slice-ms", 0L);
        costs.put("cell-ms", 0L);
        costs.put("block-ms", 0L);
        costs.put("biome-ms", 0L);
        costs.put("surface-ms", surfaceNanosTotal.get() / 1_000_000L);
        costs.put("surface-memo-hits", surfaceSampler.cacheHits());
        costs.put("surface-memo-misses", surfaceSampler.cacheMisses());
        costs.put("surface-wait-ms", surfaceSampler.waitNanos() / 1_000_000L);
        costs.put("surface-scanned-states", surfaceSampler.scannedStates());
        costs.put("surface-scanned-cells", surfaceSampler.scannedCells());
        costs.put("aquifer-surface-hits", surfaceSampler.aquiferSurfaceHits());
        costs.put("aquifer-surface-misses", surfaceSampler.aquiferSurfaceMisses());
        costs.put("route-column-hits", surfaceSampler.routeHits());
        costs.put("route-column-misses", surfaceSampler.routeMisses());
        costs.put("coarse-ms", coarseNanos.get() / 1_000_000L);
        costs.put("coarse-memo-hits", coarseHits.get());
        costs.put("coarse-memo-misses", coarseMisses.get());
        costs.put("coarse-wait-ms", coarseWaitNanos.get() / 1_000_000L);
        costs.put("host-random-state", hostRandomStateReused ? 1L : 0L);
        return Map.copyOf(costs);
    }

    /** 通道线程写入、规划驱动线程读取，使用原子计数保证日志可见性。 */
    private final java.util.concurrent.atomic.AtomicLong surfaceNanosTotal =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong coarseNanos = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong coarseHits = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong coarseMisses = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong coarseWaitNanos = new java.util.concurrent.atomic.AtomicLong();

    public CpuTerrainOracle(ServerLevel level, String fingerprint) { this(freeze(level, fingerprint)); }

    public CpuTerrainOracle(FrozenInput frozen) { this(frozen, null); }

    private CpuTerrainOracle(FrozenInput frozen, SharedOracleFactory shared) {
        OracleLane.claimNativeInitialization();
        Objects.requireNonNull(frozen);
        settings = frozen.settings(); biomeSource = frozen.biomeSource();
        bounds = frozen.bounds(); fingerprint = frozen.fingerprint(); blocks = frozen.blocks();
        noise = settings.noiseSettings().clampToHeightAccessor(
                LevelHeightAccessor.create(bounds.minY(), bounds.maxYExclusive() - bounds.minY()));
        hostRandomStateReused = frozen.hostRandomState() != null;
        if (hostRandomStateReused) {
            randomState = frozen.hostRandomState();
            randomStateNanos = 0;
        } else {
            long start = System.nanoTime();
            randomState = RandomState.create(settings, frozen.noises(), frozen.seed());
            randomStateNanos = System.nanoTime() - start;
        }
        // 每个通道独占原版噪声扫描器，仅将完成后的单元结果放入会话缓存。
        surfaceSampler = new NoiseSurfaceSampler(randomState, noise, settings, frozen.fluidPicker(),
                shared == null ? null : shared.cache, shared == null ? null : shared.routeColumns,
                shared == null ? null : shared.aquiferSurface,
                blocks == null || shared != null && !shared.deepFoundation ? null : state -> layer(state).solidSupport());
        ownsCoarseCache = shared == null;
        coarseCache = ownsCoarseCache ? new SessionCellCache<>(NoiseSurfaceSampler.CACHE_CELLS) : shared.coarse;
    }

    /** 在世界加载回调结束后，由服务器线程冻结输入，再交给采样通道。 */
    public static FrozenInput freeze(ServerLevel level, String fingerprint) {
        return freeze(level, fingerprint, new BlockCatalog(level.registryAccess()));
    }

    public static FrozenInput freeze(ServerLevel level, String fingerprint, BlockCatalog blocks) {
        Objects.requireNonNull(level);
        if (!level.getServer().isSameThread()) {
            throw new IllegalStateException("terrain inputs must freeze on the server owner");
        }
        if (!(level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator generator)) {
            throw new WallFailure(FailureCode.UNSUPPORTED_ADAPTER, "production oracle requires NoiseBasedChunkGenerator");
        }
        int horizontalBits = (64 - BlockPos.PACKED_Y_LENGTH) / 2;
        int horizontalLimit = Math.toIntExact(Math.min(30_000_000L, (1L << (horizontalBits - 1)) - 1));
        return new FrozenInput(generator.generatorSettings().value(),
                level.registryAccess().registryOrThrow(Registries.NOISE).asLookup(),
                ((NoiseGeneratorAccess) (Object) generator).greatwall$fluidPicker().get(), generator.getBiomeSource(),
                new DimensionBounds(level.getMinBuildHeight(), level.getMaxBuildHeight(), horizontalLimit),
                level.getSeed(), fingerprint, level.getChunkSource().getGeneratorState().randomState(), blocks);
    }

    @Override public int cellWidth() { return noise.getCellWidth(); }

    @Override public ColumnCursor begin(int x, int z, SampleKind kind) {
        return begin(x, z, kind, false, 0L);
    }

    @Override public ColumnCursor beginFine(int x, int z, long mask8x8) {
        return begin(x, z, SampleKind.REFERENCE, false, mask8x8);
    }

    @Override public ColumnCursor beginRoute(int x, int z) {
        return begin(x, z, SampleKind.REFERENCE, true, 0L);
    }

    private ColumnCursor begin(int x, int z, SampleKind kind, boolean route, long mask8x8) {
        checkOpen();
        Objects.requireNonNull(kind);
        if (Math.abs((long) x) > bounds.horizontalLimit() || Math.abs((long) z) > bounds.horizontalLimit()) {
            throw new WallFailure(FailureCode.OUT_OF_BOUNDS, "natural column is outside frozen horizontal bounds");
        }
        if (active != null) throw new IllegalStateException("finish the current natural column before beginning another");
        active = new Cursor(x, z);
        if (kind == SampleKind.COARSE) {
            return beginCoarse(active);
        }
        // 选线逐列扫描，精采复用同单元内的施工占地，二者交付同一份证据定义。
        int sea = settings.seaLevel();
        long surfaceStarted = System.nanoTime();
        var natural = route ? surfaceSampler.routeColumn(x, z) : surfaceSampler.column(x, z, mask8x8);
        int surface = natural.surface();
        int solid = natural.solid();
        surfaceNanosTotal.addAndGet(System.nanoTime() - surfaceStarted);
        // solid 为首个非空气、非流体方块的上一格，surface 还包含水面。
        // 两者的差决定实水状态，保证高于海平面的内陆湖也能被识别。
        boolean submerged = surface > solid;
        int ground = solid;
        // 用包含水面的 surface 检查维度截顶，避免河床有效却把顶到上界的水体当成完整证据。
        boolean sane = surface > bounds.minY() + 8 && surface < bounds.maxYExclusive()
                && ground > bounds.minY();
        var water = base(submerged, surface, solid);
        // 水体身份按真实水面读取，深河床处的洞穴群系不能把海洋改判成陆地。
        int biomeY = sane ? (submerged ? surface - 1 : ground) : sea;
        String biome = biomeSource.getNoiseBiome(Math.floorDiv(x, 4),
                Math.floorDiv(biomeY, 4), Math.floorDiv(z, 4), randomState.sampler())
                .unwrapKey().orElseThrow(() -> new WallFailure(FailureCode.INVALID_RESOURCE,
                        "unkeyed natural biome")).location().toString();
        Quality quality = sane ? Quality.REFERENCE : Quality.CENSORED;
        if (!sane) active.censored = true;
        active.groundTop = sane ? ground : bounds.minY() + 16;
        active.waterTop = water[0];
        active.bedTop = water[1];
        BlockState[] support = natural.support();
        if (support != null) {
            // 临近维度底部时槽位可能尚未填满，按真实填入数判断支撑证据是否齐全。
            active.supportCount = 0;
            for (int i = 0; i < support.length && i < active.support.length; i++) {
                active.support[i] = support[i];
                if (support[i] != null) active.supportCount = i + 1;
            }
        }
        List<SupportLayer> foundation = active.supportCount < 3 ? List.of()
                : List.of(layer(active.support[0]), layer(active.support[1]), layer(active.support[2]));
        if (sane && submerged && active.supportCount == NoiseSurfaceSampler.SUPPORT_STATES
                && !(foundation.get(0).solidSupport() && foundation.get(1).solidSupport()
                && foundation.get(2).solidSupport())) {
            foundation = deepFoundation(support, foundation);
        }
        active.result = new ColumnSample(active.groundTop, active.waterTop, active.bedTop, biome, quality,
                active.censored, foundation);
        return active;
    }

    /** 仅在确实找到承重层时保留延伸剖面。地基可填水或空气，不能把熔岩等障碍当作空腔。 */
    private List<SupportLayer> deepFoundation(BlockState[] states, List<SupportLayer> original) {
        int end = states.length;
        if (!layer(states[end - 1]).solidSupport() || !layer(states[end - 2]).solidSupport()
                || !layer(states[end - 3]).solidSupport()) return original;
        var layers = new java.util.ArrayList<SupportLayer>(end);
        for (var state : states) {
            var support = layer(state);
            if (!support.solidSupport() && !state.isAir() && !state.is(net.minecraft.world.level.block.Blocks.WATER))
                return original;
            layers.add(support);
        }
        return layers;
    }

    private SupportLayer layer(BlockState state) {
        var cached = supportLayers.get(state);
        if (cached != null) return cached;
        var layer = new SupportLayer(BlockCatalog.specification(state),
                blocks != null && blocks.flags(BlockCatalog.token(state, false)).support());
        supportLayers.put(state, layer);
        return layer;
    }

    /**
     * 低成本粗探针只查询平滑密度，在四格网格上按噪声单元高度下降。
     * 返回的 COARSE 证据用于预测，缺少水体和支撑信息，正式高度仍需精采样认证。
     */
    private ColumnCursor beginCoarse(Cursor cursor) {
        int qx = Math.floorDiv(cursor.x, 4) * 4;
        int qz = Math.floorDiv(cursor.z, 4) * 4;
        long key = (long) qx << 32 | qz & 0xffffffffL;
        long started = System.nanoTime();
        var lookup = coarseCache.get(key, () -> coarseSample(qx, qz));
        coarseNanos.addAndGet(System.nanoTime() - started);
        coarseWaitNanos.addAndGet(lookup.waitNanos());
        if (lookup.built()) coarseMisses.incrementAndGet(); else coarseHits.incrementAndGet();
        cursor.result = lookup.value();
        cursor.groundTop = cursor.result.groundTopY();
        cursor.waterTop = OptionalInt.empty();
        cursor.bedTop = OptionalInt.empty();
        return cursor;
    }

    @Override public int estimatedWaterSurface(ColumnSample sample) {
        return Math.max(sample.groundTopY(), sample.waterTopY().orElse(settings.seaLevel()));
    }

    private ColumnSample coarseSample(int qx, int qz) {
        int ground = coarseHeight(randomState.router().initialDensityWithoutJaggedness(), bounds,
                noise.getCellHeight(), qx, qz);
        String biome = biomeSource.getNoiseBiome(Math.floorDiv(qx, 4), Math.floorDiv(settings.seaLevel(), 4),
                Math.floorDiv(qz, 4), randomState.sampler()).unwrapKey()
                .orElseThrow(() -> new WallFailure(FailureCode.INVALID_RESOURCE, "unkeyed natural biome"))
                .location().toString();
        return new ColumnSample(ground, OptionalInt.empty(), OptionalInt.empty(), biome, Quality.COARSE, false);
    }

    /** 保留原自上而下的格点定义，密度非单调时也选最高命中层。 */
    static int coarseHeight(DensityFunction density, DimensionBounds bounds, int step, int x, int z) {
        int y = bounds.maxYExclusive() - 1;
        while (y >= bounds.minY() && density.compute(new DensityFunction.SinglePointContext(x, y, z)) <= 0.390625)
            y -= step;
        return y < bounds.minY() ? bounds.minY() : y + 1;
    }

    /** begin 已取得采样结果，首次 advance 确认游标已由调用方推进，之后才能 finish。 */
    @Override public WorkState advance(ColumnCursor cursor, int primitiveLimit) {
        var c = own(cursor);
        if (primitiveLimit < 1 || primitiveLimit > 4096) throw new IllegalArgumentException("primitive limit 1..4096");
        c.walked = true;
        return WorkState.DONE;
    }
    @Override public ColumnSample finish(ColumnCursor cursor) {
        var c = own(cursor);
        if (c.result == null || !c.walked) throw new IllegalStateException("natural column is unfinished");
        if (active == c) active = null;
        return c.result;
    }

    /** 放弃当前游标并释放活动槽位，使已取消的采样不会影响本通道的下一列。 */
    @Override public void abandon(ColumnCursor cursor) {
        var c = own(cursor);
        if (active == c) active = null;
    }

    /** 历史额外下读视图，读取 h-2、h-3、h-4，供旧根选址反例对照。 */
    public List<BlockSpec> supportEvidence(ColumnCursor cursor) {
        var c = own(cursor);
        if (c.result == null) throw new IllegalStateException("support evidence is unfinished");
        if (c.supportCount < NoiseSurfaceSampler.SUPPORT_STATES) return List.of();
        return List.of(BlockCatalog.specification(c.support[1]),
                BlockCatalog.specification(c.support[2]), BlockCatalog.specification(c.support[3]));
    }
    /** 包含薄海床以下的实测剖面，最后三层用于承重验证。 */
    public List<BlockSpec> foundationEvidence(ColumnCursor cursor) {
        return sampledColumn(cursor).foundationSupport().stream().map(SupportLayer::state).toList();
    }

    /** 选轴直接使用本列已经冻结的承重判断。 */
    public boolean hasContinuousFoundation(ColumnCursor cursor) {
        return sampledColumn(cursor).hasContinuousFoundation();
    }

    private ColumnSample sampledColumn(ColumnCursor cursor) {
        var sample = own(cursor).result;
        if (sample == null) throw new IllegalStateException("foundation evidence is unfinished");
        return sample;
    }

    public TimingSnapshot timings() {
        checkOpen();
        return new TimingSnapshot(randomStateNanos, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    }
    /** 在海平面查询群系身份，供尚未取得精确地形高度的走线阶段快速分类。 */
    @Override
    public String biomeKeyAt(int x, int z) {
        checkOpen();
        return biomeSource.getNoiseBiome(Math.floorDiv(x, 4),
                        Math.floorDiv(settings.seaLevel(), 4), Math.floorDiv(z, 4),
                        randomState.sampler())
                .unwrapKey().orElseThrow(() -> new WallFailure(FailureCode.INVALID_RESOURCE,
                        "unkeyed natural biome")).location().toString();
    }

    /** 对外只提供不可变诊断身份。 */
    public UUID identity() { checkOpen(); return identity; }

    @Override public String fingerprint() { return fingerprint; }

    @Override public void close() {
        checkOwner();
        if (closed) return;
        closed = true;
        active = null;
        supportLayers.clear();
        // 独立采样器释放自身缓存，共享结果由会话工厂统一关闭。
        surfaceSampler.close();
        if (ownsCoarseCache) coarseCache.close();
    }

    /** 水面和河床来自同次扫描，按实际水位记录任意海拔的湖泊。 */
    private OptionalInt[] base(boolean submerged, int surface, int bed) {
        if (!submerged) {
            return new OptionalInt[] {OptionalInt.empty(), OptionalInt.empty()};
        }
        return new OptionalInt[] {OptionalInt.of(surface), OptionalInt.of(Math.max(bounds.minY(), bed))};
    }

    private Cursor own(ColumnCursor cursor) {
        checkOpen();
        if (!(cursor instanceof CpuTerrainOracle.Cursor c) || c.oracle() != this) {
            throw new IllegalArgumentException("foreign natural column cursor");
        }
        return c;
    }
    private void checkOwner() {
        if (owner != Thread.currentThread()) throw new IllegalStateException("natural oracle used outside its owning lane");
    }
    private void checkOpen() {
        checkOwner();
        if (closed) throw new WallFailure(FailureCode.CLOSED, "natural oracle is closed");
    }
    /** 保存单列采样结果及调用协议状态，可变数据由采样通道独占。 */
    private final class Cursor implements ColumnCursor {
        private final int x, z;
        private final BlockState[] support = new BlockState[NoiseSurfaceSampler.SUPPORT_STATES];
        private int groundTop = bounds.minY(), supportCount;
        private OptionalInt waterTop = OptionalInt.empty(), bedTop = OptionalInt.empty();
        private boolean censored;
        private ColumnSample result;
        /** 首次 advance 后置为真，finish 要求调用方已经推进游标。 */
        private boolean walked;

        private Cursor(int x, int z) {
            this.x = x; this.z = z;
        }

        /** 完成状态遵循游标协议，读取时同样复核所属线程和采样器生命周期。 */
        @Override public boolean done() {
            CpuTerrainOracle owner = oracle();
            owner.checkOpen();
            return walked;
        }

        private CpuTerrainOracle oracle() { return CpuTerrainOracle.this; }
    }
}
