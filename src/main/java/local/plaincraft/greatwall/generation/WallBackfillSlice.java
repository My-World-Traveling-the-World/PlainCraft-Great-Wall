package local.plaincraft.greatwall.generation;

import java.util.function.BooleanSupplier;

/** 按刻推进单块施工，各阶段之间检查预算，暂停后续扫前复核加载实例。 */
final class WallBackfillSlice {
    private static final int MAX_VOXELS_PER_SLICE = 512;

    private WallBackfillSlice() {}

    static void advance(WallSettlementCursor<?> cursor, BooleanSupplier shouldYield) {
        while (!cursor.terminal() && !shouldYield.getAsBoolean()) {
            var stage = cursor.stage();
            cursor.advance(MAX_VOXELS_PER_SLICE, shouldYield);
            // 无论有没有扫完，体素只处理一批；后续刻 再续扫或结案。
            if (stage == WallSettlementCursor.Stage.PAINT) return;
            if (cursor.stage() == stage) return;
        }
    }
}
