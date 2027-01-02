package local.plaincraft.greatwall.terrain;

import java.util.ArrayList;
import java.util.Arrays;

/** 一个地形通道的切片暂存区。原版的两个 X 面和每个插值器各占独立槽位。 */
public final class NoiseSlices {
    public interface Owner {
        double[][] greatwall$allocateSlice(int cellsY, int cellsXZ);
    }

    private static final int MAX_SLICES = 64;
    private final ArrayList<double[][]> single = new ArrayList<>();
    private final ArrayList<double[][]> square = new ArrayList<>();
    private int next;

    NoiseSlices() {}

    /** 前一个 NoiseChunk 已停止插值并退出调用栈，才可从首槽重新借用。 */
    void beginChunk() {
        next = 0;
    }

    double[][] allocate(int cellsY, int cellsXZ) {
        int rows = cellsXZ + 1;
        int columns = cellsY + 1;
        // 两种宽度使用各自的槽位，避免墙带边沿与内部反复切换时重新分配。
        if (cellsXZ < 1 || cellsXZ > 2 || next == MAX_SLICES) return new double[rows][columns];
        var slices = cellsXZ == 1 ? single : square;
        int slot = next++;
        if (slot == slices.size()) {
            var fresh = new double[rows][columns];
            slices.add(fresh);
            return fresh;
        }
        var slice = slices.get(slot);
        if (slice[0].length != columns) {
            slice = new double[rows][columns];
            slices.set(slot, slice);
        } else {
            // 连上一次采样中途失败的情形也保持新数组的初始值。
            for (var row : slice) Arrays.fill(row, 0.0D);
        }
        return slice;
    }

    void clear() {
        single.clear();
        square.clear();
        next = 0;
    }
}
