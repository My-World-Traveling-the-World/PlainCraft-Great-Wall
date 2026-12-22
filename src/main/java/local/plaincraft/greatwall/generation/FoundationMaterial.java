package local.plaincraft.greatwall.generation;

import java.util.Map;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** 从模板最底层选择数量最多的非光源材质作为地基，无候选时使用石头。 */
public final class FoundationMaterial {
    private FoundationMaterial() {
    }

    public static BlockState pick(Map<BlockState, Integer> counts) {
        BlockState best = null;
        int bestCount = 0;
        if (counts != null) {
            for (Map.Entry<BlockState, Integer> entry : counts.entrySet()) {
                BlockState state = entry.getKey();
                if (state == null || state.is(Blocks.LIGHT)) continue;
                Integer count = entry.getValue();
                if (count == null) continue;
                if (count > bestCount) {
                    bestCount = count;
                    best = state;
                }
            }
        }
        return best == null ? Blocks.STONE.defaultBlockState() : best;
    }
}
