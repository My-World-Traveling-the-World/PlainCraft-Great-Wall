package local.plaincraft.greatwall.generation;

import java.util.function.BooleanSupplier;

/** 按刻推进单块施工，各阶段之间检查预算，完成发布后才交还区块票。 */
final class WallBackfillSlice {
    private static final int MAX_VOXELS_PER_SLICE = 512;

    private WallBackfillSlice() {}

    /** 每刻只发起一次昂贵的 FULL 请求，失败也消费本次额度；下一刻重新领取。 */
    static final class Requests {
        private boolean claimed;

        boolean claim() {
            if (claimed) return false;
            claimed = true;
            return true;
        }

        boolean claimed() { return claimed; }
    }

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
