package local.plaincraft.greatwall.gametest;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;

/** 单独复查四类楼址的失支与保护边界，保留全部八组正反向裁决和落块断言。 */
public final class SiteProtectionRegressionTests implements FabricGameTest {
    @GameTest(template=EMPTY_STRUCTURE, timeoutTicks=1000000, batch="pgw-adjacency-decision")
    public void unsupportedOrProtectedSitesAreRejectedWhole(GameTestHelper helper) {
        AdjacentComponentMatrixTests.unsupportedOrProtectedSitesAreRejectedWhole(helper);
    }
}
