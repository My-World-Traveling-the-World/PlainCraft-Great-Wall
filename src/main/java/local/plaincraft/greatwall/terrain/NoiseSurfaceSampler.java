package local.plaincraft.greatwall.terrain;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.Arrays;
import java.util.function.Predicate;
import java.util.function.Supplier;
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
 * 精采按噪声单元复用，施工边缘按占地取列，稀疏选线只扫描所求列。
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
    private final Predicate<BlockState> bearing;
    private final NoiseSlices slices = new NoiseSlices();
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
        this(randomState, noiseSettings, generatorSettings, fluidPicker, shared, sharedRouteColumns, aquiferSurface, null);
    }

    NoiseSurfaceSampler(RandomState randomState, NoiseSettings noiseSettings,
            NoiseGeneratorSettings generatorSettings, Aquifer.FluidPicker fluidPicker,
            SessionCellCache<Heights> shared, SessionCellCache<Column> sharedRouteColumns,
            SessionCellCache<Integer> aquiferSurface, Predicate<BlockState> bearing) {
        this.randomState=randomState;this.noiseSettings=noiseSettings;
        this.generatorSettings=generatorSettings;this.fluidPicker=fluidPicker;
        this.defaultBlock=generatorSettings.defaultBlock();
        this.bearing = bearing;
        this.aquiferSurface = aquiferSurface;
        cellSurfaces.defaultReturnValue(Integer.MIN_VALUE);
        ownsCache=shared==null;
        cache=ownsCache ? new SessionCellCache<>(CACHE_CELLS) : shared;
        ownsRouteColumns = sharedRouteColumns == null;
        routeColumns = ownsRouteColumns ? new SessionCellCache<>(CACHE_CELLS) : sharedRouteColumns;
    }

    void close() {
        slices.clear();
        if (ownsCache) cache.close();
        if (ownsRouteColumns) routeColumns.close();
    }

    /** 返回原版 WORLD_SURFACE_WG 高度，即最上方非空气方块的上一格，无结果时为维度下界。 */
    int worldSurface(int x, int z) {
        return column(x, z).surface();
    }

    /** 返回最上方非空气、非流体方块的上一格，墙基证据与该高度使用同一个锚点。 */
    int solidTop(int x, int z) {
        return column(x, z).solid();
    }

    /** 返回从实心顶部向下的四层状态副本，包含空气；无法取得时返回 null。 */
    BlockState[] supportColumn(int x, int z) {
        BlockState[] support = column(x, z).support();
        return support == null ? null : Arrays.copyOf(support, SUPPORT_STATES);
    }

    /** 一次查表交付同列的三份自然证据，支撑数组仅在包内借读，游标自行复制所需层。 */
    record Column(int surface, int solid, BlockState[] support) {}
    Column column(int x, int z) {
        return column(x, z, 0L);
    }

    Column column(int x, int z, long mask8x8) {
        int index = columnIndex(x, z);
        int width = noiseSettings.getCellWidth();
        int cellX = Math.floorDiv(x, width), cellZ = Math.floorDiv(z, width);
        long key = pack(cellX, cellZ);
        Heights heights;
        if (width == 4 && mask8x8 == -1L && cache.completed(key) == null) {
            // 同一个 8×8 方格的并发首列都先认领左上角。其余三个单元只执行普通扫描，
            // 不会反向等待左上角，也不会把正在填充的 NoiseChunk 交给其他通道。
            int baseX = cellX & ~1, baseZ = cellZ & ~1;
            heights = cached(pack(baseX, baseZ), () -> sweepSquare(baseX, baseZ));
            if (cellX != baseX || cellZ != baseZ) {
                // 左上角可能先被其他段单独采过，或在认领期间发生淘汰。
                heights = cached(key, () -> sweepCell(cellX, cellZ, noiseSettings.height()));
            }
        } else {
            int mask = width == 4 && mask8x8 != 0L ? cellMask(mask8x8, x, z) | (1 << index) : -1;
            heights = cached(key, () -> sweepCell(cellX, cellZ, noiseSettings.height(), -1, mask, null, 0));
        }
        // 跨段接缝、补采或后续地形查询可能扩出先到的占地，用逐列缓存补足。
        return heights.includes(index) ? heights.column(index) : routeColumn(x, z);
    }

    private static int cellMask(long mask8x8, int x, int z) {
        int offset = (x & 4) + (z & 4) * 8;
        int mask = 0;
        for (int row = 0; row < 4; row++) {
            int columns = (int) (mask8x8 >>> (offset + 8 * row)) & 15;
            mask |= columns << (4 * row);
        }
        return mask;
    }

    private Heights cached(long key, Supplier<Heights> bake) {
        var result = cache.get(key, bake);
        waitNanos.addAndGet(result.waitNanos());
        if (result.built()) { cacheMisses.incrementAndGet(); sweeps++; }
        else cacheHits.incrementAndGet();
        return result.value();
    }

    /** 四个完整的相邻单元在同一区块内，沿用原版 X 切片推进顺序，四套角点合并为 3×3。 */
    private Heights sweepSquare(int cellX, int cellZ) {
        slices.beginChunk();
        var chunk = new AccessibleNoiseChunk(2, cellX * 4, cellZ * 4);
        chunk.initializeForFirstCellX();
        try {
            int height = noiseSettings.height();
            chunk.advanceCellX(0);
            var first = sweepCell(cellX, cellZ, height, -1, -1, chunk, 0);
            cached(pack(cellX, cellZ + 1), () -> sweepCell(cellX, cellZ + 1, height, -1, -1, chunk, 1));
            chunk.swapSlices();
            chunk.advanceCellX(1);
            cached(pack(cellX + 1, cellZ), () -> sweepCell(cellX + 1, cellZ, height, -1, -1, chunk, 0));
            cached(pack(cellX + 1, cellZ + 1), () -> sweepCell(cellX + 1, cellZ + 1, height, -1, -1, chunk, 1));
            chunk.swapSlices();
            return first;
        } finally {
            finishChunk(chunk);
        }
    }

    /** 稀疏选线只扫描所求列；密集精采已完成时直接复用该单元。 */
    Column routeColumn(int x, int z) {
        int width = noiseSettings.getCellWidth();
        int cellX = Math.floorDiv(x, width), cellZ = Math.floorDiv(z, width);
        int index = columnIndex(x, z);
        var completeCell = cache.completed(pack(cellX, cellZ));
        if (completeCell != null && completeCell.includes(index)) {
            routeHits.incrementAndGet();
            return completeCell.column(index);
        }
        var lookup = routeColumns.get(pack(x, z), () -> {
            var heights = sweepCell(cellX, cellZ, noiseSettings.height(), index, -1, null, 0);
            return heights.column(index);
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

    private Heights sweepCell(int cellX, int cellZ, int airSkipMargin) {
        return sweepCell(cellX, cellZ, airSkipMargin, -1, -1, null, 0);
    }

    /** requested 非负时只采单列。施工占地只限制 XZ，所有正式查询仍从维度上沿认证。 */
    private Heights sweepCell(int cellX, int cellZ, int airSkipMargin, int requested, int mask4x4,
                              AccessibleNoiseChunk square, int offsetZ) {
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
        int unresolvedColumns = 0;
        for (int i = 0; i < columns; i++) {
            if (requested >= 0 ? i != requested : (mask4x4 & (1 << i)) == 0) continue;
            unresolvedMasks[i] = 0x07;
            unresolvedColumns++;
        }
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
                int index = x + z * cellWidth;
                if (unresolvedMasks[index] == 0) continue;
                var completed = routeColumns.completed(pack(minBlockX + x, minBlockZ + z));
                if (completed == null || completed.support() == null
                        || completed.support()[SUPPORT_STATES - 1] == null) continue;
                worldSurface[index] = completed.surface();
                solidTop[index] = completed.solid();
                support[index] = completed.support();
                unresolvedMasks[index] = 0;
                unresolvedColumns--;
                startedInsideGround |= completed.solid() == minY + noiseSettings.height();
            }
            if (unresolvedColumns == 0)
                return new Heights(worldSurface, solidTop, support, !startedInsideGround, mask4x4);
        }
        long states = 0, cells = 0;
        AccessibleNoiseChunk noiseChunk = square;
        if (square == null) {
            slices.beginChunk();
            noiseChunk = new AccessibleNoiseChunk(1, minBlockX, minBlockZ);
            noiseChunk.initializeForFirstCellX();
        }
        try {
            if (square == null) noiseChunk.advanceCellX(0);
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
                noiseChunk.selectCellYZ(cellY, offsetZ);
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
                                    support[index] = new BlockState[SUPPORT_STATES];
                                }
                            }
                            if (supportDepth[index] >= 0 && (next & 0x04) != 0) {
                                var layers = support[index];
                                layers[supportDepth[index]++] = state;
                                int depth = supportDepth[index];
                                if (depth >= SUPPORT_STATES) {
                                    // 只在水底支撑不足时延长当前扫描，不重建噪声单元、不改变实测海床高度。
                                    boolean shallow = bearing == null || worldSurface[index] <= solidTop[index]
                                            || depth == SUPPORT_STATES && stable(layers, 0);
                                    boolean anchored = !shallow && stable(layers, depth - 3);
                                    if (shallow || anchored || blockY == minY || state.is(Blocks.LAVA)) {
                                        next &= ~0x04;
                                        // 到底仍无承重面的列只保留浅层证据，避免缓存整条空腔。
                                        int keep = anchored ? depth : SUPPORT_STATES;
                                        if (keep < layers.length) support[index] = Arrays.copyOf(layers, keep);
                                    } else if (depth == layers.length) {
                                        int remaining = blockY - minY;
                                        support[index] = Arrays.copyOf(layers, depth + Math.min(depth, remaining));
                                    }
                                }
                            }
                            if (blockY == minY) next &= ~0x04;
                            if (next != mask) {
                                unresolvedMasks[index] = next;
                                if (next == 0 && --unresolvedColumns == 0) break outer;
                            }
                        }
                    }
                }
            }
            if (square == null) noiseChunk.swapSlices();
        } finally {
            if (square == null) finishChunk(noiseChunk);
            scannedStates.addAndGet(states);
            scannedCells.addAndGet(cells);
        }
        return new Heights(worldSurface, solidTop, support,
                unresolvedColumns == 0 && !startedInsideGround, mask4x4);
    }

    private boolean stable(BlockState[] layers, int first) {
        return bearing.test(layers[first]) && bearing.test(layers[first + 1]) && bearing.test(layers[first + 2]);
    }

    private void finishChunk(AccessibleNoiseChunk chunk) {
        chunk.stopInterpolation();
        cellSurfaces.clear();
        aquiferHits.addAndGet(chunk.hits);
        aquiferMisses.addAndGet(chunk.misses);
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
    record Heights(int[] worldSurface, int[] solidTop, BlockState[][] support, boolean complete, int mask4x4) {
        Heights(int[] worldSurface, int[] solidTop, BlockState[][] support, boolean complete) {
            this(worldSurface, solidTop, support, complete, -1);
        }

        boolean includes(int index) { return (mask4x4 & (1 << index)) != 0; }

        Column column(int index) {
            return new Column(worldSurface[index], solidTop[index], support[index]);
        }
    }

    static Aquifer.FluidPicker fluidPicker(NoiseGeneratorSettings settings) {
        Aquifer.FluidStatus lava = new Aquifer.FluidStatus(-54, Blocks.LAVA.defaultBlockState());
        int seaLevel = settings.seaLevel();
        Aquifer.FluidStatus fluid = new Aquifer.FluidStatus(seaLevel, settings.defaultFluid());
        return (x, y, z) -> y < Math.min(-54, seaLevel) ? lava : fluid;
    }

    private final class AccessibleNoiseChunk extends NoiseChunk implements NoiseSlices.Owner {
        private long hits, misses;

        private AccessibleNoiseChunk(int cellsXZ, int minBlockX, int minBlockZ) {
            super(cellsXZ, randomState, minBlockX, minBlockZ, NoiseSurfaceSampler.this.noiseSettings,
                    ZeroBeardifier.INSTANCE, generatorSettings, fluidPicker, Blender.empty());
        }

        @Override public double[][] greatwall$allocateSlice(int cellsY, int cellsXZ) {
            return slices.allocate(cellsY, cellsXZ);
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
