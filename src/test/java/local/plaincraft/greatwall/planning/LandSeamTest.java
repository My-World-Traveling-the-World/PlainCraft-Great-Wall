package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** 两岸同样干燥时，应比较完整截面的高度代价。 */
class LandSeamTest {
    @Test
    void equalWaterCostsDoNotCompareAPartialHeightAgainstACompleteBank() {
        var seam = new LandSeam();
        boolean done = false;
        for (int columns = 0; columns < 2000 && !done; columns++) {
            int across = seam.across();
            int height = across < 0 ? 66 : across > 0 ? 67 : 64;
            done = seam.accept(height, false, across == 0);
        }
        assertTrue(done);
        assertEquals(-16, seam.result(), "负侧整组高差较小，同分正侧的首列不能替换它");
    }
}
