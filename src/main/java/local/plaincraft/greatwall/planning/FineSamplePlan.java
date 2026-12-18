/* 文件职责：安排单个墙体截面的实测顺序，并为未探测的侧翼列生成保守地形值。 */
package local.plaincraft.greatwall.planning;

import java.util.ArrayDeque;
import java.util.OptionalInt;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.Quality;

/** 每个截面由一个游标独占。先测核心与边缘，再按实测高差或水况补齐缺列。 */
final class FineSamplePlan {

    enum Mode {
        /** 逐槽实测。 */
        FULL,
        /** 侧翼按步长抽样，遇到高差或水体再加密。 */
        AUTO
    }

    /** 侧翼的抽样间隙可能藏有窄峰或小水面，墙身所在的核心带始终逐槽实测。 */
    record Rules(Mode mode, int step, int steepThreshold, boolean refineWater, int coreHalfWidth) {
        Rules {
            if (step < 1) throw new IllegalArgumentException("step must be >= 1");
            if (steepThreshold < 1) throw new IllegalArgumentException("steep threshold must be >= 1");
            if (coreHalfWidth < 0) throw new IllegalArgumentException("core width must be >= 0");
        }

        static Rules full() { return new Rules(Mode.FULL, 1, 1, true, Integer.MAX_VALUE); }

        /** 从世界的冻结参数读取规则，步长为 1 时测量全部槽位。 */
        static Rules fromConfig() {
            var conf = local.plaincraft.greatwall.config.GreatWallConfig.parameters();
            int step = conf.fineStep();
            // 上游已经按网格抽取目标列，核心半宽需从方块数换算为槽位数。
            int gridStep = conf.fineSampleGridStep();
            int coreSlots = gridStep <= 1 ? conf.coreHalfWidth() : conf.coreHalfWidth() / gridStep;
            return new Rules(step <= 1 ? Mode.FULL : Mode.AUTO, step,
                    conf.steepThreshold(), conf.refineWater(), coreSlots);
        }
    }

    private final int size;
    private final Rules rules;
    private final ColumnSample[] probed;
    private final ArrayDeque<Integer> queue = new ArrayDeque<>();
    private boolean escalating;
    private boolean refined;
    private int emitted;

    FineSamplePlan(int size, Rules rules) { this(size, rules, false); }

    /** 启用遇水加密时，沿用上一个已处理截面的全采状态。 */
    FineSamplePlan(int size, Rules rules, boolean carryWater) {
        this(size, rules, carryWater, size / 2);
    }

    /** 跨切片去重后两侧可能不对称，由调用方传入最靠近墙体中线的剩余槽位。 */
    FineSamplePlan(int size, Rules rules, boolean carryWater, int centreSlot) {
        if (size < 1) throw new IllegalArgumentException("cross-section must be non-empty");
        this.size = size;
        this.rules = rules;
        this.probed = new ColumnSample[size];
        if (rules.mode() == Mode.FULL) {
            for (int slot = 0; slot < size; slot++) queue.add(slot);
            return;
        }
        if (carryWater && rules.refineWater()) {
            escalating = true;
            for (int slot = 0; slot < size; slot++) queue.add(slot);
            return;
        }
        int centre = Math.max(0, Math.min(size - 1, centreSlot));
        for (int slot = 0; slot < size; slot++) {
            // 两端为填充提供实测边界，核心带内的每一列都入队。
            if (slot % rules.step() == 0 || Math.abs(slot - centre) <= rules.coreHalfWidth()) {
                queue.add(slot);
            }
        }
        if (!queue.contains(size - 1)) queue.add(size - 1);
        if (!queue.contains(0)) queue.add(0);
    }

    /** 返回下一个待测槽位。队列耗尽并完成高差复查后返回 -1。 */
    int nextSlot() {
        // 新样本会改变相邻列之间的高差，每批实测结束后重新核对。
        if (queue.isEmpty() && rules.mode() == Mode.AUTO && !escalating) refine();
        Integer slot = queue.poll();
        return slot == null ? -1 : slot;
    }

    /** 启用遇水加密时，一旦测到水面，立即将本截面所有未测列改为实测。 */
    void record(int slot, ColumnSample sample) {
        if (slot < 0 || slot >= size) throw new IllegalArgumentException("slot out of range");
        if (sample == null) throw new NullPointerException("sample");
        if (probed[slot] != null) return;
        probed[slot] = sample;
        if (rules.mode() != Mode.AUTO) return;
        if (rules.refineWater() && sample.waterTopY().isPresent() && !escalating) {
            escalating = true;
            queue.clear();
            for (int missing = 0; missing < size; missing++) {
                if (probed[missing] == null) queue.add(missing);
            }
        }
    }

    /** 当前队列已空，是否仍需高差补测由 nextSlot 判定。 */
    boolean probingDone() { return queue.isEmpty(); }

    /** 本截面是否因水况或上游传递而转为全采。 */
    boolean escalated() { return escalating; }

    int pendingProbes() { return queue.size(); }

    /** 优先返回实测值。游标取完全部待测槽位后才按顺序填充空缺。 */
    ColumnSample column(int slot) {
        if (slot < 0 || slot >= size) throw new IllegalArgumentException("slot out of range");
        ColumnSample real = probed[slot];
        if (real != null) return real;
        if (!probingDone()) throw new IllegalStateException("column requested before probing finished");
        return fill(slot);
    }

    private ColumnSample fill(int slot) {
        int left = nearestProbed(slot, -1);
        int right = nearestProbed(slot, +1);
        if (left < 0 || right < 0) {
            // 两端应有实测值，缺任一侧都无法确定填充高度。
            throw new IllegalStateException("fill without a probed neighbour on both sides");
        }
        ColumnSample l = probed[left];
        ColumnSample r = probed[right];
        // 取两侧较高地面，避免按平均高度把地基压进相邻山体。
        int ground = Math.max(l.groundTopY(), r.groundTopY());
        // 填充列沿用左侧群系，水面和河床都只认实测。
        return new ColumnSample(ground, OptionalInt.empty(), OptionalInt.empty(),
                l.biomeKey(), Quality.REFERENCE, false);
    }

    private int nearestProbed(int slot, int direction) {
        for (int i = slot + direction; i >= 0 && i < size; i += direction) {
            if (probed[i] != null) return i;
        }
        return -1;
    }

    /** 相邻实测列高差达到阈值时，将两列之间的所有缺列排入补测队列。 */
    private void refine() {
        for (int slot = 0; slot < size; slot++) {
            if (probed[slot] == null) continue;
            int next = nearestProbed(slot, +1);
            if (next < 0) return;
            int gap = next - slot;
            if (gap <= 1) continue;
            if (Math.abs(probed[next].groundTopY() - probed[slot].groundTopY()) < rules.steepThreshold()) {
                continue;
            }
            for (int missing = slot + 1; missing < next; missing++) {
                if (probed[missing] == null) queue.add(missing);
            }
        }
    }

    /** 每次调用推进一次输出计数，超过截面宽度后返回 false。 */
    boolean emitNext() { return ++emitted <= size; }

    int emitted() { return emitted; }
}
