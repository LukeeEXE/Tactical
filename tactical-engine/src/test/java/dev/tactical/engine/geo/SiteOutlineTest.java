package dev.tactical.engine.geo;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SiteOutlineTest {

    /** An L: 0..9 x 0..4 plus 0..4 x 5..9 (outline blocks clicked at the six corners). */
    private static final SiteOutline L = new SiteOutline(List.of(new BlockPos(0, 64, 0), new BlockPos(9, 64, 0),
            new BlockPos(9, 64, 4), new BlockPos(4, 64, 4), new BlockPos(4, 64, 9), new BlockPos(0, 64, 9)));

    @Test
    void lShapeContainsItsArmsNotTheNotch() {
        assertTrue(L.containsColumn(0, 0));
        assertTrue(L.containsColumn(9, 4)); // outline blocks count
        assertTrue(L.containsColumn(2, 8));
        assertTrue(L.containsColumn(7, 2));
        assertFalse(L.containsColumn(7, 7)); // the notch
        assertFalse(L.containsColumn(10, 0));
        assertEquals(10 * 5 + 5 * 5, L.area());
    }

    @Test
    void noHeightLimit() {
        assertTrue(L.contains(2.5, -50, 2.5));
        assertTrue(L.contains(2.5, 300, 2.5));
    }

    @Test
    void boxSitesBecomeTheirCorners() {
        SiteOutline box = SiteOutline.of(Region.of(new BlockPos(0, 9, 0), new BlockPos(3, 12, 2)));
        assertEquals(12, box.area());
        assertTrue(box.overlaps(L));
    }
}
