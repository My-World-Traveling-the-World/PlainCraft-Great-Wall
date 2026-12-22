package local.plaincraft.greatwall.terrain;

import java.util.Arrays;

/**
 * 按 {@code cellSize} 格划分走廊，记录每格已采样列的高度极值、数量和水体标记。
 *
 * <p>{@link #cellMaxY} 取已记录样本的最高值，格内未采到的地形仍需后续精采确认。
 * {@link #needsRefine} 仅依据格内数据和四邻高差决定是否需要细化，缺样格始终要求细化。
 *
 * <p>构建器与结果共享内部数组，调用方应在构建结束后停止写入，再发布给只读阶段使用。
 */
public final class CoarseHeightLattice {

    /** 格内样本高差达到此值时要求细化，单位为格。 */
    public static final int DEFAULT_STEEP_SPREAD_BLOCKS = 3;

    /** 四邻最高样本的高差达到此值时要求细化，单位为格。 */
    public static final int DEFAULT_NEIGHBOUR_JUMP_BLOCKS = 4;

    private final int cellSize;
    private final int originX;
    private final int originZ;
    private final int width;
    private final int depth;
    private final int[] maxY;
    private final int[] minY;
    private final int[] sampleCount;
    private final boolean[] water;

    private CoarseHeightLattice(Builder builder) {
        this.cellSize = builder.cellSize;
        this.originX = builder.originX;
        this.originZ = builder.originZ;
        this.width = builder.width;
        this.depth = builder.depth;
        this.maxY = builder.maxY;
        this.minY = builder.minY;
        this.sampleCount = builder.sampleCount;
        this.water = builder.water;
    }

    /** 每个网格单元的边长，单位为格。 */
    public int cellSize() { return cellSize; }

    /** 返回所在单元已采到的最高地面，无数据或越界时返回 {@code NO_DATA}。 */
    public int cellMaxY(int x, int z) {
        int index = index(x, z);
        return index < 0 ? NO_DATA : maxY[index];
    }

    /** 所在单元越界或没有样本时返回 true。 */
    public boolean unsampled(int x, int z) {
        int index = index(x, z);
        return index < 0 || sampleCount[index] == 0;
    }

    /** 返回所在单元记录的样本数，越界或未采样时为 0。 */
    public int sampleCount(int x, int z) {
        int index = index(x, z);
        return index < 0 ? 0 : sampleCount[index];
    }

    /** 返回所在单元已采样本的高差，无样本时返回 {@code NO_DATA}。 */
    public int cellSpread(int x, int z) {
        int index = index(x, z);
        if (index < 0 || sampleCount[index] == 0) return NO_DATA;
        return maxY[index] - minY[index];
    }

    /**
     * 按缺样、格内高差、需细化的水体标记和四邻高差判断是否要求精采。
     *
     * <p>结果只取决于当前格网和规则。墙体足迹边缘的加密由规划方另行决定。
     */
    public boolean needsRefine(int x, int z, RefineRules rules) {
        int index = index(x, z);
        if (index < 0) return true;
        if (sampleCount[index] == 0) return true;
        if (rules.refineWater() && water[index]) return true;
        if (maxY[index] - minY[index] >= rules.steepSpreadBlocks()) return true;
        int cellX = index % width;
        int cellZ = index / width;
        if (neighbourJump(cellX, cellZ, rules.neighbourJumpBlocks())) return true;
        return false;
    }

    /** 检查四邻最高样本与本单元的高差是否达到阈值，非正阈值关闭此项。 */
    private boolean neighbourJump(int cellX, int cellZ, int jump) {
        int here = maxY[cellZ * width + cellX];
        if (jump <= 0) return false;
        if (cellX > 0 && Math.abs(maxY[cellZ * width + cellX - 1] - here) >= jump) return true;
        if (cellX + 1 < width && Math.abs(maxY[cellZ * width + cellX + 1] - here) >= jump) return true;
        if (cellZ > 0 && Math.abs(maxY[(cellZ - 1) * width + cellX] - here) >= jump) return true;
        if (cellZ + 1 < depth && Math.abs(maxY[(cellZ + 1) * width + cellX] - here) >= jump) return true;
        return false;
    }

    private int index(int x, int z) {
        int cellX = Math.floorDiv(x - originX, cellSize);
        int cellZ = Math.floorDiv(z - originZ, cellSize);
        if (cellX < 0 || cellZ < 0 || cellX >= width || cellZ >= depth) return -1;
        return cellZ * width + cellX;
    }

    /** 无采样数据或坐标越界时的高度标记。 */
    public static final int NO_DATA = Integer.MIN_VALUE;

    /** 根据格内高差、水体标记和邻格高差控制精采加密。 */
    public record RefineRules(int steepSpreadBlocks, boolean refineWater, int neighbourJumpBlocks) {
        public static RefineRules defaults() {
            return new RefineRules(DEFAULT_STEEP_SPREAD_BLOCKS, true, DEFAULT_NEIGHBOUR_JUMP_BLOCKS);
        }
    }

    /** 将样本归入单元，单个构建器由一个线程写入。 */
    public static final class Builder {
        private final int cellSize;
        private final int originX;
        private final int originZ;
        private final int width;
        private final int depth;
        private final int[] maxY;
        private final int[] minY;
        private final int[] sampleCount;
        private final boolean[] water;

        /**
         * @param cellSize 每个单元的边长，单位为格
         * @param originX 原点的方块 X 坐标，首列覆盖 {@code [originX, originX + cellSize)}
         */
        public Builder(int cellSize, int originX, int originZ, int width, int depth) {
            if (cellSize < 1) throw new IllegalArgumentException("cell size must be positive");
            if (width < 1 || depth < 1) throw new IllegalArgumentException("lattice must be non-empty");
            this.cellSize = cellSize;
            this.originX = originX;
            this.originZ = originZ;
            this.width = width;
            this.depth = depth;
            int cells = Math.multiplyExact(width, depth);
            this.maxY = new int[cells];
            this.minY = new int[cells];
            Arrays.fill(this.maxY, NO_DATA);
            Arrays.fill(this.minY, Integer.MAX_VALUE);
            this.sampleCount = new int[cells];
            this.water = new boolean[cells];
        }

        /** 记录一个样本，忽略格网范围外的坐标。 */
        public Builder offer(int x, int z, int groundY, boolean wet) {
            int cellX = Math.floorDiv(x - originX, cellSize);
            int cellZ = Math.floorDiv(z - originZ, cellSize);
            if (cellX < 0 || cellZ < 0 || cellX >= width || cellZ >= depth) return this;
            int index = cellZ * width + cellX;
            // 保留高度极值，供上界查询与格内起伏判断共用。
            if (maxY[index] == NO_DATA || groundY > maxY[index]) maxY[index] = groundY;
            if (groundY < minY[index]) minY[index] = groundY;
            sampleCount[index]++;
            if (wet) water[index] = true;
            return this;
        }

        public CoarseHeightLattice build() { return new CoarseHeightLattice(this); }
    }
}
