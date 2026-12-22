package local.plaincraft.greatwall.gametest;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;

/** 保留水文矩阵第一与第十九项的精确输入和断言。 */
public final class HydroBoundaryRegressionTests implements FabricGameTest {
    @GameTest(template=EMPTY_STRUCTURE, timeoutTicks=1000000, batch="pgw-hydro-boundary")
    public void touchingNarrowWaterRetainsWholeTowers(GameTestHelper helper) {
        AdjacentComponentMatrixTests.touchingNarrowWaterRegression(helper);
    }
}
