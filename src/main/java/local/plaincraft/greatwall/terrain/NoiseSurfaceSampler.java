package local.plaincraft.greatwall.terrain;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.Arrays;
import java.util.function.Predicate;
import net.minecraft.core.QuartPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;

/**
 * 用原版 NoiseChunk 取得地表、实心顶部和墙基支撑层。
 * 精采按完整噪声单元复用，稀疏选线只扫描所求列，两类已完成结果在会话内共享。
 * 可变扫描器由单个通道独占。
 * 扫描从维度上沿开始，正式证据始终来自实际方块状态。
 */
final class NoiseSurfaceSampler {
    /** 四层状态同时支持正式墙基 h-1..h-3 与历史额外下读 h-2..h-4。 */
    static final int SUPPORT_STATES = 4;
    // 冻结会话共用该结果容量，各采样通道独占可变扫描器。
    static final int CACHE_CELLS = Math.max(512,
            Integer.getInteger("greatwall.samplerCacheCells", 65536));

    private final RandomState randomState;
    private final NoiseSettings noiseSettings;
    private final NoiseGeneratorSettings generatorSettings;
    private final Aquifer.FluidPicker fluidPicker;
    private final BlockState defaultBlock;
    // 会话工厂显式管理缓存，单独创建的采样器拥有自己的缓存。
    private final SessionCellCache<Heights> cache;
    private final SessionCellCache<Column> routeColumns;
    private final SessionCellCache<Integer> aquiferSurface;
    // 同一单元的不同高度会再查同一格点，先在通道内命中，避免逐层争用会话表。
    private final Long2IntOpenHashMap cellSurfaces = new Long2IntOpenHashMap();
    private final boolean ownsCache;
    private final boolean ownsRouteColumns;
    private final java.util.concurrent.atomic.AtomicLong cacheHits = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong cacheMisses = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong waitNanos = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong routeHits = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong routeMisses = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong aquiferHits = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong aquiferMisses = new java.util.concurrent.atomic.AtomicLong();

    public long cacheHits() { return cacheHits.get(); }
    public long cacheMisses() { return cacheMisses.get(); }
    long waitNanos() { return waitNanos.get(); }
    long routeHits() { return routeHits.get(); }
    long routeMisses() { return routeMisses.get(); }
    long aquiferSurfaceHits() { return aquiferHits.get(); }
    long aquiferSurfaceMisses() { return aquiferMisses.get(); }
    private long sweeps;
    private long corrections;
    private final java.util.concurrent.atomic.AtomicLong scannedStates = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong scannedCells = new java.util.concurrent.atomic.AtomicLong();

    NoiseSurfaceSampler(RandomState randomState, NoiseSettings noiseSettings,
            NoiseGeneratorSettings generatorSettings, Aquifer.FluidPicker fluidPicker) {
        this(randomState,noiseSettings,generatorSettings,fluidPicker,null);
    }

    NoiseSurfaceSampler(RandomState randomState, NoiseSettings noiseSettings,
            NoiseGeneratorSettings generatorSettings, Aquifer.FluidPicker fluidPicker,SessionCellCache<Heights> shared) {
        this(randomState, noiseSettings, generatorSettings, fluidPicker, shared, null);
    }

    NoiseSurfaceSampler(RandomState randomState, NoiseSettings noiseSettings,
            NoiseGeneratorSettings generatorSettings, Aquifer.FluidPicker fluidPicker,
            SessionCellCache<Heights> shared, SessionCellCache<Column> sharedRouteColumns) {
        this(randomState, noiseSettings, generatorSettings, fluidPicker, shared, sharedRouteColumns, null);
    }

    NoiseSurfaceSampler(RandomState randomState, NoiseSettings noiseSettings,
            NoiseGeneratorSettings generatorSettings, Aquifer.FluidPicker fluidPicker,
            SessionCellCache<Heights> shared, SessionCellCache<Column> sharedRouteColumns,
            SessionCellCache<Integer> aquiferSurface) {
        this.randomState=randomState;this.noiseSettings=noiseSettings;
        this.generatorSettings=generatorSettings;this.fluidPicker=fluidPicker;
        this.defaultBlock=generatorSettings.defaultBlock();
        this.aquiferSurface = aquiferSurface;
        cellSurfaces.defaultReturnValue(Integer.MIN_VALUE);
        ownsCache=shared==null;
        cache=ownsCache ? new SessionCellCache<>(CACHE_CELLS) : shared;
        ownsRouteColumns = sharedRouteColumns == null;
        routeColumns = ownsRouteColumns ? new SessionCellCache<>(CACHE_CELLS) : sharedRouteColumns;
    }

    void close() {
        if (ownsCache) cache.close();
        if (ownsRouteColumns) routeColumns.close();
    }

    /** 返回原版 WORLD_SURFACE_WG 高度，即最上方非空气方块的上一格，无结果时为维度下界。 */
    int worldSurface(int x, int z) {
        return heightsFor(x, z).worldSurface[columnIndex(x, z)];
    }

    /** 返回最上方非空气、非流体方块的上一格，墙基证据与该高度使用同一个锚点。 */
    int solidTop(int x, int z) {
        return heightsFor(x, z).solidTop[columnIndex(x, z)];
    }

    /** 返回从实心顶部向下的四层状态副本，包含空气；无法取得时返回 null。 */
    BlockState[] supportColumn(int x, int z) {
        BlockState[] support = heightsFor(x, z).support[columnIndex(x, z)];
        return support == null ? null : support.clone();
    }

    /** 一次查表交付同列的三份自然证据，支撑数组仅在包内借读，游标自行复制所需层。 */
    record Column(int surface, int solid, BlockState[] support) {}
    Column column(int x, int z) {
        int index = columnIndex(x, z);
        var heights = heightsFor(x, z);
        return new Column(heights.worldSurface()[index], heights.solidTop()[index], heights.support()[index]);
    }

    /** 稀疏选线只扫描所求列；密集精采已完成时直接复用该单元。 */
    Column routeColumn(int x, int z) {
        int width = noiseSettings.getCellWidth();
        int cellX = Math.floorDiv(x, width), cellZ = Math.floorDiv(z, width);
        int index = columnIndex(x, z);
        var completeCell = cache.completed(pack(cellX, cellZ));
        if (completeCell != null) {
            routeHits.incrementAndGet();
            return new Column(completeCell.worldSurface()[index], completeCell.solidTop()[index],
                    completeCell.support()[index]);
        }
        var lookup = routeColumns.get(pack(x, z), () -> {
            var heights = sweepCell(cellX, cellZ, noiseSettings.height(), index);
            return new Column(heights.worldSurface()[index], heights.solidTop()[index], heights.support()[index]);
        });
        waitNanos.addAndGet(lookup.waitNanos());
        if (lookup.built()) routeMisses.incrementAndGet(); else routeHits.incrementAndGet();
        return lookup.value();
    }

    private static long pack(int x, int z) { return (long) x << 32 | z & 0xffffffffL; }

    /** 原版还接受 12 格宽单元，负坐标取余不能用二次幂掩码代替。 */
    private int columnIndex(int x, int z) {
        int width = noiseSettings.getCellWidth();
        return Math.floorMod(x, width) + Math.floorMod(z, width) * width;
    }

    long sweeps() { return sweeps; }
    long corrections() { return corrections; }
    long scannedStates() { return scannedStates.get(); }
    long scannedCells() { return scannedCells.get(); }
    void countedCorrection() { corrections++; }

    private Heights heightsFor(int x, int z) {
        // 连续精采以噪声单元为键；稀疏选线由 routeColumn 逐列请求，均不扩成整个区块。
        int cellWidth = noiseSettings.getCellWidth();
        long key = ((long) Math.floorDiv(x, cellWidth) << 32) ^ (Math.floorDiv(z, cellWidth) & 0xffffffffL);
        int cellX = Math.floorDiv(x, cellWidth);
        int cellZ = Math.floorDiv(z, cellWidth);
        var result=cache.get(key,()->sweep(cellX,cellZ));
        waitNanos.addAndGet(result.waitNanos());
        if(result.built()) { cacheMisses.incrementAndGet();sweeps++; }
        else cacheHits.incrementAndGet();
        return result.value();
    }

    private Heights sweep(int cellX, int cellZ) {
        // 粗密度与最终密度之间没有经过认证的上界，起点为空气也可能越过更高天然地层。
        // 从维度上沿认证后，收齐每列顶部和支撑即可早停；缓存仍按完整噪声单元复用。
        return sweepCell(cellX, cellZ, noiseSettings.height());
    }

    private Heights sweepCell(int cellX, int cellZ, int airSkipMargin) {
        return sweepCell(cellX, cellZ, airSkipMargin, -1);
    }

    /** requested 为负数时采完整单元，否则只认证所求列，扫描高度及支撑规则相同。 */
    private Heights sweepCell(int cellX, int cellZ, int airSkipMargin, int requested) {
        int cellWidth = noiseSettings.getCellWidth();
        int columns = cellWidth * cellWidth;
        int[] worldSurface = new int[columns];
        int[] solidTop = new int[columns];
        int minY = noiseSettings.minY();
        Arrays.fill(worldSurface, minY);
        Arrays.fill(solidTop, minY);

        int cellHeight = noiseSettings.getCellHeight();
        int cellCountY = Mth.floorDiv(noiseSettings.height(), cellHeight);
        int cellNoiseMinY = Mth.floorDiv(minY, cellHeight);
        // 正式入口从维度上沿扫描，诊断短扫仍使用同一状态采集内核。
        BlockState[][] support = new BlockState[columns][];
        int[] supportDepth = new int[columns];
        java.util.Arrays.fill(supportDepth, -1);
        byte[] unresolvedMasks = new byte[columns];
        // 三个位分别跟踪地表、实心顶部与支撑层，支撑完成前继续扫描顶部以下的方块。
        if (requested < 0) Arrays.fill(unresolvedMasks, (byte) 0x07);
        else unresolvedMasks[requested] = 0x07;
        int unresolvedColumns = requested < 0 ? columns : 1;
        int firstX = requested < 0 ? 0 : requested % cellWidth;
        int endX = requested < 0 ? cellWidth : firstX + 1;
        int firstZ = requested < 0 ? 0 : requested / cellWidth;
        int endZ = requested < 0 ? cellWidth : firstZ + 1;

        Predicate<BlockState> worldSurfacePredicate = Heightmap.Types.WORLD_SURFACE_WG.isOpaque();
        // 支撑锚点使用首个非空气、非流体方块，与 solidTop 的高度口径保持一致。
        Predicate<BlockState> solidPredicate = state -> !state.isAir() && state.getFluidState().isEmpty();

        int minBlockX = cellX * cellWidth;
        int minBlockZ = cellZ * cellWidth;
        // 首行实体保留未认证标记，诊断短扫可能漏顶，正式上沿命中仍交给世界上界判据。
        boolean startedInsideGround = false;
        if (requested < 0 && airSkipMargin >= noiseSettings.height()) {
            // 精采只补尚未完成的列。借读不等待在途选线，两个缓存之间没有交叉等待。
            for (int z = 0; z < cellWidth; z++) for (int x = 0; x < cellWidth; x++) {
                var completed = routeColumns.completed(pack(minBlockX + x, minBlockZ + z));
                if (completed == null || completed.support() == null
                        || completed.support()[SUPPORT_STATES - 1] == null) continue;
                int index = x + z * cellWidth;
                worldSurface[index] = completed.surface();
                solidTop[index] = completed.solid();
                support[index] = completed.support();
                unresolvedMasks[index] = 0;
                unresolvedColumns--;
                startedInsideGround |= completed.solid() == minY + noiseSettings.height();
            }
            if (unresolvedColumns == 0)
                return new Heights(worldSurface, solidTop, support, !startedInsideGround);
        }
        long states = 0, cells = 0;
        AccessibleNoiseChunk noiseChunk = new AccessibleNoiseChunk(minBlockX, minBlockZ);
        noiseChunk.initializeForFirstCellX();
        try {
            noiseChunk.advanceCellX(0);
            int startCellY = cellCountY - 1;
            if (airSkipMargin < noiseSettings.height()) {
                int repX = minBlockX + (cellWidth >> 1), repZ = minBlockZ + (cellWidth >> 1);
                int estimate = preliminarySurface(repX, repZ);
                if (estimate < noiseSettings.minY() + cellHeight)
                    estimate = noiseSettings.minY() + noiseSettings.height();
                estimate = Math.max(estimate, generatorSettings.seaLevel());
                startCellY = Math.max(0, Math.min(cellCountY - 1,
                        Mth.floorDiv(estimate + airSkipMargin, cellHeight) - cellNoiseMinY));
            }
            final int firstBlockY = (cellNoiseMinY + startCellY) * cellHeight + (cellHeight - 1);
            outer:
            for (int cellY = startCellY; cellY >= 0; cellY--) {
                noiseChunk.selectCellYZ(cellY, 0);
                cells++;
                for (int inCellY = cellHeight - 1; inCellY >= 0; inCellY--) {
                    int blockY = (cellNoiseMinY + cellY) * cellHeight + inCellY;
                    noiseChunk.updateForY(blockY, (double) inCellY / cellHeight);
                    for (int inCellX = firstX; inCellX < endX; inCellX++) {
                        noiseChunk.updateForX(minBlockX + inCellX, (double) inCellX / cellWidth);
                        for (int inCellZ = firstZ; inCellZ < endZ; inCellZ++) {
                            int index = inCellX + inCellZ * cellWidth;
                            byte mask = unresolvedMasks[index];
                            if (mask == 0) continue;
                            noiseChunk.updateForZ(minBlockZ + inCellZ, (double) inCellZ / cellWidth);
                            BlockState state = noiseChunk.sampleInterpolatedState();
                            states++;
                            if (state == null) state = defaultBlock;
                            byte next = mask;
                            // 同一方块最多填一个支撑槽，锚点写入后本轮不得重复追加。
                            boolean appended = false;
                            if (!state.isAir()) {
                                if ((next & 0x01) != 0 && worldSurfacePredicate.test(state)) {
                                    worldSurface[index] = blockY + 1;
                                    next &= ~0x01;
                                }
                                if ((next & 0x02) != 0 && solidPredicate.test(state)) {
                                    solidTop[index] = blockY + 1;
                                    // 起始行命中实体时保留未认证标记，不能把山体内部当作地表。
                                    if (blockY == firstBlockY) startedInsideGround = true;
                                    next &= ~0x02;
                                    // 支撑层从同一实心顶部开始，水面只影响 worldSurface。
                                    supportDepth[index] = 0;
                                    if (support[index] == null) support[index] = new BlockState[SUPPORT_STATES];
                                    support[index][supportDepth[index]++] = state;
                                    appended = true;
                                }
                                // 按垂直顺序收集锚点以下状态，供墙基认证使用。
                                if (!appended && supportDepth[index] >= 0 && supportDepth[index] < SUPPORT_STATES) {
                                    if (support[index] == null) support[index] = new BlockState[SUPPORT_STATES];
                                    support[index][supportDepth[index]++] = state;
                                }
                            } else if (supportDepth[index] >= 1 && supportDepth[index] < SUPPORT_STATES) {
                                // 悬空屋顶下的空气也属于支撑证据，必须保留其缺乏支撑的事实。
                                if (support[index] == null) support[index] = new BlockState[SUPPORT_STATES];
                                support[index][supportDepth[index]++] = state;
                            }
                            // 支撑槽收满或已经到维度下界后，该列的支撑扫描才结束。
                            if (supportDepth[index] >= SUPPORT_STATES || blockY <= noiseSettings.minY()) {
                                next &= ~0x04;
                            }
                            if (next != mask) {
                                unresolvedMasks[index] = next;
                                if (next == 0 && --unresolvedColumns == 0) break outer;
                            }
                        }
                    }
                }
            }
            noiseChunk.swapSlices();
        } finally {
            noiseChunk.stopInterpolation();
            cellSurfaces.clear();
            scannedStates.addAndGet(states);
            scannedCells.addAndGet(cells);
            aquiferHits.addAndGet(noiseChunk.hits);
            aquiferMisses.addAndGet(noiseChunk.misses);
        }
        return new Heights(worldSurface, solidTop, support,
                unresolvedColumns == 0 && !startedInsideGround);
    }
    /** 保留旧短扫的诊断起点，正式入口直接从维度上沿采集状态。 */
    private int preliminarySurface(int blockX, int blockZ) {
        return preliminarySurface(randomState.router().initialDensityWithoutJaggedness(),
                noiseSettings.minY(), noiseSettings.height(), blockX, blockZ);
    }

    // 单独接收密度与高度边界，让负高度算术可直接验证，生产仍使用同一采样入口。
    static int preliminarySurface(DensityFunction density, int minY, int height, int blockX, int blockZ) {
        int qx = Mth.floorDiv(blockX, 4) * 4;
        int qz = Mth.floorDiv(blockZ, 4) * 4;
        int top = minY + height;
        int lo = minY - 1;
        int hi = top;
        while (hi - lo > 1) {
            // 下界可能低于零，先取区间差，避免无符号移位把负和变成巨大的正高度。
            int mid = lo + ((hi - lo) >>> 1);
            if (density.compute(new DensityFunction.SinglePointContext(qx, mid, qz)) > 0.390625) lo = mid;
            else hi = mid;
        }
        return lo;
    }

    /** 单个噪声单元的高度、逐列支撑状态与完整性认证结果。 */
    record Heights(int[] worldSurface, int[] solidTop, BlockState[][] support, boolean complete) {
    }

    static Aquifer.FluidPicker fluidPicker(NoiseGeneratorSettings settings) {
        Aquifer.FluidStatus lava = new Aquifer.FluidStatus(-54, Blocks.LAVA.defaultBlockState());
        int seaLevel = settings.seaLevel();
        Aquifer.FluidStatus fluid = new Aquifer.FluidStatus(seaLevel, settings.defaultFluid());
        return (x, y, z) -> y < Math.min(-54, seaLevel) ? lava : fluid;
    }

    private final class AccessibleNoiseChunk extends NoiseChunk {
        private long hits, misses;

        private AccessibleNoiseChunk(int minBlockX, int minBlockZ) {
            super(1, randomState, minBlockX, minBlockZ, NoiseSurfaceSampler.this.noiseSettings,
                    ZeroBeardifier.INSTANCE, generatorSettings, fluidPicker, Blender.empty());
        }

        /** 原版含水层沿四格网查询周围多列。相邻单元复用同一冻结世界的原版计算，仍从维度顶部实测方块。 */
        @Override public int preliminarySurfaceLevel(int x, int z) {
            if (aquiferSurface == null) return super.preliminarySurfaceLevel(x, z);
            long key = pack(QuartPos.fromBlock(x), QuartPos.fromBlock(z));
            int known = cellSurfaces.get(key);
            if (known != Integer.MIN_VALUE) return known;
            var lookup = aquiferSurface.get(key, () -> super.preliminarySurfaceLevel(x, z));
            if (lookup.built()) misses++;
            else hits++;
            int height = lookup.value();
            cellSurfaces.put(key, height);
            return height;
        }

        private BlockState sampleInterpolatedState() {
            return this.getInterpolatedState();
        }
    }

    private enum ZeroBeardifier implements DensityFunctions.BeardifierOrMarker {
        INSTANCE;

        @Override
        public double compute(DensityFunction.FunctionContext context) { return 0.0D; }

        @Override
        public void fillArray(double[] values, DensityFunction.ContextProvider contextProvider) {
            java.util.Arrays.fill(values, 0.0D);
        }

        @Override
        public double minValue() { return 0.0D; }

        @Override
        public double maxValue() { return 0.0D; }
    }
}
