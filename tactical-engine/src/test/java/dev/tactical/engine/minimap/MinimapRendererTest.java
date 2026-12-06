package dev.tactical.engine.minimap;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MinimapRendererTest {

    /** A 20x10 map: a corridor along z = 4..5, with site A on x = 2..4. */
    private static MinimapRenderer.Grid corridor() {
        int w = 20, d = 10;
        boolean[] floor = new boolean[w * d];
        char[] site = new char[w * d];
        for (int z = 4; z <= 5; z++) for (int x = 0; x < w; x++) {
            floor[z * w + x] = true;
            if (x >= 2 && x <= 4) site[z * w + x] = 'A';
        }
        return new MinimapRenderer.Grid(100, 200, w, d, floor, site);
    }

    @Test
    void floorIsFilledAndOutlined() {
        var r = MinimapRenderer.render(corridor(), 96);
        assertEquals(20 + 2 * MinimapRenderer.PAD, r.image().getWidth());
        assertEquals(MinimapRenderer.FLOOR, r.image().getRGB(10 + r.pad(), 4 + r.pad()));
        assertEquals(MinimapRenderer.OUTLINE, r.image().getRGB(10 + r.pad(), 3 + r.pad())); // the wall above
        assertEquals(MinimapRenderer.BACKDROP, r.image().getRGB(10 + r.pad(), 1 + r.pad())); // open space further out
    }

    @Test
    void worldPositionsMapOntoPixels() {
        var r = MinimapRenderer.render(corridor(), 96);
        assertEquals(10 + r.pad(), r.px(110.4));
        assertEquals(5 + r.pad(), r.py(205.9));
    }

    @Test
    void largeMapsAreScaledDownAndKeepThinCorridors() {
        var g = corridor();
        var noSite = new MinimapRenderer.Grid(g.originX(), g.originZ(), g.width(), g.depth(), g.floor(), new char[g.site().length]);
        var r = MinimapRenderer.render(noSite, 10);
        assertEquals(0.5, r.scale(), 1e-9);
        int floorPixels = 0;
        for (int y = 0; y < r.image().getHeight(); y++) for (int x = 0; x < r.image().getWidth(); x++) {
            if (r.image().getRGB(x, y) == MinimapRenderer.FLOOR || r.image().getRGB(x, y) == MinimapRenderer.SITE) floorPixels++;
        }
        assertTrue(floorPixels >= 8, "the corridor survives the downscale");
    }
}
