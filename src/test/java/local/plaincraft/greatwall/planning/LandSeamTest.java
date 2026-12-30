package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** 两岸同样干燥时，应比较完整截面的高度代价。 */
class LandSeamTest {
    @Test void shortWaterIsBetterThanACliffButAReachableShoreWinsAgainstOpenSea() {
        var cliff = new LandSeam(true, true, 512);
        while (true) {
            boolean wet = Math.abs(cliff.across()) < 60 && Math.abs(cliff.along()) < 80;
            if (cliff.accept(wet ? 64 : 112, false, wet, wet)) break;
        }
        assertEquals(0, cliff.result());
        var ocean = new LandSeam(true, true, 512);
        while (true) {
            boolean wet = Math.abs(ocean.across()) < 512;
            if (ocean.accept(64, false, wet, wet)) break;
        }
        assertTrue(Math.abs(ocean.result()) >= 512);
    }

    @Test
    void aMonotoneLowerBoundSkipsLosingProbesWithoutChangingTheBank() {
        var reference = new LandSeam(true, false);
        var pruned = new LandSeam(true, true);
        int full = sampleBank(reference);
        int reduced = sampleBank(pruned);
        assertEquals(-16, reference.result());
        assertEquals(reference.result(), pruned.result());
        assertTrue(reduced < full / 2, reduced + " / " + full);
    }

    private static int sampleBank(LandSeam seam) {
        int samples = 0;
        boolean done;
        do {
            int across = seam.across();
            samples++;
            done = seam.accept(across < 0 ? 66 : across > 0 ? 67 : 64, false, across == 0);
        } while (!done);
        return samples;
    }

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
