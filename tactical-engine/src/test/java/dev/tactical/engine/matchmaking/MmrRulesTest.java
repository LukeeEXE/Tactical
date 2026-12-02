package dev.tactical.engine.matchmaking;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MmrRulesTest {

    @Test
    void evenMatchWinGainsHalfK() {
        assertEquals(MmrRules.K / 2, MmrRules.change(1000, 1000, true, 50, 1), 1e-9);
        assertEquals(-MmrRules.K / 2, MmrRules.change(1000, 1000, false, 50, 1), 1e-9);
    }

    @Test
    void upsetGainsMore() {
        assertTrue(MmrRules.change(900, 1100, true, 50, 1) > MmrRules.change(1100, 900, true, 50, 1));
    }

    @Test
    void performanceScalesTheChange() {
        assertTrue(MmrRules.change(1000, 1000, true, 50, 2) > MmrRules.change(1000, 1000, true, 50, 1));
        // a strong game in a loss loses less
        assertTrue(MmrRules.change(1000, 1000, false, 50, 2) > MmrRules.change(1000, 1000, false, 50, 0));
        assertTrue(MmrRules.change(1000, 1000, false, 50, 2) < 0);
    }

    @Test
    void placementMovesFaster() {
        assertTrue(MmrRules.change(1000, 1000, true, 0, 1) > MmrRules.change(1000, 1000, true, 10, 1));
    }

    @Test
    void neverBelowZero() {
        assertEquals(0, MmrRules.apply(5, -30));
    }
}
