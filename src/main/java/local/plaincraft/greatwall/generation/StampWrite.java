package local.plaincraft.greatwall.generation;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** 模板光源方块使用 UPDATE_ALL，其余方块只同步客户端，减少邻居更新。 */
public final class StampWrite {
    /** 普通模板方块：只同步客户端。 */
    private static final int TEMPLATE = 2;
    /** 需要光照/邻居立即响应的方块（光源方块）。 */
    private static final int EMISSIVE = 3;

    private StampWrite() {
    }

    public static int flags(BlockState state) {
        return state.is(Blocks.LIGHT) ? EMISSIVE : TEMPLATE;
    }
}
