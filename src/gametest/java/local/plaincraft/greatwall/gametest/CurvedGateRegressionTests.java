package local.plaincraft.greatwall.gametest;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;

/** 保留弯曲站点矩阵索引五十八的输入及完整原生断言。 */
public final class CurvedGateRegressionTests implements FabricGameTest {
    @GameTest(template=EMPTY_STRUCTURE, timeoutTicks=1000000, batch="pgw-curved-gate-regression")
    public void originalFortGateBendPositiveSlopeNegative(GameTestHelper helper) {
        AdjacentComponentMatrixTests.curvedGateRegression(helper);
    }
}
