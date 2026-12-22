package local.plaincraft.greatwall.gametest;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;

/** 验证实际高度契约平台与变高弯曲站点之间的连接。 */
public final class CurvedSiteMatrixTests implements FabricGameTest {
    @GameTest(template=EMPTY_STRUCTURE,timeoutTicks=1000000,batch="pgw-curved-site-matrix")
    public void everyOrderedSitePairAcrossBothBendsAndBothHeightProfiles(GameTestHelper helper){
        AdjacentComponentMatrixTests.curvedHeightSitePairs(helper);
    }
}
