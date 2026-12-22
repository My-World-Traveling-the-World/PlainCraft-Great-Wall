package local.plaincraft.greatwall.lifecycle;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 验证基座拒因优先标明截断列，随后再区分水体、支撑和地形起伏。 */
final class FootprintRejectReasonTest {

    @Test
    void anUncertifiedColumnIsNamedBeforeAnyBoundBreach() {
        assertEquals("censored", RootSearch.rejectReason(true, true, true, true));
        assertEquals("censored", RootSearch.rejectReason(true, false, false, false));
    }

    @Test
    void theBoundsKeepTheirOwnNames() {
        assertEquals("support", RootSearch.rejectReason(false, true, false, false));
        assertEquals("water", RootSearch.rejectReason(false, false, true, false));
        assertEquals("relief", RootSearch.rejectReason(false, false, false, true));
    }

    @Test
    void aRefusalWithNoFlagStillHasAReason() {
        assertEquals("other", RootSearch.rejectReason(false, false, false, false));
    }
}
